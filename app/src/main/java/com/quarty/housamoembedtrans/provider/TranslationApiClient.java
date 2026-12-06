package com.quarty.housamoembedtrans.provider;

import com.quarty.housamoembedtrans.BuildConfig;
import com.quarty.housamoembedtrans.util.IoUtils;

import com.quarty.housamoembedtrans.logging.Log;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Provider transport. Translation semantics and validation live in the executor. */
public final class TranslationApiClient {
    private static final String TAG = "HET.TranslationApi";
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    private static final int MODEL_READ_TIMEOUT_MS = 60_000;
    private static final int TRANSLATION_READ_TIMEOUT_MS = 300_000;
    private static final int MAX_MODEL_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ERROR_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_TRANSLATION_RESPONSE_BYTES = 32 * 1024 * 1024;
    private static final long RETRY_BASE_DELAY_MS = 1_000L;
    private static final long RETRY_MAX_DELAY_MS = 8_000L;
    private static final long WAIT_LOG_INTERVAL_SECONDS = 30L;
    private static final AtomicLong TRACE_SEQUENCE = new AtomicLong();

    /** One transport thread writes; the wait logger only reads diagnostics. */
    private static final class StreamTrace {
        final long id = TRACE_SEQUENCE.incrementAndGet();
        final long startedAt = SystemClock.elapsedRealtime();
        volatile String phase = "attempt_callback";
        volatile long lines;
        volatile long events;
        volatile long textChars;
        volatile long lastLineAt;
        volatile boolean terminalSeen;
        private long bodyRecord;
        private final boolean logBodies;

        StreamTrace(boolean logBodies) {
            this.logBodies = logBodies;
        }

        /** JSON-quoted chunks preserve newlines without losing logcat prefixes. */
        void body(String kind, String value, String secret) {
            if (!logBodies) {
                return;
            }
            String safe = redactSecret(value, secret);
            long record = ++bodyRecord;
            int offset = 0;
            int part = 0;
            do {
                // Even six-byte JSON escapes stay below logcat's entry limit.
                int end = Math.min(offset + 400, safe.length());
                if (end < safe.length() && Character.isHighSurrogate(safe.charAt(end - 1))) {
                    end--;
                }
                Log.i(TAG, "[API-BODY] call=" + id + " record=" + record
                    + " kind=" + kind + " part=" + (++part)
                    + " last=" + (end == safe.length())
                    + " data=" + JSONObject.quote(safe.substring(offset, end)));
                offset = end;
            } while (offset < safe.length());
        }

        void log(String event) {
            long now = SystemClock.elapsedRealtime();
            Log.i(TAG, "[API-TRACE] call=" + id + " " + event
                + " phase=" + phase + " elapsedMs=" + (now - startedAt)
                + " elapsed=" + formatElapsed(now - startedAt)
                + " lines=" + lines + " events=" + events
                + " textChars=" + textChars + " terminal=" + terminalSeen
                + " lastLineAgoMs=" + (lastLineAt == 0 ? -1 : now - lastLineAt));
        }

        void stage(String value) {
            phase = value;
            log("stage");
        }
    }
    private static final ScheduledExecutorService WAIT_LOGGER =
        Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(
                runnable,
                "HET-api-wait-logger"
            );
            thread.setDaemon(true);
            return thread;
        });

    /**
     * Injectable provider transport boundary. Production uses the real
     * HttpURLConnection implementation; host JUnit tests substitute a fake so
     * the full request/retry/write-back chains can run without Android
     * runtime or network access.
     */
    interface ProviderTransport {
        void streamTranslationAttempt(
            TranslationConfig config,
            String body,
            StreamListener listener,
            int attemptNumber
        ) throws Exception;

        /**
         * Cancellation-aware transport seam. Existing host transports may
         * keep implementing the four-argument method; production uses this
         * overload to bind the active HttpURLConnection to the executor's
         * cancellation handle.
         */
        default void streamTranslationAttempt(
            TranslationConfig config,
            String body,
            StreamListener listener,
            int attemptNumber,
            AttemptHandle cancellation
        ) throws Exception {
            streamTranslationAttempt(config, body, listener, attemptNumber);
        }

        /**
         * Generation calls pass the task scope so retries and repairs reuse
         * one OpenCode session. Older fakes may ignore it.
         */
        default void streamTranslationAttempt(
            TranslationConfig config,
            String body,
            StreamListener listener,
            int attemptNumber,
            AttemptHandle cancellation,
            String taskScope
        ) throws Exception {
            streamTranslationAttempt(
                config,
                body,
                listener,
                attemptNumber,
                cancellation
            );
        }

        JSONObject sendSummaryRequest(
            TranslationConfig config,
            String body
        ) throws Exception;

        default JSONObject sendSummaryRequest(
            TranslationConfig config,
            String body,
            String taskScope
        ) throws Exception {
            return sendSummaryRequest(config, body);
        }
    }

    private static final ProviderTransport REAL_TRANSPORT = new ProviderTransport() {
        @Override
        public void streamTranslationAttempt(
            TranslationConfig config,
            String body,
            StreamListener listener,
            int attemptNumber
        ) throws Exception {
            TranslationApiClient.streamTranslationAttemptReal(
                config,
                body,
                listener,
                attemptNumber,
                null,
                null
            );
        }

        @Override
        public void streamTranslationAttempt(
            TranslationConfig config,
            String body,
            StreamListener listener,
            int attemptNumber,
            AttemptHandle cancellation
        ) throws Exception {
            TranslationApiClient.streamTranslationAttemptReal(
                config,
                body,
                listener,
                attemptNumber,
                cancellation,
                null
            );
        }

        @Override
        public void streamTranslationAttempt(
            TranslationConfig config,
            String body,
            StreamListener listener,
            int attemptNumber,
            AttemptHandle cancellation,
            String taskScope
        ) throws Exception {
            TranslationApiClient.streamTranslationAttemptReal(
                config,
                body,
                listener,
                attemptNumber,
                cancellation,
                taskScope
            );
        }

        @Override
        public JSONObject sendSummaryRequest(
            TranslationConfig config,
            String body
        ) throws Exception {
            return TranslationApiClient.sendSummaryRequestReal(config, body, null);
        }

        @Override
        public JSONObject sendSummaryRequest(
            TranslationConfig config,
            String body,
            String taskScope
        ) throws Exception {
            return TranslationApiClient.sendSummaryRequestReal(config, body, taskScope);
        }
    };

    private static volatile ProviderTransport transport = REAL_TRANSPORT;

    /** Installs a fake transport for host tests; null restores the real one. */
    static void setTransportForTests(ProviderTransport replacement) {
        transport = replacement == null ? REAL_TRANSPORT : replacement;
    }

    public static final class IncompleteResponseException extends IOException {
        public IncompleteResponseException(String message) { super(message); }
    }

    public static final class GenerationStoppedException extends IllegalArgumentException {
        public final String reason;
        GenerationStoppedException(String reason) {
            super("provider generation stopped abnormally: " + reason);
            this.reason = reason;
        }
        public boolean isRefusal() {
            return "refusal".equals(reason) || "content_filter".equals(reason);
        }
    }

    public interface StreamListener {
        /** Continuations require the protocol end marker before exposing a complete story. */
        default boolean requiresStreamTerminator() { return false; }

        /** A network retry starts a fresh provider stream and NDJSON fragment. */
        void onAttemptStarted(int attemptNumber) throws Exception;

        void onTextDelta(String text) throws Exception;

        void onStreamCompleted(String stopReason) throws Exception;
    }

    /**
     * Provider-neutral handle for one in-flight HTTP attempt. The executor
     * only knows how to cancel this handle; protocol-specific connection
     * details stay inside this provider class.
     */
    public interface AttemptHandle {
        void cancel();

        boolean isCanceled();
    }

    private static final class HttpAttemptHandle implements AttemptHandle {
        private final AtomicBoolean canceled = new AtomicBoolean();
        /**
         * The connection and its owning worker form one binding identity.
         * Cancellation must re-check that identity while holding the same
         * monitor as detach; otherwise a delayed cancel can interrupt the
         * worker after it has already been reused for another request.
         */
        private final Object bindingLock = new Object();
        private Binding binding;

        private static final class Binding {
            private final HttpURLConnection connection;
            private final Thread ownerThread;

            private Binding(
                HttpURLConnection connection,
                Thread ownerThread
            ) {
                this.connection = connection;
                this.ownerThread = ownerThread;
            }
        }

        @Override
        public void cancel() {
            canceled.set(true);
            synchronized (bindingLock) {
                Binding active = binding;
                if (active == null) {
                    return;
                }
                try {
                    active.connection.disconnect();
                } catch (RuntimeException teardownFailure) {
                    // Cancellation is already durable at the JobStore seam;
                    // a transport teardown failure must not turn that
                    // accepted request into a Binder retryable error.
                    Log.w(
                        TAG,
                        "Could not disconnect canceled provider attempt",
                        teardownFailure
                    );
                }
                if (active.ownerThread != Thread.currentThread()) {
                    try {
                        // Keep the identity check and interrupt in one
                        // critical section. detach cannot publish a new
                        // binding (and the old worker cannot start its next
                        // attempt) until this call has completed.
                        if (binding == active) {
                            active.ownerThread.interrupt();
                        }
                    } catch (RuntimeException interruptFailure) {
                        Log.w(
                            TAG,
                            "Could not interrupt canceled provider attempt",
                            interruptFailure
                        );
                    }
                }
            }
        }

        @Override
        public boolean isCanceled() {
            return canceled.get();
        }

        private void attach(HttpURLConnection active) {
            synchronized (bindingLock) {
                binding = new Binding(active, Thread.currentThread());
                if (!canceled.get()) {
                    return;
                }
                try {
                    active.disconnect();
                } catch (RuntimeException teardownFailure) {
                    Log.w(
                        TAG,
                        "Could not disconnect provider attempt canceled "
                            + "before attach",
                        teardownFailure
                    );
                }
                Thread.currentThread().interrupt();
            }
        }

        private void detach(HttpURLConnection active) {
            synchronized (bindingLock) {
                if (binding != null
                    && binding.connection == active
                    && binding.ownerThread == Thread.currentThread()) {
                    binding = null;
                }
            }
        }
    }

    /** Creates a handle that can cancel the next/current provider attempt. */
    public static AttemptHandle newAttemptHandle() {
        return new HttpAttemptHandle();
    }

    /** A listener/decoder failure; never classify this as a network retry. */
    public static final class ListenerFailure extends Exception {
        private ListenerFailure(Throwable cause) {
            super("provider stream listener failed", cause);
        }
    }

    public static final class HttpStatusException extends IOException {
        private final int statusCode;
        private final String responseBody;

        HttpStatusException(int statusCode, String responseBody) {
            super("HTTP " + statusCode + ": " + truncate(responseBody, 4096));
            this.statusCode = statusCode;
            this.responseBody = responseBody;
        }

        public int getStatusCode() {
            return statusCode;
        }

        public String getResponseBody() {
            return responseBody;
        }
    }

    private static final class ProviderStreamState {
        private boolean terminalEventSeen;
        private boolean streamTerminated;
        private boolean sawText;
        private String stopReason = "";
    }

    private TranslationApiClient() {
        throw new AssertionError("No instances");
    }

    public static List<String> listModels(
        String protocol,
        String configuredBaseUrl,
        String apiKey
    ) throws Exception {
        String normalizedProtocol = protocol == null
            ? ""
            : protocol.trim().toLowerCase(Locale.ROOT);
        if (!ProviderWire.isKnownProtocol(normalizedProtocol)) {
            throw new IllegalArgumentException(
                "unsupported API protocol: " + protocol
            );
        }

        String endpoint = resolveModelsEndpoint(
            normalizedProtocol,
            configuredBaseUrl == null ? "" : configuredBaseUrl
        );
        if (ProviderWire.ANTHROPIC.equals(normalizedProtocol)
            && !OpenCodeSession.isGoEndpoint(endpoint)) {
            endpoint = appendQuery(endpoint, "limit=1000");
        }
        HttpURLConnection connection = openConnection(endpoint);
        String key = apiKey == null ? "" : apiKey.trim();

        try {
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(MODEL_READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty(
                "Content-Type",
                "application/json"
            );
            Map<String, String> headers = ProviderWire.modelListHeaders(
                normalizedProtocol,
                key,
                endpoint,
                userAgent()
            );
            for (Map.Entry<String, String> header : headers.entrySet()) {
                connection.setRequestProperty(header.getKey(), header.getValue());
            }

            int statusCode = connection.getResponseCode();
            InputStream responseStream = statusCode >= 400
                ? connection.getErrorStream()
                : connection.getInputStream();
            String responseBody;
            try (InputStream input = responseStream) {
                responseBody = input == null
                    ? ""
                    : IoUtils.readUtf8Limited(
                        input,
                        MAX_MODEL_RESPONSE_BYTES
                    );
            }
            if (statusCode < 200 || statusCode >= 300) {
                throw new IOException(
                    "HTTP "
                        + statusCode
                        + ": "
                        + truncate(redactSecret(responseBody, key), 4096)
                );
            }
            return parseModelIds(responseBody);
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Executes exactly one provider HTTP stream. Network retry ownership lives
     * in the request coordinator so that every attempt gets an isolated
     * decoder and result state.
     */
    public static void streamTranslationAttempt(
        TranslationConfig config,
        String body,
        StreamListener listener,
        int attemptNumber
    ) throws Exception {
        transport.streamTranslationAttempt(
            config,
            body,
            listener,
            attemptNumber
        );
    }

    /** Executes one stream while exposing only a provider-neutral cancel
     * handle to the Translation executor. */
    public static void streamTranslationAttempt(
        TranslationConfig config,
        String body,
        StreamListener listener,
        int attemptNumber,
        AttemptHandle cancellation
    ) throws Exception {
        streamTranslationAttempt(
            config,
            body,
            listener,
            attemptNumber,
            cancellation,
            null
        );
    }

    /** One generation attempt. {@code taskScope} keeps the OpenCode session stable across retries. */
    public static void streamTranslationAttempt(
        TranslationConfig config,
        String body,
        StreamListener listener,
        int attemptNumber,
        AttemptHandle cancellation,
        String taskScope
    ) throws Exception {
        transport.streamTranslationAttempt(
            config,
            body,
            listener,
            attemptNumber,
            cancellation,
            taskScope
        );
    }

    private static void streamTranslationAttemptReal(
        TranslationConfig config,
        String body,
        StreamListener listener,
        int attemptNumber,
        AttemptHandle cancellation,
        String taskScope
    ) throws Exception {
        if (config == null || body == null || listener == null) {
            throw new IllegalArgumentException(
                "config, body, and listener cannot be null"
            );
        }

        StreamTrace trace = new StreamTrace(config.shouldLogApiBodies());
        trace.log("start attempt=" + attemptNumber
            + " protocol=" + config.getProtocol() + " model=" + config.getModel()
            + " stream=" + config.isStreamingResponseEnabled());
        ScheduledFuture<?> waitLog = WAIT_LOGGER.scheduleAtFixedRate(
            () -> trace.log("waiting"),
            WAIT_LOG_INTERVAL_SECONDS,
            WAIT_LOG_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        );
        try {
            if (cancellation != null && cancellation.isCanceled()) {
                throw new InterruptedException("provider attempt canceled");
            }
            try {
                listener.onAttemptStarted(attemptNumber);
            } catch (Exception e) {
                throw new ListenerFailure(e);
            }
            if (cancellation != null && cancellation.isCanceled()) {
                throw new InterruptedException("provider attempt canceled");
            }
            streamTranslationOnce(config, body, listener, cancellation, trace, taskScope);
            trace.stage("completed");
        } catch (Exception e) {
            // Exception messages may contain provider response bodies or URLs.
            trace.log("failed type=" + e.getClass().getSimpleName()
                + " canceled=" + (cancellation != null && cancellation.isCanceled()));
            throw e;
        } finally {
            waitLog.cancel(false);
            trace.log("ended");
        }
    }

    /**
     * Executes one non-streaming Summary Request and returns the parsed
     * provider response envelope. The caller owns retry and schema validation.
     */
    public static JSONObject sendSummaryRequest(
        TranslationConfig config,
        String body
    ) throws Exception {
        return sendSummaryRequest(config, body, null);
    }

    public static JSONObject sendSummaryRequest(
        TranslationConfig config,
        String body,
        String taskScope
    ) throws Exception {
        return transport.sendSummaryRequest(config, body, taskScope);
    }

    private static JSONObject sendSummaryRequestReal(
        TranslationConfig config,
        String body,
        String taskScope
    ) throws Exception {
        if (config == null || body == null) {
            throw new IllegalArgumentException(
                "config and body cannot be null"
            );
        }
        String endpoint = resolveTranslationEndpoint(config, false);
        HttpURLConnection connection = openConnection(endpoint);
        try {
            configureModelPost(connection);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(MODEL_READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setDoOutput(true);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty(
                "Content-Type",
                "application/json; charset=utf-8"
            );
            applyGenerationHeaders(connection, config, endpoint, taskScope);

            byte[] requestBytes = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(requestBytes.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(requestBytes);
                output.flush();
            }

            int statusCode = connection.getResponseCode();
            if (statusCode < 200 || statusCode >= 300) {
                InputStream errorStream = connection.getErrorStream();
                String errorBody;
                try (InputStream input = errorStream) {
                    errorBody = input == null
                        ? ""
                        : IoUtils.readUtf8Limited(
                            input,
                            MAX_ERROR_RESPONSE_BYTES
                        );
                }
                throw new HttpStatusException(
                    statusCode,
                    redactSecret(errorBody, config.getApiKey())
                );
            }

            String responseBody;
            try (InputStream input = connection.getInputStream()) {
                responseBody = IoUtils.readUtf8Limited(
                    input,
                    MAX_MODEL_RESPONSE_BYTES
                );
            }
            try {
                return new JSONObject(responseBody);
            } catch (org.json.JSONException e) {
                throw new IOException(
                    "summary response is not valid JSON",
                    e
                );
            }
        } finally {
            connection.disconnect();
        }
    }

    private static void streamTranslationOnce(
        TranslationConfig config,
        String body,
        StreamListener listener,
        AttemptHandle cancellation,
        StreamTrace trace,
        String taskScope
    ) throws Exception {
        trace.stage("opening_connection");
        String endpoint = resolveTranslationEndpoint(config);
        HttpURLConnection connection = openConnection(endpoint);
        // Do not log credentials, query parameters or arbitrary URL paths.
        String path = connection.getURL().getPath();
        trace.log("endpoint host=" + connection.getURL().getHost()
            + " chatCompletions=" + path.endsWith("/chat/completions")
            + " responses=" + path.endsWith("/responses")
            + " messages=" + path.endsWith("/messages")
            + " generateContent=" + path.contains("GenerateContent")
            + " opencodeSession=" + OpenCodeSession.shouldSend(
                config.getOpenCodeSessionMode(),
                endpoint
            ));
        HttpAttemptHandle concreteCancellation = cancellation
            instanceof HttpAttemptHandle
                ? (HttpAttemptHandle) cancellation
                : null;
        if (concreteCancellation != null) {
            concreteCancellation.attach(connection);
        }
        try {
            if (cancellation != null && cancellation.isCanceled()) {
                throw new InterruptedException("provider attempt canceled");
            }
            configureModelPost(connection);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            // A non-streaming response may stay silent until generation finishes.
            // Zero disables the read timeout; cancellation still disconnects the request.
            connection.setReadTimeout(
                config.isStreamingResponseEnabled() ? TRANSLATION_READ_TIMEOUT_MS : 0
            );
            connection.setInstanceFollowRedirects(false);
            connection.setDoOutput(true);
            connection.setRequestProperty(
                "Accept",
                config.isStreamingResponseEnabled() ? "text/event-stream" : "application/json"
            );
            connection.setRequestProperty(
                "Content-Type",
                "application/json; charset=utf-8"
            );
            applyGenerationHeaders(connection, config, endpoint, taskScope);

            byte[] requestBytes = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(requestBytes.length);
            trace.log("requestBytes=" + requestBytes.length);
            trace.body("request", body, config.getApiKey());
            trace.stage("connecting_output");
            try (OutputStream output = connection.getOutputStream()) {
                trace.stage("writing_request");
                output.write(requestBytes);
                output.flush();
            }

            trace.stage("waiting_http_status");
            int statusCode = connection.getResponseCode();
            trace.log("httpStatus=" + statusCode);
            if (statusCode < 200 || statusCode >= 300) {
                trace.stage("reading_error_body");
                InputStream errorStream = connection.getErrorStream();
                String errorBody;
                try (InputStream input = errorStream) {
                    errorBody = input == null
                        ? ""
                        : IoUtils.readUtf8Limited(
                            input,
                            MAX_ERROR_RESPONSE_BYTES
                        );
                }
                trace.body("http_error", errorBody, config.getApiKey());
                throw new HttpStatusException(
                    statusCode,
                    redactSecret(errorBody, config.getApiKey())
                );
            }

            ProviderStreamState state = new ProviderStreamState();
            StreamListener tracedListener = new StreamListener() {
                @Override
                public boolean requiresStreamTerminator() { return listener.requiresStreamTerminator(); }

                @Override
                public void onAttemptStarted(int attemptNumber) throws Exception {
                    listener.onAttemptStarted(attemptNumber);
                }

                @Override
                public void onTextDelta(String text) throws Exception {
                    boolean first = trace.textChars == 0;
                    trace.textChars += text.length();
                    trace.phase = "text_callback";
                    if (first) {
                        trace.log("first_text");
                    }
                    listener.onTextDelta(text);
                    trace.phase = "dispatching_event";
                }

                @Override
                public void onStreamCompleted(String stopReason) throws Exception {
                    listener.onStreamCompleted(stopReason);
                }
            };
            if (!config.isStreamingResponseEnabled()) {
                trace.stage("reading_response_body");
                String responseBody;
                try (InputStream input = connection.getInputStream()) {
                    responseBody = IoUtils.readUtf8Limited(input, MAX_TRANSLATION_RESPONSE_BYTES);
                }
                trace.body("response", responseBody, config.getApiKey());
                trace.stage("parsing_response");
                dispatchCompleteResponse(config.getProtocol(), responseBody, tracedListener, state);
                trace.terminalSeen = state.terminalEventSeen;
                trace.log("response_received normalStop="
                    + isNormalStopReason(config.getProtocol(), state.stopReason));
            } else {
                trace.stage("reading_stream");
                try (InputStream input = connection.getInputStream();
                     BufferedReader reader = new BufferedReader(
                         new InputStreamReader(input, StandardCharsets.UTF_8)
                     )) {
                    readSse(
                        reader,
                        (eventName, data) -> {
                            trace.events++;
                            trace.phase = "dispatching_event";
                            if (trace.events == 1) {
                                trace.log("first_event");
                            }
                            if ("[DONE]".equals(data)) {
                                trace.log("done_marker");
                            }
                            dispatchProviderEvent(
                                config.getProtocol(), eventName, data, tracedListener, state
                            );
                            if (state.terminalEventSeen && !trace.terminalSeen) {
                                trace.terminalSeen = true;
                                trace.log("terminal_event normalStop="
                                    + isNormalStopReason(config.getProtocol(), state.stopReason));
                            }
                            trace.phase = "reading_stream";
                        },
                        trace,
                        config.getApiKey()
                    );
                    trace.stage("stream_eof");
                } catch (IOException e) {
                    if (listener.requiresStreamTerminator() && trace.events > 0
                        && !(e instanceof SocketTimeoutException)) {
                        throw new IncompleteResponseException("provider stream was interrupted before completion");
                    }
                    throw e;
                }
            }

            trace.stage("validating_stream");
            if (listener.requiresStreamTerminator()
                && ("refusal".equals(state.stopReason) || "content_filter".equals(state.stopReason))) {
                throw new GenerationStoppedException(state.stopReason);
            }
            if (!state.terminalEventSeen || (config.isStreamingResponseEnabled()
                && listener.requiresStreamTerminator() && !state.streamTerminated)) {
                throw new IncompleteResponseException(
                    "provider stream ended without a terminal event"
                );
            }
            if (!isNormalStopReason(
                    config.getProtocol(),
                    state.stopReason
                )) {
                throw new GenerationStoppedException(state.stopReason.isEmpty() ? "<missing>" : state.stopReason);
            }
            try {
                trace.stage("completion_callback");
                listener.onStreamCompleted(state.stopReason);
            } catch (Exception e) {
                throw new ListenerFailure(e);
            }
        } finally {
            if (concreteCancellation != null) {
                concreteCancellation.detach(connection);
            }
            connection.disconnect();
        }
    }

    private interface SseEventConsumer {
        void accept(String eventName, String data) throws Exception;
    }

    /** Feed non-streaming provider text through the same executor event decoder. */
    private static void dispatchCompleteResponse(
        String protocol,
        String responseBody,
        StreamListener listener,
        ProviderStreamState state
    ) throws Exception {
        JSONObject response = new JSONObject(responseBody);
        ProviderWire.ParsedText parsed;
        try {
            parsed = ProviderWire.parseComplete(
                protocol,
                response,
                listener.requiresStreamTerminator()
            );
        } catch (ProviderWire.AbnormalStop stop) {
            throw new GenerationStoppedException(stop.reason);
        }
        state.stopReason = parsed.stopReason;
        state.terminalEventSeen = !state.stopReason.isEmpty();
        if (!parsed.text.isEmpty()) {
            try {
                listener.onTextDelta(parsed.text);
            } catch (Exception e) {
                throw new ListenerFailure(e);
            }
        }
    }

    private static void readSse(
        BufferedReader reader,
        SseEventConsumer consumer,
        StreamTrace trace,
        String apiKey
    ) throws Exception {
        String eventName = "";
        StringBuilder data = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            trace.lines++;
            trace.lastLineAt = SystemClock.elapsedRealtime();
            // Capture before parsing/listener callbacks, including thinking,
            // heartbeat lines, terminal markers and malformed provider events.
            trace.body("sse_line", line, apiKey);
            if (trace.lines == 1) {
                trace.log("first_line");
            }
            if (line.isEmpty()) {
                if (data.length() > 0) {
                    consumer.accept(eventName, data.toString());
                }
                eventName = "";
                data.setLength(0);
                continue;
            }
            if (line.startsWith(":")) {
                continue;
            }
            if (line.startsWith("event:")) {
                eventName = line.substring("event:".length()).trim();
            } else if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(line.substring("data:".length()).trim());
            }
        }
        if (data.length() > 0) {
            consumer.accept(eventName, data.toString());
        }
    }

    private static void dispatchProviderEvent(
        String protocol,
        String eventName,
        String data,
        StreamListener listener,
        ProviderStreamState state
    ) throws Exception {
        ProviderWire.StreamProgress progress = new ProviderWire.StreamProgress();
        progress.terminalEventSeen = state.terminalEventSeen;
        progress.streamTerminated = state.streamTerminated;
        progress.sawText = state.sawText;
        progress.stopReason = state.stopReason;
        String text;
        try {
            text = ProviderWire.parseStreamEvent(
                protocol,
                eventName,
                data,
                progress,
                listener.requiresStreamTerminator()
            );
        } catch (ProviderWire.AbnormalStop stop) {
            throw new GenerationStoppedException(stop.reason);
        }
        state.terminalEventSeen = progress.terminalEventSeen;
        state.streamTerminated = progress.streamTerminated;
        state.sawText = progress.sawText;
        state.stopReason = progress.stopReason;
        if (!text.isEmpty()) {
            try {
                listener.onTextDelta(text);
            } catch (Exception e) {
                throw new ListenerFailure(e);
            }
        }
    }

    private static boolean isNormalStopReason(
        String protocol,
        String stopReason
    ) {
        return ProviderWire.isNormalStop(protocol, stopReason);
    }

    static String resolveModelsEndpoint(
        String protocol,
        String configuredBaseUrl
    ) {
        return ProviderWire.resolveModelsEndpoint(
            protocol,
            configuredBaseUrl == null ? "" : configuredBaseUrl
        );
    }

    static String resolveTranslationEndpoint(TranslationConfig config) {
        return resolveTranslationEndpoint(
            config,
            config.isStreamingResponseEnabled()
        );
    }

    static String resolveTranslationEndpoint(
        TranslationConfig config,
        boolean streaming
    ) {
        return ProviderWire.resolveGenerationEndpoint(
            config.getProtocol(),
            config.getApiUrl(),
            config.getModel(),
            streaming
        );
    }

    private static HttpURLConnection openConnection(String endpoint)
        throws Exception {
        URI uri = new URI(endpoint);
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme)
            && !"http".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException(
                "API URL must use http or https"
            );
        }
        return (HttpURLConnection) uri.toURL().openConnection();
    }

    private static void configureModelPost(HttpURLConnection connection) throws ProtocolException {
        connection.setRequestMethod("POST");
        // The native client has no referring web page.
        connection.setRequestProperty("Origin", "null");
        connection.setRequestProperty("Referer", "about:blank");
    }

    private static void applyGenerationHeaders(
        HttpURLConnection connection,
        TranslationConfig config,
        String endpoint,
        String taskScope
    ) {
        boolean thinkingBeta = ProviderWire.ANTHROPIC.equals(config.getProtocol())
            && config.shouldSendThinkingParameters();
        Map<String, String> headers = ProviderWire.generationHeaders(
            config.getProtocol(),
            config.getApiKey(),
            endpoint,
            config.getOpenCodeSessionMode(),
            taskScope,
            userAgent(),
            thinkingBeta
        );
        for (Map.Entry<String, String> header : headers.entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
    }

    private static String userAgent() {
        return OpenCodeSession.userAgent(BuildConfig.VERSION_NAME);
    }

    private static List<String> parseModelIds(String responseBody)
        throws Exception {
        return ProviderWire.parseModelIds(responseBody);
    }

    public static boolean isRetryableNetworkException(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof IOException
                || current instanceof SocketTimeoutException
                || current instanceof SocketException
                || current instanceof UnknownHostException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    public static boolean isRetryableHttpStatus(int statusCode) {
        return statusCode == 408
            || statusCode == 429
            || (statusCode >= 500 && statusCode <= 599);
    }

    public static void waitBeforeRetry(int retryNumber)
        throws InterruptedException {
        int exponent = Math.min(Math.max(retryNumber - 1, 0), 3);
        long delayMs = Math.min(
            RETRY_BASE_DELAY_MS * (1L << exponent),
            RETRY_MAX_DELAY_MS
        );
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    public static void logNetworkRetry(
        String reason,
        int retry,
        int maxRetries
    ) {
        Log.w(
            TAG,
            "Retrying translation stream after "
                + reason
                + " (retry "
                + retry
                + "/"
                + maxRetries
                + ")"
        );
    }

    private static String appendQuery(String url, String query) {
        return url + (url.contains("?") ? "&" : "?") + query;
    }

    private static String formatElapsed(long elapsedMs) {
        long totalSeconds = Math.max(0L, elapsedMs) / 1_000L;
        long minutes = totalSeconds / 60L;
        long seconds = totalSeconds % 60L;
        return minutes + "m" + seconds + "s";
    }

    private static String redactSecret(String value, String secret) {
        if (value == null || secret == null || secret.isEmpty()) {
            return value == null ? "" : value;
        }
        return value.replace(secret, "[REDACTED]");
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.trim().isEmpty()
            ? error.getClass().getSimpleName()
            : message;
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLength
            ? value
            : value.substring(0, maxLength);
    }
}
