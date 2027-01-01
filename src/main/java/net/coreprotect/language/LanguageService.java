package net.coreprotect.language;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigFile;
import net.coreprotect.config.DatabaseConfigWriter;
import net.coreprotect.services.HttpRequestClient;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.VersionUtils;

public final class LanguageService {

    static final String TRANSLATE_URL = "https://coreprotect.net/translate/";
    private static final Gson GSON = new Gson();
    private static final Object LOCK = ConfigFile.LANGUAGE_LOCK;
    private static final Set<TranslationRequest> IN_FLIGHT = new HashSet<>();
    private static final Set<String> ZH_CN_ALIASES = Set.of("zh", "zh-cn", "zh-hans", "zh-sg", "cn", "chs");
    private static final Set<String> ZH_TW_ALIASES = Set.of("zh-tw", "zh-hk", "zh-mo", "zh-hant", "tw", "cht");
    private static volatile String activeLanguage = "";

    private LanguageService() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Returns the normalized active language code (e.g. {@code "zh-cn"}, {@code "zh-tw"}, {@code "en"}),
     * or an empty string if {@link #loadLocal} has not been invoked yet.
     */
    public static String getActiveLanguage() {
        return activeLanguage;
    }

    /**
     * Resolves user-configured language aliases (e.g. {@code zh}, {@code zh_cn}, {@code zh-cn}, {@code cn},
     * {@code zh_tw}, {@code zh-tw}) to a canonical bundled language code.
     */
    public static String resolveBundledLanguage(String language) {
        String normalized = normalizeLanguage(language).replace('_', '-');
        if (normalized.isEmpty() || normalized.equals("en") || normalized.startsWith("en-")) {
            return "en";
        }
        if (ZH_CN_ALIASES.contains(normalized)) {
            return "zh-cn";
        }
        if (ZH_TW_ALIASES.contains(normalized)) {
            return "zh-tw";
        }
        return normalized;
    }

    /**
     * Returns {@code true} if a bundled offline YAML language resource exists inside the JAR
     * for the given language code or alias.
     */
    public static boolean hasBundledLanguage(String language) {
        String resolved = resolveBundledLanguage(language);
        if ("en".equals(resolved)) {
            return true;
        }
        String resourcePath = bundledResourcePath(resolved);
        if (resourcePath == null) {
            return false;
        }
        try (InputStream in = LanguageService.class.getResourceAsStream(resourcePath)) {
            return in != null;
        }
        catch (IOException e) {
            return false;
        }
    }

    private static String bundledResourcePath(String canonicalCode) {
        if (canonicalCode == null || canonicalCode.length() < 2) {
            return null;
        }
        for (int i = 0; i < canonicalCode.length(); i++) {
            char c = canonicalCode.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')) {
                return null;
            }
        }
        return "/lang/" + canonicalCode + ".yml";
    }

    private static boolean applyBundledLanguage(String canonicalCode, Logger logger) {
        String resourcePath = bundledResourcePath(canonicalCode);
        if (resourcePath == null) {
            return false;
        }
        try (InputStream in = LanguageService.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return false;
            }
            Map<String, String> bundled = new LinkedHashMap<>();
            ConfigFile.load(in, bundled, true);
            int applied = 0;
            for (Map.Entry<String, String> entry : bundled.entrySet()) {
                String value = entry.getValue();
                if (value == null || value.isEmpty()) {
                    continue;
                }
                Phrase phrase;
                try {
                    phrase = Phrase.valueOf(entry.getKey());
                }
                catch (IllegalArgumentException ignored) {
                    continue;
                }
                // Preserve any manual overrides the server admin placed in plugins/HyperProtect/language.yml
                if (Objects.equals(phrase.getPhrase(), phrase.getUserPhrase())) {
                    Language.setTranslatedPhrase(phrase, value);
                }
                applied++;
            }
            return applied > 0;
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            if (logger != null) {
                logger.log(Level.WARNING, "Unable to load bundled HyperProtect language resource: " + resourcePath, e);
            }
            return false;
        }
    }

    public static void loadLocal(Path dataDirectory, String language, Logger logger) {
        synchronized (LOCK) {
            ConfigFile.incrementLanguageEpoch();
            Language.loadPhrases();
            String resolvedCode = resolveBundledLanguage(language);
            activeLanguage = resolvedCode;
            try {
                if (dataDirectory != null) {
                    ConfigFile.init(dataDirectory, ConfigFile.LANGUAGE);
                }
                if (resolvedCode.startsWith("en") || resolvedCode.length() < 2) {
                    if (dataDirectory != null) {
                        ConfigFile.resetCache(dataDirectory, ConfigFile.LANGUAGE_CACHE, ConfigFile.LANGUAGE);
                    }
                    return;
                }
                // Offline-first: load bundled language pack from JAR before checking external cache
                if (applyBundledLanguage(resolvedCode, logger)) {
                    return;
                }
                if (dataDirectory == null) {
                    return;
                }
                String pluginVersion = VersionUtils.getPluginVersion();
                if (isValidCache(dataDirectory, pluginVersion, resolvedCode)) {
                    try {
                        ConfigFile.init(dataDirectory, ConfigFile.LANGUAGE_CACHE);
                    }
                    catch (IOException e) {
                        ErrorReporter.report(e);
                        if (logger != null) {
                            logger.log(Level.WARNING, "Unable to load HyperProtect language cache.", e);
                        }
                    }
                }
            }
            catch (Exception e) {
                ErrorReporter.report(e);
                if (logger != null) {
                    logger.log(Level.WARNING, "Unable to load HyperProtect language phrases.", e);
                }
            }
        }
    }

    public static void translateIfNeeded(Path dataDirectory, String language, Logger logger) {
        translateIfNeeded(dataDirectory, language, logger, null, TRANSLATE_URL);
    }

    public static void translateIfNeeded(Path dataDirectory, String language, Logger logger, BooleanSupplier aborted) {
        translateIfNeeded(dataDirectory, language, logger, aborted, TRANSLATE_URL);
    }

    public static void translateIfNeeded(Path dataDirectory, String language, Logger logger, BooleanSupplier aborted, String translateUrl) {
        BooleanSupplier abortCheck = aborted != null ? aborted : () -> false;
        if (dataDirectory == null || isAborted(abortCheck)) {
            return;
        }
        String endpointUrl = translateUrl != null ? translateUrl : TRANSLATE_URL;
        Path normalizedDir = dataDirectory.toAbsolutePath().normalize();
        String languageCode = resolveBundledLanguage(language);
        String pluginVersion = VersionUtils.getPluginVersion();
        TranslationRequest currentRequest = null;

        try {
            PreparedTranslation prepared = prepareTranslationRequest(normalizedDir, languageCode, pluginVersion, logger, abortCheck);
            if (prepared == null) {
                return;
            }
            currentRequest = prepared.request;

            if (!isAborted(abortCheck)) {
                Map<Phrase, String> translated = requestTranslation(endpointUrl, prepared.requestPhrases, prepared.phraseNames, abortCheck);
                applyTranslatedPhrases(normalizedDir, pluginVersion, languageCode, currentRequest, translated, abortCheck);
            }
        }
        catch (ClosedByInterruptException ignored) {
            // Interrupted while reading or writing translation data
        }
        catch (Exception e) {
            reportTranslationFailure(e, logger, abortCheck);
        }
        finally {
            releaseInFlightRequest(currentRequest);
        }
    }

    private static PreparedTranslation prepareTranslationRequest(
            Path normalizedDir,
            String languageCode,
            String pluginVersion,
            Logger logger,
            BooleanSupplier abortCheck) throws IOException {
        synchronized (LOCK) {
            if (isAborted(abortCheck)) {
                return null;
            }
            activeLanguage = languageCode;
            if (isEnglishOrShortCode(languageCode)) {
                ConfigFile.resetCache(normalizedDir, ConfigFile.LANGUAGE_CACHE, ConfigFile.LANGUAGE);
                return null;
            }
            // Bundled languages are loaded 100% offline with zero network calls to coreprotect.net
            if (applyBundledLanguage(languageCode, logger)
                    || isValidCache(normalizedDir, pluginVersion, languageCode)
                    || isAborted(abortCheck)) {
                return null;
            }
            TranslationRequest request = new TranslationRequest(normalizedDir, languageCode, ConfigFile.getLanguageEpoch());
            if (!IN_FLIGHT.add(request)) {
                return null;
            }
            boolean completed = false;
            try {
                PreparedTranslation prepared = buildPreparedTranslation(request, pluginVersion, languageCode);
                completed = true;
                return prepared;
            }
            finally {
                if (!completed) {
                    IN_FLIGHT.remove(request);
                }
            }
        }
    }

    private static boolean isEnglishOrShortCode(String languageCode) {
        return languageCode.startsWith("en") || languageCode.length() < 2;
    }

    private static PreparedTranslation buildPreparedTranslation(TranslationRequest request, String pluginVersion, String languageCode) {
        Set<String> phraseNames = new HashSet<>();
        Map<String, String> requestPhrases = new LinkedHashMap<>();
        for (Phrase phrase : Phrase.values()) {
            phraseNames.add(phrase.name());
            String userPhrase = phrase.getUserPhrase();
            requestPhrases.put(phrase.name(), userPhrase == null ? "" : userPhrase);
        }
        requestPhrases.put("DATA_VERSION", pluginVersion == null ? "" : pluginVersion);
        requestPhrases.put("DATA_LANGUAGE", languageCode);
        return new PreparedTranslation(request, phraseNames, requestPhrases);
    }

    private static void applyTranslatedPhrases(
            Path normalizedDir,
            String pluginVersion,
            String languageCode,
            TranslationRequest currentRequest,
            Map<Phrase, String> translated,
            BooleanSupplier abortCheck) throws IOException {
        if (translated.isEmpty() || isAborted(abortCheck)) {
            return;
        }
        synchronized (LOCK) {
            if (isAborted(abortCheck) || ConfigFile.getLanguageEpoch() != currentRequest.generation) {
                return;
            }
            for (Map.Entry<Phrase, String> entry : translated.entrySet()) {
                Phrase phrase = entry.getKey();
                if (Objects.equals(phrase.getPhrase(), phrase.getUserPhrase())) {
                    Language.setTranslatedPhrase(phrase, entry.getValue());
                }
            }
            writeCache(normalizedDir.resolve(ConfigFile.LANGUAGE_CACHE), pluginVersion, languageCode, translated);
        }
    }

    private static void reportTranslationFailure(Exception e, Logger logger, BooleanSupplier abortCheck) {
        if (isAborted(abortCheck)) {
            return;
        }
        ErrorReporter.report(e);
        if (logger != null) {
            logger.log(Level.WARNING, "Unable to translate HyperProtect language phrases.", e);
        }
    }

    private static void releaseInFlightRequest(TranslationRequest currentRequest) {
        if (currentRequest != null) {
            synchronized (LOCK) {
                IN_FLIGHT.remove(currentRequest);
            }
        }
    }

    static boolean isValidCache(Path dataDirectory, String pluginVersion, String languageCode) throws IOException {
        if (dataDirectory == null || isNullOrEmpty(pluginVersion) || isNullOrEmpty(languageCode)) {
            return false;
        }
        Path languagePath = dataDirectory.resolve(ConfigFile.LANGUAGE);
        Path languageCachePath = dataDirectory.resolve(ConfigFile.LANGUAGE_CACHE);
        if (!isReadableRegularFile(languagePath) || !isReadableRegularFile(languageCachePath)) {
            return false;
        }
        try {
            String headerString = readCacheHeaderLine(languageCachePath);
            String expectedHeader = "# HyperProtect v" + pluginVersion + " Language Cache (" + languageCode + ")";
            if (!expectedHeader.equals(headerString)) {
                return false;
            }
            return Files.getLastModifiedTime(languagePath).toMillis() < Files.getLastModifiedTime(languageCachePath).toMillis();
        }
        catch (IOException e) {
            return false;
        }
    }

    private static boolean isNullOrEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private static boolean isReadableRegularFile(Path path) {
        return Files.isRegularFile(path) && Files.isReadable(path);
    }

    private static String readCacheHeaderLine(Path languageCachePath) throws IOException {
        String headerString;
        try (BufferedReader reader = Files.newBufferedReader(languageCachePath, StandardCharsets.UTF_8)) {
            headerString = reader.readLine();
        }
        if (headerString != null && !headerString.isEmpty() && headerString.charAt(0) == '\uFEFF') {
            return headerString.substring(1);
        }
        return headerString;
    }

    private static void writeCache(Path cachePath, String pluginVersion, String languageCode, Map<Phrase, String> translated) throws IOException {
        StringBuilder cacheContent = new StringBuilder();
        cacheContent.append("# HyperProtect v").append(pluginVersion).append(" Language Cache (").append(languageCode).append(")");
        cacheContent.append(Config.LINE_SEPARATOR);
        for (Map.Entry<Phrase, String> entry : translated.entrySet()) {
            String key = entry.getKey().name();
            String value = ConfigFile.escapeQuotedValue(entry.getValue());
            cacheContent.append(Config.LINE_SEPARATOR);
            cacheContent.append(key);
            cacheContent.append(": ");
            cacheContent.append('"').append(value).append('"');
        }
        DatabaseConfigWriter.writeAtomically(cachePath, cacheContent.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Map<Phrase, String> requestTranslation(String translateUrl, Map<String, String> phrases, Set<String> phraseNames, BooleanSupplier abortCheck) {
        try {
            byte[] postData = buildFormPayload(phrases).getBytes(StandardCharsets.UTF_8);
            HttpRequestClient.HttpResult result = HttpRequestClient.execute(
                    translateUrl,
                    "POST",
                    "CoreProtect",
                    "application/x-www-form-urlencoded; charset=utf-8",
                    postData,
                    true,
                    abortCheck);
            if (result.status() == HttpURLConnection.HTTP_OK && result.body() != null && !isAborted(abortCheck)) {
                return parseTranslationResponse(result.body(), phraseNames);
            }
        }
        catch (Exception ignored) {
            // Preserve existing cache and suppress noisy errors on failed or aborted HTTP fetches
        }
        return Collections.emptyMap();
    }

    static String buildFormPayload(Map<String, String> phrases) {
        String json = GSON.toJson(phrases);
        return "data=" + URLEncoder.encode(json, StandardCharsets.UTF_8);
    }

    static Map<Phrase, String> parseTranslationResponse(String rawResponse, Set<String> phraseNames) {
        String response = rawResponse == null ? "" : rawResponse.trim();
        if (response.isEmpty() || !response.startsWith("{") || !response.endsWith("}")) {
            return Collections.emptyMap();
        }

        JsonElement root;
        try {
            root = new JsonParser().parse(response);
        }
        catch (JsonParseException ignored) {
            return Collections.emptyMap();
        }
        if (root == null || !root.isJsonObject()) {
            return Collections.emptyMap();
        }

        JsonObject jsonObject = root.getAsJsonObject();
        Map<Phrase, String> translated = new TreeMap<>();
        for (Map.Entry<String, JsonElement> entry : jsonObject.entrySet()) {
            if (!phraseNames.contains(entry.getKey())) {
                continue;
            }
            String value = extractNonEmptyJsonString(entry.getValue());
            if (value == null) {
                continue;
            }
            try {
                translated.put(Phrase.valueOf(entry.getKey()), value);
            }
            catch (IllegalArgumentException ignored) {
                // Ignore unknown phrase keys returned by remote translator
            }
        }
        return translated;
    }

    private static String extractNonEmptyJsonString(JsonElement element) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            return null;
        }
        String value = element.getAsString().trim();
        return value.isEmpty() ? null : value;
    }

    private static String normalizeLanguage(String language) {
        return language == null ? "en" : language.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isAborted(BooleanSupplier abortCheck) {
        return abortCheck.getAsBoolean() || Thread.currentThread().isInterrupted();
    }

    private static final class PreparedTranslation {
        private final TranslationRequest request;
        private final Set<String> phraseNames;
        private final Map<String, String> requestPhrases;

        private PreparedTranslation(TranslationRequest request, Set<String> phraseNames, Map<String, String> requestPhrases) {
            this.request = request;
            this.phraseNames = phraseNames;
            this.requestPhrases = requestPhrases;
        }
    }

    private static final class TranslationRequest {
        private final Path dataDirectory;
        private final String language;
        private final long generation;

        private TranslationRequest(Path dataDirectory, String language, long generation) {
            this.dataDirectory = dataDirectory;
            this.language = language;
            this.generation = generation;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof TranslationRequest)) {
                return false;
            }
            TranslationRequest other = (TranslationRequest) obj;
            return generation == other.generation
                    && Objects.equals(dataDirectory, other.dataDirectory)
                    && Objects.equals(language, other.language);
        }

        @Override
        public int hashCode() {
            return Objects.hash(dataDirectory, language, generation);
        }
    }
}
