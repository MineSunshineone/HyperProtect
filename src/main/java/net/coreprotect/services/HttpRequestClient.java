package net.coreprotect.services;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.BooleanSupplier;

public final class HttpRequestClient {

    public static final int HTTP_TIMEOUT_MILLIS = 5000;
    public static final int MAX_HTTP_REDIRECTS = 5;

    static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;

    private HttpRequestClient() {
        throw new IllegalStateException("Utility class");
    }

    public static final class HttpResult {
        private final int status;
        private final String body;

        public HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }

        public int status() {
            return status;
        }

        public String body() {
            return body;
        }
    }

    public static HttpResult execute(String initialUrl, String method, String userAgent, String contentType, byte[] postBody, boolean readFullBody) throws IOException {
        return execute(initialUrl, method, userAgent, contentType, postBody, readFullBody, null);
    }

    public static HttpResult execute(String initialUrl, String method, String userAgent, String contentType, byte[] postBody, boolean readFullBody, BooleanSupplier aborted) throws IOException {
        BooleanSupplier abortCheck = aborted != null ? aborted : () -> false;
        RequestSpec spec = new RequestSpec(initialUrl, method, postBody);

        for (int redirectCount = 0; redirectCount <= MAX_HTTP_REDIRECTS; redirectCount++) {
            requireNotAborted(abortCheck);
            URL url = parseHttpUrl(spec.url);

            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            try {
                sendRequest(connection, spec, userAgent, contentType);
                int status = connection.getResponseCode();
                requireNotAborted(abortCheck);

                if (isRedirectStatus(status)) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.trim().isEmpty() || redirectCount == MAX_HTTP_REDIRECTS) {
                        return new HttpResult(status, null);
                    }
                    spec = resolveRedirect(url, status, location, spec);
                    continue;
                }

                String body = status == HttpURLConnection.HTTP_OK
                        ? readResponseBody(connection, readFullBody, abortCheck)
                        : null;
                requireNotAborted(abortCheck);
                return new HttpResult(status, body);
            }
            finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    private static void requireNotAborted(BooleanSupplier abortCheck) throws ClosedByInterruptException {
        if (isAborted(abortCheck)) {
            throw new ClosedByInterruptException();
        }
    }

    private static URL parseHttpUrl(String rawUrl) throws IOException {
        URL url = URI.create(rawUrl).toURL();
        String scheme = normalizeScheme(url.getProtocol());
        if (!isHttpScheme(scheme)) {
            throw new IOException("Unsupported HTTP scheme: " + scheme);
        }
        return url;
    }

    private static String normalizeScheme(String scheme) {
        return scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
    }

    private static boolean isHttpScheme(String scheme) {
        return "http".equals(scheme) || "https".equals(scheme);
    }

    private static void sendRequest(HttpURLConnection connection, RequestSpec spec, String userAgent, String contentType) throws IOException {
        connection.setRequestMethod(spec.method);
        connection.setRequestProperty("Accept-Charset", "UTF-8");
        connection.setRequestProperty("User-Agent", userAgent);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(HTTP_TIMEOUT_MILLIS);
        connection.setReadTimeout(HTTP_TIMEOUT_MILLIS);

        if (spec.body != null && "POST".equals(spec.method)) {
            connection.setRequestProperty("Content-Type", contentType);
            connection.setRequestProperty("Content-Length", Integer.toString(spec.body.length));
            connection.setDoOutput(true);
            try (DataOutputStream outputStream = new DataOutputStream(connection.getOutputStream())) {
                outputStream.write(spec.body);
            }
        }
        else {
            connection.connect();
        }
    }

    private static boolean isRedirectStatus(int status) {
        return status == HttpURLConnection.HTTP_MOVED_PERM
                || status == HttpURLConnection.HTTP_MOVED_TEMP
                || status == HttpURLConnection.HTTP_SEE_OTHER
                || status == 307
                || status == 308;
    }

    private static RequestSpec resolveRedirect(URL currentUrl, int status, String location, RequestSpec currentSpec) throws IOException {
        URI nextUri = resolveRedirectUri(currentUrl, location);
        String currentScheme = normalizeScheme(currentUrl.getProtocol());
        String nextScheme = normalizeScheme(nextUri.getScheme());
        if (!isHttpScheme(nextScheme)) {
            throw new IOException("Unsupported redirect scheme: " + nextScheme);
        }
        if ("https".equals(currentScheme) && "http".equals(nextScheme)) {
            throw new IOException("Refusing HTTPS to HTTP downgrade redirect");
        }
        String nextMethod = currentSpec.method;
        byte[] nextBody = currentSpec.body;
        if (status == HttpURLConnection.HTTP_SEE_OTHER && "POST".equals(nextMethod)) {
            nextMethod = "GET";
            nextBody = null;
        }
        URL target = nextUri.toURL();
        validateRedirectTarget(currentUrl, currentScheme, target, nextScheme, nextBody != null);
        return new RequestSpec(nextUri.toString(), nextMethod, nextBody);
    }

    private static URI resolveRedirectUri(URL currentUrl, String location) throws IOException {
        try {
            return currentUrl.toURI().resolve(location.trim());
        }
        catch (Exception e) {
            throw new IOException("Invalid redirect URI", e);
        }
    }

    private static void validateRedirectTarget(URL source, String sourceScheme, URL target, String targetScheme, boolean hasRequestBody) throws IOException {
        if (!isLocalOrPrivateHost(source.getHost()) && isLocalOrPrivateHost(target.getHost())) {
            throw new IOException("Refusing external redirect to private or loopback address");
        }
        if (hasRequestBody && !isSameOrigin(source, sourceScheme, target, targetScheme)) {
            throw new IOException("Refusing cross-origin request body redirect");
        }
    }

    private static boolean isSameOrigin(URL source, String sourceScheme, URL target, String targetScheme) {
        return sourceScheme.equals(targetScheme)
                && source.getHost().equalsIgnoreCase(target.getHost())
                && effectivePort(source) == effectivePort(target);
    }

    private static String readResponseBody(HttpURLConnection connection, boolean readFullBody, BooleanSupplier abortCheck) throws IOException {
        if (readFullBody && connection.getContentLengthLong() > MAX_RESPONSE_BYTES) {
            throw new IOException("HTTP response too large");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                limitedStream(connection.getInputStream(), abortCheck), StandardCharsets.UTF_8))) {
            if (!readFullBody) {
                return reader.readLine();
            }
            return readTrimmedLines(reader, abortCheck);
        }
    }

    private static String readTrimmedLines(BufferedReader reader, BooleanSupplier abortCheck) throws IOException {
        StringBuilder responseBuilder = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            requireNotAborted(abortCheck);
            String trimmedLine = line.trim();
            if (!trimmedLine.isEmpty()) {
                if (responseBuilder.length() > 0) {
                    responseBuilder.append('\n');
                }
                responseBuilder.append(trimmedLine);
            }
        }
        return responseBuilder.toString();
    }

    private static final class RequestSpec {
        private final String url;
        private final String method;
        private final byte[] body;

        private RequestSpec(String url, String method, byte[] body) {
            this.url = url;
            this.method = method;
            this.body = body;
        }
    }

    private static int effectivePort(URL url) {
        return url.getPort() >= 0 ? url.getPort() : url.getDefaultPort();
    }

    static java.io.InputStream limitedStream(java.io.InputStream source, BooleanSupplier aborted) {
        return new java.io.FilterInputStream(source) {
            private int remaining = MAX_RESPONSE_BYTES;
            @Override public int read(byte[] bytes, int off, int len) throws IOException {
                if (isAborted(aborted)) throw new ClosedByInterruptException();
                int n = super.read(bytes, off, Math.min(len, remaining + 1));
                if (n > remaining) throw new IOException("HTTP response too large");
                if (n > 0) remaining -= n;
                return n;
            }
            @Override public int read() throws IOException {
                if (isAborted(aborted)) throw new ClosedByInterruptException();
                int b = super.read();
                if (b >= 0) {
                    if (remaining == 0) throw new IOException("HTTP response too large");
                    remaining--;
                }
                return b;
            }
        };
    }

    private static boolean isLocalOrPrivateHost(String host) {
        if (host == null || host.isBlank()) {
            return true;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if ("localhost".equals(normalized) || normalized.endsWith(".localhost") || normalized.endsWith(".local")) {
            return true;
        }
        try {
            java.net.InetAddress addr = java.net.InetAddress.getByName(normalized);
            return addr.isLoopbackAddress()
                    || addr.isLinkLocalAddress()
                    || addr.isSiteLocalAddress()
                    || addr.isAnyLocalAddress()
                    || addr.isMulticastAddress();
        }
        catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isAborted(BooleanSupplier abortCheck) {
        return abortCheck.getAsBoolean() || Thread.currentThread().isInterrupted();
    }
}
