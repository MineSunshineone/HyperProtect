package net.coreprotect.services;

import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.language.Phrase;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.VersionUtils;
import top.minesunshineone.hyperprotect.status.ReleaseStatus;

public final class UpdateCheckService {

    public static final String MODRINTH_PROJECT_ID = "6QK7S0oH";
    public static final String MODRINTH_PROJECT_URL = "https://modrinth.com/plugin/hyperprotect";
    public static final String GITHUB_RELEASES_URL = "https://github.com/MineSunshineone/HyperProtect/releases/latest";
    public static final String DEFAULT_UPDATE_URL = "https://api.modrinth.com/v2/project/" + MODRINTH_PROJECT_ID + "/version?include_changelog=false";
    public static final String DEFAULT_FALLBACK_UPDATE_URL = "https://api.github.com/repos/MineSunshineone/HyperProtect/releases/latest";
    public static final String DEFAULT_EDGE_URL = "";
    static final long REFRESH_INTERVAL_MILLIS = TimeUnit.HOURS.toMillis(1L);
    static final long FAILURE_RETRY_INTERVAL_MILLIS = TimeUnit.MINUTES.toMillis(5L);
    private static final long ALERT_DELAY_MILLIS = TimeUnit.SECONDS.toMillis(5L);
    private static final Pattern VERSION_BASE_PATTERN = Pattern.compile("^\\d+(?:\\.\\d+)+$");

    static volatile String updateUrl = DEFAULT_UPDATE_URL;
    static volatile String fallbackUpdateUrl = DEFAULT_FALLBACK_UPDATE_URL;
    static volatile String updateEdgeUrl = DEFAULT_EDGE_URL;
    static volatile long alertDelayMillis = ALERT_DELAY_MILLIS;

    private static final AtomicBoolean enabled = new AtomicBoolean(false);
    private static final AtomicBoolean explicitlyDisabled = new AtomicBoolean(false);
    private static final AtomicLong EPOCH = new AtomicLong(0L);
    private static volatile ReleaseStatus releaseStatus = ReleaseStatus.DISABLED;
    private static final AtomicReference<String> latestEdgeVersion = new AtomicReference<>();
    private static final AtomicReference<String> latestDownloadUrl = new AtomicReference<>(MODRINTH_PROJECT_URL);
    private static final AtomicLong nextCheckEligibleAt = new AtomicLong(0L);
    private static final AtomicReference<InFlightCheck> inFlight = new AtomicReference<>();
    private static final Set<CompletableFuture<Void>> scheduledTasks = ConcurrentHashMap.newKeySet();
    private static final Set<Object> alerted = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<Object, Long> pendingAlerts = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, ScheduledAlert> scheduledAlertsByIdentity = new ConcurrentHashMap<>();
    private static volatile String currentVersion = "";

    private UpdateCheckService() {
        throw new IllegalStateException("Utility class");
    }

    public static void setEndpointsForTesting(String updateVersion, String updateEdgeVersion) {
        updateUrl = updateVersion == null ? DEFAULT_UPDATE_URL : updateVersion;
        fallbackUpdateUrl = updateVersion == null ? DEFAULT_FALLBACK_UPDATE_URL : "";
        updateEdgeUrl = updateEdgeVersion == null ? DEFAULT_EDGE_URL : updateEdgeVersion;
    }

    public static void setEndpointsForTesting(String updateVersion, String fallbackVersion, String updateEdgeVersion) {
        updateUrl = updateVersion == null ? DEFAULT_UPDATE_URL : updateVersion;
        fallbackUpdateUrl = fallbackVersion == null ? "" : fallbackVersion;
        updateEdgeUrl = updateEdgeVersion == null ? DEFAULT_EDGE_URL : updateEdgeVersion;
    }

    public static void resetEndpoints() {
        updateUrl = DEFAULT_UPDATE_URL;
        fallbackUpdateUrl = DEFAULT_FALLBACK_UPDATE_URL;
        updateEdgeUrl = DEFAULT_EDGE_URL;
    }

    public static void configure(boolean checkUpdates, String version) {
        String normalized = version == null ? "" : version.trim();
        boolean versionChanged = !Objects.equals(currentVersion, normalized);
        currentVersion = normalized;
        if (!checkUpdates) {
            explicitlyDisabled.set(true);
            enabled.set(false);
            resetState();
            return;
        }
        explicitlyDisabled.set(false);
        boolean previous = enabled.get();
        EPOCH.incrementAndGet();
        if (!previous || versionChanged) {
            releaseStatus = ReleaseStatus.PENDING;
            latestEdgeVersion.set(null);
            latestDownloadUrl.set(MODRINTH_PROJECT_URL);
            nextCheckEligibleAt.set(0L);
        }
        cancelInFlight();
        cancelScheduledTasks();
        pendingAlerts.clear();
        enabled.set(true);
    }

    public static void ensureConfigured(boolean checkUpdates, String version) {
        String normalized = version == null ? "" : version.trim();
        if (!checkUpdates) {
            configure(false, normalized);
        }
        else if (!enabled.get() || explicitlyDisabled.get() || !Objects.equals(currentVersion, normalized)) {
            configure(true, normalized);
        }
    }

    public static void reset() {
        explicitlyDisabled.set(true);
        enabled.set(false);
        resetState();
    }

    public static void resetForTesting() {
        reset();
        explicitlyDisabled.set(false);
        alertDelayMillis = ALERT_DELAY_MILLIS;
        resetEndpoints();
    }

    public static String latestVersion() {
        return releaseStatus().upgradeVersion();
    }

    /** Non-blocking status read; the periodic checker owns the network request. */
    public static ReleaseStatus releaseStatus() {
        return enabled.get() && !explicitlyDisabled.get() ? releaseStatus : ReleaseStatus.DISABLED;
    }

    public static String latestEdgeVersion() {
        return latestEdgeVersion.get();
    }

    public static String latestDownloadUrl() {
        return latestDownloadUrl.get();
    }

    public static void runPeriodicCheck(boolean startup, BooleanSupplier aborted) {
        BooleanSupplier abortCheck = aborted != null ? aborted : () -> false;
        long capturedEpoch = EPOCH.get();
        if (shouldAbortCheck(capturedEpoch, abortCheck) || currentVersion.isEmpty()) {
            return;
        }

        CompletableFuture<Void> marker = new CompletableFuture<>();
        InFlightCheck check = new InFlightCheck(capturedEpoch, marker);
        InFlightCheck active = tryRegisterPeriodicCheck(capturedEpoch, check, abortCheck);
        if (active == null) {
            marker.complete(null);
            return;
        }

        boolean registered = active == check;
        if (!registered) {
            marker.complete(null);
            if (!startup) {
                awaitExistingCheck(active, capturedEpoch, abortCheck);
                return;
            }
        }

        try {
            performCheck(startup, capturedEpoch, abortCheck);
        }
        finally {
            marker.complete(null);
            if (registered) {
                inFlight.compareAndSet(check, null);
            }
        }
    }

    private static InFlightCheck tryRegisterPeriodicCheck(long capturedEpoch, InFlightCheck check, BooleanSupplier abortCheck) {
        while (true) {
            if (shouldAbortCheck(capturedEpoch, abortCheck)) {
                return null;
            }
            InFlightCheck existing = inFlight.get();
            if (existing != null && existing.epoch == capturedEpoch && !existing.future.isDone()) {
                return existing;
            }
            if (inFlight.compareAndSet(existing, check)) {
                return check;
            }
        }
    }

    private static void awaitExistingCheck(InFlightCheck existingCheck, long capturedEpoch, BooleanSupplier abortCheck) {
        while (!existingCheck.future.isDone() && !shouldAbortCheck(capturedEpoch, abortCheck)) {
            try {
                existingCheck.future.get(50L, TimeUnit.MILLISECONDS);
            }
            catch (java.util.concurrent.TimeoutException ignored) {
                // Continue waiting until the active check finishes or is aborted
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            catch (Exception e) {
                break;
            }
        }
    }

    public static void refreshIfStale() {
        long capturedEpoch = EPOCH.get();
        if (!enabled.get()) {
            return;
        }
        if (!isStale()) {
            return;
        }
        requestAsyncCheck(capturedEpoch);
    }

    public static void clearConnection(Player player) {
        if (player == null) {
            return;
        }
        ConnectionKey key = new ConnectionKey(player);
        alerted.remove(key);
        pendingAlerts.remove(key);
        ScheduledAlert scheduled = scheduledAlertsByIdentity.remove(key);
        if (scheduled != null) {
            scheduled.cancel();
        }
    }

    public static void clearAlerts() {
        alerted.clear();
        pendingAlerts.clear();
        List<ScheduledAlert> snapshot = new ArrayList<>(scheduledAlertsByIdentity.values());
        scheduledAlertsByIdentity.clear();
        for (ScheduledAlert alert : snapshot) {
            alert.cancel();
        }
    }

    public static void notifyOnCommand(CommandSender user, String knownLatest, String knownEdge, boolean communityEdition, Runnable onAlertRecorded) {
        notifyOnCommand(user, knownLatest, knownEdge, communityEdition, onAlertRecorded, null);
    }

    public static void notifyOnCommand(CommandSender user, String knownLatest, String knownEdge, boolean communityEdition, Runnable onAlertRecorded, Runnable onAlertCleared) {
        if (user == null || !user.isOp() || explicitlyDisabled.get()) {
            return;
        }
        long capturedEpoch = EPOCH.get();
        Object identity = alertIdentity(user);

        if (hasApplicableUpdate(knownLatest, knownEdge, communityEdition)) {
            recordAndScheduleAlert(user, knownLatest, knownEdge, communityEdition, capturedEpoch, identity, onAlertRecorded, onAlertCleared);
            return;
        }

        if (!enabled.get() || !isStale() || !tryClaimPendingAlert(identity, capturedEpoch)) {
            return;
        }

        requestAsyncCheck(capturedEpoch).whenComplete((ignored, error) ->
                completePendingCommandAlert(user, identity, capturedEpoch, error, onAlertRecorded, onAlertCleared));
    }

    private static boolean hasApplicableUpdate(String latest, String edge, boolean communityEdition) {
        return latest != null || (edge != null && !communityEdition);
    }

    private static void recordAndScheduleAlert(
            CommandSender user,
            String latest,
            String edge,
            boolean communityEdition,
            long capturedEpoch,
            Object identity,
            Runnable onAlertRecorded,
            Runnable onAlertCleared) {
        if (alerted.add(identity)) {
            if (onAlertRecorded != null) {
                onAlertRecorded.run();
            }
            scheduleAlert(user, latest, edge, communityEdition, capturedEpoch, identity, onAlertCleared);
        }
    }

    private static boolean tryClaimPendingAlert(Object identity, long capturedEpoch) {
        while (true) {
            if (!isEpochActive(capturedEpoch)) {
                return false;
            }
            Long existingEpoch = pendingAlerts.putIfAbsent(identity, capturedEpoch);
            if (existingEpoch == null) {
                break;
            }
            if (existingEpoch.longValue() >= capturedEpoch) {
                return false;
            }
            if (pendingAlerts.replace(identity, existingEpoch, capturedEpoch)) {
                break;
            }
        }

        if (!isEpochActive(capturedEpoch)) {
            pendingAlerts.remove(identity, capturedEpoch);
            return false;
        }
        return true;
    }

    private static void completePendingCommandAlert(
            CommandSender user,
            Object identity,
            long capturedEpoch,
            Throwable error,
            Runnable onAlertRecorded,
            Runnable onAlertCleared) {
        if (!pendingAlerts.remove(identity, capturedEpoch) || !isEpochActive(capturedEpoch)) {
            return;
        }
        if (error != null || explicitlyDisabled.get() || !isSenderConnected(user)) {
            return;
        }
        String latest = latestVersion();
        String edge = latestEdgeVersion.get();
        boolean isCe = VersionUtils.isCommunityEdition();
        if (!hasApplicableUpdate(latest, edge, isCe)) {
            return;
        }
        recordAndScheduleAlert(user, latest, edge, isCe, capturedEpoch, identity, onAlertRecorded, onAlertCleared);
    }

    public static String parseRemoteVersion(String response) {
        if (response == null) {
            return null;
        }
        String trimmed = response.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.startsWith("[")) {
            return parseModrinthReleaseVersion(trimmed);
        }
        if (trimmed.startsWith("{")) {
            return parseGitHubReleaseVersion(trimmed);
        }
        return normalizePlainVersion(trimmed);
    }

    private static String parseGitHubReleaseVersion(String jsonObjectBody) {
        try {
            JsonElement root = JsonParser.parseString(jsonObjectBody);
            if (!root.isJsonObject()) {
                return null;
            }
            JsonObject obj = root.getAsJsonObject();
            JsonElement draftEl = obj.get("draft");
            if (draftEl != null && !draftEl.isJsonNull() && draftEl.getAsBoolean()) {
                return null;
            }
            JsonElement prereleaseEl = obj.get("prerelease");
            if (prereleaseEl != null && !prereleaseEl.isJsonNull() && prereleaseEl.getAsBoolean()) {
                return null;
            }
            JsonElement tagEl = obj.get("tag_name");
            if (tagEl == null || tagEl.isJsonNull()) {
                return null;
            }
            return normalizePlainVersion(tagEl.getAsString());
        }
        catch (Exception e) {
            return null;
        }
    }

    private static String parseSafeGitHubReleaseUrl(String jsonObjectBody) {
        try {
            JsonElement root = JsonParser.parseString(jsonObjectBody);
            if (!root.isJsonObject()) {
                return GITHUB_RELEASES_URL;
            }
            JsonElement htmlUrlEl = root.getAsJsonObject().get("html_url");
            if (htmlUrlEl != null && !htmlUrlEl.isJsonNull()) {
                String url = htmlUrlEl.getAsString().trim();
                if (url.startsWith("https://github.com/MineSunshineone/HyperProtect/releases/")) {
                    return url;
                }
            }
        }
        catch (Exception ignored) {
            // Fall back to default GitHub releases URL on malformed JSON
        }
        return GITHUB_RELEASES_URL;
    }

    private static String parseModrinthReleaseVersion(String jsonArrayBody) {
        try {
            JsonElement root = JsonParser.parseString(jsonArrayBody);
            if (!root.isJsonArray()) {
                return null;
            }
            JsonArray versions = root.getAsJsonArray();
            String bestRelease = null;
            for (JsonElement element : versions) {
                String normalized = extractListedReleaseVersion(element);
                if (normalized != null && (bestRelease == null || VersionUtils.newVersion(bestRelease, normalized))) {
                    bestRelease = normalized;
                }
            }
            return bestRelease;
        }
        catch (Exception e) {
            return null;
        }
    }

    private static String extractListedReleaseVersion(JsonElement element) {
        if (!element.isJsonObject()) {
            return null;
        }
        JsonObject obj = element.getAsJsonObject();
        JsonElement statusEl = obj.get("status");
        if (statusEl != null && !statusEl.isJsonNull() && !"listed".equalsIgnoreCase(statusEl.getAsString())) {
            return null;
        }
        JsonElement typeEl = obj.get("version_type");
        String versionType = (typeEl != null && !typeEl.isJsonNull()) ? typeEl.getAsString() : "release";
        if (!"release".equalsIgnoreCase(versionType)) {
            return null;
        }
        JsonElement numberEl = obj.get("version_number");
        return (numberEl == null || numberEl.isJsonNull()) ? null : normalizePlainVersion(numberEl.getAsString());
    }

    private static String normalizePlainVersion(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("v") || trimmed.startsWith("V")) {
            trimmed = trimmed.substring(1).trim();
        }
        int cutIndex = findVersionSuffixCutIndex(trimmed);
        if (cutIndex >= 0) {
            if (!isValidVersionSuffix(trimmed.substring(cutIndex + 1))) {
                return null;
            }
            trimmed = trimmed.substring(0, cutIndex).trim();
        }
        return VERSION_BASE_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }

    private static int findVersionSuffixCutIndex(String version) {
        int dashIndex = version.indexOf('-');
        int plusIndex = version.indexOf('+');
        if (dashIndex >= 0 && plusIndex >= 0) {
            return Math.min(dashIndex, plusIndex);
        }
        return dashIndex >= 0 ? dashIndex : plusIndex;
    }

    private static boolean isValidVersionSuffix(String suffix) {
        for (int i = 0; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            if (Character.isWhitespace(c) || c == '<' || c == '>') {
                return false;
            }
        }
        return true;
    }

    private static boolean isStale() {
        long eligibleAt = nextCheckEligibleAt.get();
        return eligibleAt == 0L || System.currentTimeMillis() >= eligibleAt;
    }

    private static CompletableFuture<Void> requestAsyncCheck(long capturedEpoch) {
        if (!isEpochActive(capturedEpoch) || currentVersion.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        while (true) {
            if (!isEpochActive(capturedEpoch)) {
                return CompletableFuture.completedFuture(null);
            }
            InFlightCheck existing = inFlight.get();
            if (existing != null && existing.epoch == capturedEpoch && !existing.future.isDone()) {
                return existing.future;
            }
            CompletableFuture<Void> placeholder = new CompletableFuture<>();
            InFlightCheck next = new InFlightCheck(capturedEpoch, placeholder);
            if (inFlight.compareAndSet(existing, next)) {
                return startAsyncCheckTask(capturedEpoch, next);
            }
        }
    }

    private static CompletableFuture<Void> startAsyncCheckTask(long capturedEpoch, InFlightCheck next) {
        CompletableFuture<Void> placeholder = next.future;
        if (!isEpochActive(capturedEpoch)) {
            inFlight.compareAndSet(next, null);
            placeholder.cancel(false);
            return placeholder;
        }
        CompletableFuture.runAsync(() -> {
            try {
                performCheck(false, capturedEpoch, () -> !isEpochActive(capturedEpoch));
                placeholder.complete(null);
            }
            catch (Throwable t) {
                placeholder.completeExceptionally(t);
            }
            finally {
                inFlight.compareAndSet(next, null);
            }
        });
        return placeholder;
    }

    private static void performCheck(boolean startup, long capturedEpoch, BooleanSupplier abortCheck) {
        String version = currentVersion;
        if (version.isEmpty() || shouldAbortCheck(capturedEpoch, abortCheck)) {
            return;
        }
        String userAgent = "HyperProtect/" + version + " (+https://github.com/MineSunshineone/HyperProtect)";

        FetchOutcome releaseOutcome = fetchReleaseOutcome(userAgent, version, capturedEpoch, abortCheck);
        if (releaseOutcome == null) {
            return;
        }

        boolean edgeConfigured = isConfiguredEndpoint(updateEdgeUrl);
        FetchOutcome edgeOutcome = edgeConfigured
                ? fetchChannelUpdate(updateEdgeUrl, userAgent, version, MODRINTH_PROJECT_URL, abortCheck)
                : FetchOutcome.upToDate();
        if (shouldAbortCheck(capturedEpoch, abortCheck)) {
            return;
        }

        boolean releaseSucceeded = applyReleaseOutcome(startup, releaseOutcome);
        applyEdgeOutcome(edgeOutcome);

        boolean edgeSucceeded = edgeConfigured && edgeOutcome.kind != OutcomeKind.TRANSIENT_FAILURE;
        long retryInterval = (releaseSucceeded || edgeSucceeded) ? REFRESH_INTERVAL_MILLIS : FAILURE_RETRY_INTERVAL_MILLIS;
        nextCheckEligibleAt.set(System.currentTimeMillis() + retryInterval);
    }

    private static FetchOutcome fetchReleaseOutcome(String userAgent, String version, long capturedEpoch, BooleanSupplier abortCheck) {
        FetchOutcome releaseOutcome = fetchChannelUpdate(updateUrl, userAgent, version, MODRINTH_PROJECT_URL, abortCheck);
        if (shouldAbortCheck(capturedEpoch, abortCheck)) {
            return null;
        }
        if (releaseOutcome.kind == OutcomeKind.TRANSIENT_FAILURE && isConfiguredEndpoint(fallbackUpdateUrl)) {
            releaseOutcome = fetchChannelUpdate(fallbackUpdateUrl, userAgent, version, GITHUB_RELEASES_URL, abortCheck);
            if (shouldAbortCheck(capturedEpoch, abortCheck)) {
                return null;
            }
        }
        return releaseOutcome;
    }

    private static boolean applyReleaseOutcome(boolean startup, FetchOutcome releaseOutcome) {
        if (releaseOutcome.kind == OutcomeKind.TRANSIENT_FAILURE) {
            releaseStatus = releaseStatus.failed();
            return false;
        }
        boolean upgrade = releaseOutcome.kind == OutcomeKind.UPDATE_AVAILABLE;
        String downloadUrl = releaseOutcome.downloadUrl != null ? releaseOutcome.downloadUrl : GITHUB_RELEASES_URL;
        latestDownloadUrl.set(downloadUrl);
        releaseStatus = ReleaseStatus.checked(releaseOutcome.version, upgrade);
        if (startup && upgrade) {
            Chat.console("--------------------");
            Chat.console(Phrase.build(Phrase.VERSION_NOTICE, releaseOutcome.version));
            Chat.console(downloadSourceLabel(downloadUrl) + ": " + downloadUrl);
            Chat.console("--------------------");
        }
        return true;
    }

    private static void applyEdgeOutcome(FetchOutcome edgeOutcome) {
        if (edgeOutcome.kind == OutcomeKind.UPDATE_AVAILABLE) {
            latestEdgeVersion.set(edgeOutcome.version);
        }
        else if (edgeOutcome.kind == OutcomeKind.UP_TO_DATE) {
            latestEdgeVersion.set(null);
        }
    }

    private static boolean isConfiguredEndpoint(String url) {
        return url != null && !url.isBlank();
    }

    private static boolean isEpochActive(long capturedEpoch) {
        return capturedEpoch == EPOCH.get() && enabled.get();
    }

    private static boolean shouldAbortCheck(long capturedEpoch, BooleanSupplier abortCheck) {
        return isAborted(abortCheck) || !isEpochActive(capturedEpoch);
    }

    private static FetchOutcome fetchChannelUpdate(
            String endpointUrl,
            String userAgent,
            String version,
            String defaultDownloadUrl,
            BooleanSupplier abortCheck) {
        try {
            HttpRequestClient.HttpResult result = HttpRequestClient.execute(
                    endpointUrl,
                    "GET",
                    userAgent,
                    null,
                    null,
                    true,
                    abortCheck);
            if (result.status() == HttpURLConnection.HTTP_OK) {
                String body = result.body();
                String remoteVersion = parseRemoteVersion(body);
                if (remoteVersion != null) {
                    String resolvedDownloadUrl = (body != null && body.trim().startsWith("{"))
                            ? parseSafeGitHubReleaseUrl(body)
                            : defaultDownloadUrl;
                    OutcomeKind kind = VersionUtils.newVersion(version, remoteVersion)
                            ? OutcomeKind.UPDATE_AVAILABLE : OutcomeKind.UP_TO_DATE;
                    return new FetchOutcome(kind, remoteVersion, resolvedDownloadUrl);
                }
            }
        }
        catch (Exception e) {
            // Transient HTTP failures preserve prior version state without ErrorReporter noise
        }
        return FetchOutcome.transientFailure();
    }

    private static String downloadSourceLabel(String downloadUrl) {
        return (downloadUrl != null && downloadUrl.contains("modrinth.com")) ? "Modrinth" : "GitHub";
    }

    private static void scheduleAlert(CommandSender user, String knownLatest, String knownEdge, boolean communityEdition,
            long capturedEpoch, Object identity, Runnable onAlertCleared) {
        if (capturedEpoch != EPOCH.get() || explicitlyDisabled.get()) {
            clearAlertEntry(identity, onAlertCleared);
            return;
        }
        AtomicBoolean delivered = new AtomicBoolean(false);
        ScheduledAlert alert = new ScheduledAlert(identity, capturedEpoch, delivered, onAlertCleared);
        ScheduledAlert previous = scheduledAlertsByIdentity.put(identity, alert);
        if (previous != null) {
            previous.cancel();
        }
        Executor delayedExecutor = CompletableFuture.delayedExecutor(Math.max(0L, alertDelayMillis), TimeUnit.MILLISECONDS);
        CompletableFuture<Void> task = CompletableFuture.runAsync(
                () -> dispatchAlert(user, knownLatest, knownEdge, communityEdition, capturedEpoch, identity, alert),
                delayedExecutor);
        alert.future = task;
        scheduledTasks.add(task);
        task.whenComplete((ignored, error) -> {
            scheduledTasks.remove(task);
            scheduledAlertsByIdentity.remove(identity, alert);
            if (!delivered.get() && (capturedEpoch != EPOCH.get() || explicitlyDisabled.get() || alert.cancelled.get())) {
                alert.notifyClearedOnce();
            }
        });
        if (capturedEpoch != EPOCH.get() || explicitlyDisabled.get() || alert.cancelled.get()) {
            scheduledTasks.remove(task);
            scheduledAlertsByIdentity.remove(identity, alert);
            alert.cancel();
            alert.notifyClearedOnce();
        }
    }

    private static void dispatchAlert(CommandSender user, String knownLatest, String knownEdge, boolean communityEdition,
            long capturedEpoch, Object identity, ScheduledAlert alert) {
        if (capturedEpoch != EPOCH.get() || explicitlyDisabled.get() || alert.cancelled.get() || !isAlertActive(user, identity)) {
            alert.notifyClearedOnce();
            return;
        }
        Runnable sendTask = () -> sendAlert(user, knownLatest, knownEdge, communityEdition, capturedEpoch, identity, alert);
        CoreProtect plugin = CoreProtect.getInstance();
        if (plugin != null && safeIsPluginEnabled(plugin) && plugin.getServer() != null) {
            if (ConfigHandler.isFolia && user instanceof Player && PaperAdapter.ADAPTER != null) {
                boolean scheduled = PaperAdapter.ADAPTER.executeEntityTask(
                        plugin,
                        (Player) user,
                        sendTask,
                        alert::notifyClearedOnce,
                        0L);
                if (!scheduled) {
                    alert.notifyClearedOnce();
                }
                return;
            }
            if (ConfigHandler.isFolia || plugin.getServer().getScheduler() != null) {
                Scheduler.scheduleSyncDelayedTask(plugin, sendTask, 0);
                return;
            }
        }
        sendTask.run();
    }

    private static void sendAlert(CommandSender user, String knownLatest, String knownEdge, boolean communityEdition,
            long capturedEpoch, Object identity, ScheduledAlert alert) {
        if (capturedEpoch != EPOCH.get() || explicitlyDisabled.get() || alert.cancelled.get() || !isAlertActive(user, identity)) {
            alert.notifyClearedOnce();
            return;
        }
        if (knownLatest == null && (knownEdge == null || communityEdition)) {
            alert.notifyClearedOnce();
            return;
        }
        alert.delivered.set(true);
        scheduledAlertsByIdentity.remove(identity, alert);
        try {
            Chat.sendMessage(user, Color.WHITE + "----- " + Color.DARK_AQUA
                    + Phrase.build(Phrase.UPDATE_HEADER, ConfigHandler.EDITION_NAME)
                    + Color.WHITE + " -----");
            String targetVersion = knownLatest != null ? knownLatest : knownEdge;
            Chat.sendMessage(user, Color.DARK_AQUA + Phrase.build(Phrase.UPDATE_NOTICE, Color.WHITE + ConfigHandler.EDITION_NAME + " v" + targetVersion));
            String downloadUrl = latestDownloadUrl.get();
            if (downloadUrl == null || downloadUrl.isBlank()) {
                downloadUrl = GITHUB_RELEASES_URL;
            }
            Chat.sendMessage(user, Color.DARK_AQUA + downloadSourceLabel(downloadUrl) + ": " + Color.WHITE + downloadUrl);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    private static boolean safeIsPluginEnabled(CoreProtect plugin) {
        try {
            return plugin.isEnabled();
        }
        catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isAlertActive(CommandSender user, Object identity) {
        if (!alerted.contains(identity)) {
            return false;
        }
        return isSenderConnected(user);
    }

    private static boolean isSenderConnected(CommandSender user) {
        if (user instanceof Player) {
            return ((Player) user).isOnline();
        }
        return true;
    }

    private static void clearAlertEntry(Object identity, Runnable onAlertCleared) {
        alerted.remove(identity);
        if (onAlertCleared != null) {
            onAlertCleared.run();
        }
    }

    private static void resetState() {
        EPOCH.incrementAndGet();
        releaseStatus = ReleaseStatus.DISABLED;
        latestEdgeVersion.set(null);
        latestDownloadUrl.set(MODRINTH_PROJECT_URL);
        nextCheckEligibleAt.set(0L);
        cancelInFlight();
        cancelScheduledTasks();
        clearAlerts();
    }

    private static void cancelInFlight() {
        InFlightCheck stale = inFlight.getAndSet(null);
        if (stale != null && !stale.future.isDone()) {
            stale.future.cancel(true);
        }
    }

    private static void cancelScheduledTasks() {
        List<ScheduledAlert> alerts = new ArrayList<>(scheduledAlertsByIdentity.values());
        scheduledAlertsByIdentity.clear();
        for (ScheduledAlert alert : alerts) {
            alert.cancel();
        }
        for (CompletableFuture<Void> task : new ArrayList<>(scheduledTasks)) {
            task.cancel(false);
        }
        scheduledTasks.clear();
    }

    private static Object alertIdentity(CommandSender user) {
        if (user instanceof Player) {
            return new ConnectionKey((Player) user);
        }
        String name = user.getName();
        return name == null ? "" : name.toLowerCase(Locale.ROOT);
    }

    private static boolean isAborted(BooleanSupplier abortCheck) {
        return abortCheck.getAsBoolean() || Thread.currentThread().isInterrupted();
    }

    private enum OutcomeKind {
        UPDATE_AVAILABLE,
        UP_TO_DATE,
        TRANSIENT_FAILURE
    }

    private static final class FetchOutcome {
        private final OutcomeKind kind;
        private final String version;
        private final String downloadUrl;

        private FetchOutcome(OutcomeKind kind, String version, String downloadUrl) {
            this.kind = kind;
            this.version = version;
            this.downloadUrl = downloadUrl;
        }

        private static FetchOutcome upToDate() {
            return new FetchOutcome(OutcomeKind.UP_TO_DATE, null, null);
        }

        private static FetchOutcome transientFailure() {
            return new FetchOutcome(OutcomeKind.TRANSIENT_FAILURE, null, null);
        }
    }

    private static final class InFlightCheck {
        private final long epoch;
        private final CompletableFuture<Void> future;

        private InFlightCheck(long epoch, CompletableFuture<Void> future) {
            this.epoch = epoch;
            this.future = future;
        }
    }

    private static final class ScheduledAlert {
        private final Object identity;
        private final long epoch;
        private final AtomicBoolean delivered;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean cleared = new AtomicBoolean(false);
        private final Runnable onAlertCleared;
        private volatile CompletableFuture<Void> future;

        private ScheduledAlert(Object identity, long epoch, AtomicBoolean delivered, Runnable onAlertCleared) {
            this.identity = identity;
            this.epoch = epoch;
            this.delivered = delivered;
            this.onAlertCleared = onAlertCleared;
        }

        private void notifyClearedOnce() {
            if (cleared.compareAndSet(false, true)) {
                clearAlertEntry(identity, onAlertCleared);
            }
        }

        private void cancel() {
            cancelled.set(true);
            if (!delivered.get()) {
                notifyClearedOnce();
            }
            CompletableFuture<Void> current = future;
            if (current != null) {
                current.cancel(false);
            }
        }
    }

    private static final class ConnectionKey {
        private final Player player;

        private ConnectionKey(Player player) {
            this.player = player;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ConnectionKey)) {
                return false;
            }
            return this.player == ((ConnectionKey) obj).player;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(player);
        }
    }
}
