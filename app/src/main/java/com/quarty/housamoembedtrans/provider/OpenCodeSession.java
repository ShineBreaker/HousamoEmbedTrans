package com.quarty.housamoembedtrans.provider;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * OpenCode Go session identity for generation requests.
 *
 * <p>Go returns HTTP 400 {@code MissingSessionID} unless a generation request
 * sends a real user agent and a stable {@code x-opencode-session}. The id is a
 * pure function of the task kind and request id, so retries, repairs and
 * continuation rounds of one translation reuse it. A summary with the same
 * request id does not. Decision, embedding and model-list calls do not send
 * the header.</p>
 */
public final class OpenCodeSession {
    public static final String HEADER = "x-opencode-session";
    public static final String MODE_AUTO = "auto";
    public static final String MODE_ALWAYS = "always";
    public static final String MODE_OFF = "off";
    public static final String KIND_GENERATION = "generation";
    public static final String KIND_MODELS = "models";

    private static final String HASH_PREFIX = "het-opencode-session/v1\n";

    private OpenCodeSession() {
        throw new AssertionError("No instances");
    }

    /** Product user agent. A generic HTTP-library name is not used. */
    public static String userAgent(String versionName) {
        String version = versionName == null ? "" : versionName.trim();
        if (version.isEmpty()) {
            version = "1.0";
        }
        return "HousamoEmbedTrans/" + version;
    }

    public static String normalizeMode(String mode) {
        if (mode == null || mode.trim().isEmpty()) {
            return MODE_AUTO;
        }
        return mode.trim().toLowerCase(Locale.ROOT);
    }

    public static boolean isKnownMode(String mode) {
        return MODE_AUTO.equals(mode)
            || MODE_ALWAYS.equals(mode)
            || MODE_OFF.equals(mode);
    }

    /** Scope shared by the main translation, its retries, repairs and continuation rounds. */
    public static String translationTask(String requestId) {
        return scope("translation", requestId);
    }

    /** Scope shared by one summary job's attempts. It does not match a translation with the same id. */
    public static String summaryTask(String requestId) {
        return scope("summary", requestId);
    }

    /**
     * Stable session value for one task scope. The same scope always returns
     * the same id, including across process restarts.
     */
    public static String idFor(String taskScope) {
        if (taskScope == null || taskScope.isEmpty()) {
            throw new IllegalArgumentException("OpenCode session scope is required");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(HASH_PREFIX.getBytes(StandardCharsets.UTF_8));
            byte[] hash = digest.digest(taskScope.getBytes(StandardCharsets.UTF_8));
            StringBuilder value = new StringBuilder("het_");
            for (int index = 0; index < 16; index++) {
                value.append(String.format(Locale.ROOT, "%02x", hash[index] & 0xff));
            }
            return value.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /**
     * Session header for one HTTP call, or null when this call must not send it.
     * Only {@link #KIND_GENERATION} can receive the header. Model lists and any
     * other kind, including decision and embedding calls, return null.
     */
    public static String sessionHeader(
        String kind,
        String mode,
        String endpoint,
        String taskScope
    ) {
        if (!KIND_GENERATION.equals(kind) || !shouldSend(mode, endpoint)) {
            return null;
        }
        return idFor(taskScope);
    }

    /**
     * {@code auto} matches OpenCode Go hosts. {@code always} covers proxies
     * whose address is not under opencode.ai. {@code off} never sends the header.
     */
    public static boolean shouldSend(String mode, String endpoint) {
        String normalized = normalizeMode(mode);
        if (!isKnownMode(normalized)) {
            throw new IllegalArgumentException(
                "OpenCodeSession must be auto, always, or off"
            );
        }
        if (MODE_OFF.equals(normalized)) {
            return false;
        }
        if (MODE_ALWAYS.equals(normalized)) {
            return true;
        }
        return isGoEndpoint(endpoint);
    }

    /**
     * True for {@code opencode.ai} paths {@code /zen/go} and {@code /inference/go},
     * including chat, responses, messages and generateContent suffixes.
     */
    public static boolean isGoEndpoint(String endpoint) {
        URI uri = parseHttpUri(endpoint);
        if (uri == null || !isOpenCodeHost(uri.getHost())) {
            return false;
        }
        return goRoot(uri.getPath()) != null;
    }

    private static String scope(String kind, String requestId) {
        if (requestId == null || requestId.trim().isEmpty()) {
            throw new IllegalArgumentException(
                "OpenCode session requires a task id"
            );
        }
        return kind + "\n" + requestId.trim();
    }

    private static URI parseHttpUri(String endpoint) {
        if (endpoint == null || endpoint.trim().isEmpty()) {
            return null;
        }
        try {
            URI uri = new URI(endpoint.trim());
            String scheme = uri.getScheme();
            if (scheme == null) {
                return null;
            }
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
                return null;
            }
            return uri;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static boolean isOpenCodeHost(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return "opencode.ai".equals(normalized) || normalized.endsWith(".opencode.ai");
    }

    /** Returns the matched Go path prefix, or null. The character after the token must be a boundary. */
    private static String goRoot(String path) {
        String value = path == null ? "" : path;
        String zen = boundedPrefix(value, "/zen/go");
        if (zen != null) {
            return zen;
        }
        String inference = boundedPrefix(value, "/inference/go");
        if (inference != null) {
            return inference;
        }
        if ("/go".equals(value) || value.startsWith("/go/")) {
            return "/go";
        }
        return null;
    }

    private static String boundedPrefix(String path, String token) {
        String lower = path.toLowerCase(Locale.ROOT);
        String needle = token.toLowerCase(Locale.ROOT);
        int from = 0;
        while (from < lower.length()) {
            int at = lower.indexOf(needle, from);
            if (at < 0) {
                return null;
            }
            int end = at + needle.length();
            if (end == lower.length() || lower.charAt(end) == '/') {
                return path.substring(0, end);
            }
            from = at + 1;
        }
        return null;
    }
}
