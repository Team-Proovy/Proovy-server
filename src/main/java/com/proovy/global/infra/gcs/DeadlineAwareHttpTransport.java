package com.proovy.global.infra.gcs;

import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;
import com.google.api.client.util.StreamingContent;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JDK 21 비동기 NIO {@link HttpClient}와 단일 절대 deadline 워치독을 결합해
 * TCP connect, 요청 본문 스트리밍 쓰기(송신 버퍼 차단 포함), 응답 헤더 수신(느린 trickle 헤더 포함),
 * 응답 본문 스트리밍 읽기(예산 소진 직후 지연 포함) 전 구간을 절대 wall-clock deadline에 즉시 취소하는
 * {@link HttpTransport}.
 *
 * <p>{@code HttpURLConnection}의 {@code synchronized disconnect()} 블로킹 한계와 쓰기 타임아웃 부재를 제거하여,
 * 피어가 응답 헤더를 찔끔 보내거나 송신 버퍼를 채울 만큼 큰 요청 본문을 읽지 않아도
 * 정확히 절대 deadline 시점에 {@link CompletableFuture#cancel(boolean)}로 NIO 소켓을 닫고
 * {@link SocketTimeoutException}을 발생시킨다.
 */
public final class DeadlineAwareHttpTransport extends HttpTransport {

    private static final String[] SUPPORTED_METHODS = {
            "DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT", "TRACE"
    };

    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "connection", "content-length", "expect", "host", "upgrade"
    );

    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 30_000;
    private static final int INLINE_BODY_THRESHOLD_BYTES = 64 * 1024;
    private static final int PIPE_BUFFER_BYTES = 64 * 1024;

    private static final HttpClient SHARED_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofMillis(DEFAULT_CONNECT_TIMEOUT_MS))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    private static final ScheduledThreadPoolExecutor DEADLINE_WATCHDOG = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "gcs-deadline-watchdog");
        thread.setDaemon(true);
        return thread;
    });

    static {
        DEADLINE_WATCHDOG.setRemoveOnCancelPolicy(true);
    }

    @Override
    public boolean supportsMethod(String method) {
        return method != null && Arrays.binarySearch(SUPPORTED_METHODS, method) >= 0;
    }

    @Override
    protected LowLevelHttpRequest buildRequest(String method, String url) throws IOException {
        Long remainingNanos = GcsDeadlineContext.remainingNanosOrNull();
        if (remainingNanos != null && remainingNanos <= 0L) {
            throw new SocketTimeoutException("GCS RPC deadline exceeded before opening HTTP request");
        }
        return new DeadlineAwareLowLevelHttpRequest(method, URI.create(url));
    }

    private static final class DeadlineAwareLowLevelHttpRequest extends LowLevelHttpRequest {

        private final String method;
        private final URI uri;
        private final List<String[]> headers = new ArrayList<>();
        private int connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private int readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

        private DeadlineAwareLowLevelHttpRequest(String method, URI uri) {
            this.method = method;
            this.uri = uri;
        }

        @Override
        public void addHeader(String name, String value) {
            if (name == null || value == null) {
                return;
            }
            if (RESTRICTED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                return;
            }
            headers.add(new String[] {name, value});
        }

        @Override
        public void setTimeout(int connectTimeout, int readTimeout) {
            this.connectTimeoutMs = connectTimeout;
            this.readTimeoutMs = readTimeout;
        }

        @Override
        public LowLevelHttpResponse execute() throws IOException {
            long phaseTimeoutNanos = effectiveTimeoutNanos(readTimeoutMs, DEFAULT_READ_TIMEOUT_MS);
            if (phaseTimeoutNanos <= 0L) {
                throw new SocketTimeoutException("GCS RPC deadline exceeded before execute");
            }

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                    .version(HttpClient.Version.HTTP_1_1)
                    .timeout(Duration.ofNanos(Math.max(1_000_000L, phaseTimeoutNanos)));

            for (String[] header : headers) {
                reqBuilder.header(header[0], header[1]);
            }

            StreamingContent streamingContent = getStreamingContent();
            if (streamingContent != null) {
                if (getContentType() != null && !hasHeader("content-type")) {
                    reqBuilder.header("Content-Type", getContentType());
                }
                if (getContentEncoding() != null && !hasHeader("content-encoding")) {
                    reqBuilder.header("Content-Encoding", getContentEncoding());
                }
            }

            PipedInputStream pipedIn = null;
            Thread writerThread = null;
            AtomicReference<Throwable> writerFailure = new AtomicReference<>();

            try {
                HttpRequest.BodyPublisher bodyPublisher;
                if (streamingContent == null) {
                    bodyPublisher = HttpRequest.BodyPublishers.noBody();
                } else {
                    long contentLength = getContentLength();
                    if (contentLength == 0L) {
                        bodyPublisher = HttpRequest.BodyPublishers.noBody();
                    } else if (contentLength > 0L && contentLength <= INLINE_BODY_THRESHOLD_BYTES) {
                        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) contentLength);
                        streamingContent.writeTo(baos);
                        if (GcsDeadlineContext.isExpired()) {
                            throw new SocketTimeoutException("GCS upload deadline exceeded while preparing payload");
                        }
                        bodyPublisher = HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray());
                    } else {
                        PipedInputStream in = new PipedInputStream(PIPE_BUFFER_BYTES);
                        PipedOutputStream out = new PipedOutputStream(in);
                        pipedIn = in;
                        final StreamingContent contentRef = streamingContent;
                        writerThread = Thread.ofVirtual().name("gcs-upload-stream").start(() -> {
                            try (PipedOutputStream closableOut = out) {
                                contentRef.writeTo(closableOut);
                                closableOut.flush();
                            } catch (Throwable t) {
                                writerFailure.compareAndSet(null, t);
                            }
                        });
                        final PipedInputStream streamForPublisher = in;
                        HttpRequest.BodyPublisher streamPub = HttpRequest.BodyPublishers.ofInputStream(
                                () -> streamForPublisher);
                        bodyPublisher = contentLength > 0L
                                ? HttpRequest.BodyPublishers.fromPublisher(streamPub, contentLength)
                                : streamPub;
                    }
                }

                reqBuilder.method(method, bodyPublisher);
                HttpRequest request = reqBuilder.build();

                // 요청 전송(connect + 대용량 본문 write/flush + 응답 헤더 완료) 전체를 절대 deadline으로 대기·취소한다.
                if (effectiveTimeoutNanos(readTimeoutMs, DEFAULT_READ_TIMEOUT_MS) <= 0L) {
                    throw new SocketTimeoutException("GCS RPC deadline exceeded before send");
                }

                CompletableFuture<HttpResponse<InputStream>> future =
                        SHARED_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());

                HttpResponse<InputStream> response;
                try {
                    long waitNanos = effectiveTimeoutNanos(readTimeoutMs, DEFAULT_READ_TIMEOUT_MS);
                    response = future.get(Math.max(0L, waitNanos), TimeUnit.NANOSECONDS);
                } catch (TimeoutException te) {
                    future.cancel(true);
                    throw new SocketTimeoutException("GCS HTTP request/headers/upload deadline exceeded");
                } catch (InterruptedException ie) {
                    future.cancel(true);
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during GCS HTTP request", ie);
                } catch (ExecutionException ee) {
                    Throwable cause = ee.getCause();
                    Throwable wf = writerFailure.get();
                    if (wf instanceof SocketTimeoutException ste) {
                        throw ste;
                    }
                    if (cause instanceof HttpTimeoutException timeout) {
                        var socketTimeout = new SocketTimeoutException(timeout.getMessage());
                        socketTimeout.initCause(timeout);
                        throw socketTimeout;
                    }
                    if (cause instanceof IOException ioe) {
                        throw ioe;
                    }
                    if (cause instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IOException("GCS HTTP execution failed", cause);
                }

                // 응답 헤더 수신 직후 남은 예산을 재검사해, 만료됐으면 즉시 응답 스트림을 닫고 중단한다.
                long bodyRemainingNanos = effectiveTimeoutNanos(readTimeoutMs, DEFAULT_READ_TIMEOUT_MS);
                if (bodyRemainingNanos <= 0L) {
                    future.cancel(true);
                    closeQuietly(response.body());
                    throw new SocketTimeoutException("GCS HTTP deadline exceeded upon response headers");
                }

                return new DeadlineAwareLowLevelHttpResponse(response, future, bodyRemainingNanos);
            } finally {
                interruptQuietly(writerThread);
                closeQuietly(pipedIn);
            }
        }

        private boolean hasHeader(String lowerName) {
            for (String[] h : headers) {
                if (h[0].equalsIgnoreCase(lowerName)) {
                    return true;
                }
            }
            return false;
        }

        private static long effectiveTimeoutNanos(int configuredMs, int fallbackMs) {
            long baseNanos = TimeUnit.MILLISECONDS.toNanos(configuredMs > 0 ? configuredMs : fallbackMs);
            Long contextRemaining = GcsDeadlineContext.remainingNanosOrNull();
            if (contextRemaining == null) {
                return baseNanos;
            }
            if (contextRemaining <= 0L) {
                return 0L;
            }
            return Math.min(baseNanos, contextRemaining);
        }
    }

    private static final class DeadlineAwareLowLevelHttpResponse extends LowLevelHttpResponse {

        private final HttpResponse<InputStream> response;
        private final CompletableFuture<HttpResponse<InputStream>> exchangeFuture;
        private final long bodyRemainingNanos;
        private final List<String> headerNames = new ArrayList<>();
        private final List<String> headerValues = new ArrayList<>();
        private final AtomicBoolean disconnected = new AtomicBoolean(false);
        private volatile DeadlineCancellingInputStream wrappedBody;

        private DeadlineAwareLowLevelHttpResponse(
                HttpResponse<InputStream> response,
                CompletableFuture<HttpResponse<InputStream>> exchangeFuture,
                long bodyRemainingNanos) {
            this.response = response;
            this.exchangeFuture = exchangeFuture;
            this.bodyRemainingNanos = bodyRemainingNanos;
            for (Map.Entry<String, List<String>> entry : response.headers().map().entrySet()) {
                String name = entry.getKey();
                if (name != null && entry.getValue() != null) {
                    for (String val : entry.getValue()) {
                        if (val != null) {
                            headerNames.add(name);
                            headerValues.add(val);
                        }
                    }
                }
            }
        }

        @Override
        public InputStream getContent() throws IOException {
            InputStream raw = response.body();
            if (raw == null) {
                return null;
            }
            if (wrappedBody == null) {
                Long scopeRemaining = GcsDeadlineContext.remainingNanosOrNull();
                long remNanos = scopeRemaining == null
                        ? bodyRemainingNanos
                        : Math.min(bodyRemainingNanos, scopeRemaining);
                if (remNanos <= 0L) {
                    disconnect();
                    throw new SocketTimeoutException("GCS response body deadline exceeded before read");
                }
                wrappedBody = new DeadlineCancellingInputStream(raw, exchangeFuture, remNanos);
            }
            return wrappedBody;
        }

        @Override
        public String getContentEncoding() {
            return response.headers().firstValue("Content-Encoding").orElse(null);
        }

        @Override
        public long getContentLength() {
            return response.headers().firstValueAsLong("Content-Length").orElse(-1L);
        }

        @Override
        public String getContentType() {
            return response.headers().firstValue("Content-Type").orElse(null);
        }

        @Override
        public String getStatusLine() {
            return "HTTP/1.1 " + response.statusCode();
        }

        @Override
        public int getStatusCode() {
            return response.statusCode();
        }

        @Override
        public String getReasonPhrase() {
            return "";
        }

        @Override
        public int getHeaderCount() {
            return headerNames.size();
        }

        @Override
        public String getHeaderName(int index) {
            return headerNames.get(index);
        }

        @Override
        public String getHeaderValue(int index) {
            return headerValues.get(index);
        }

        @Override
        public void disconnect() {
            if (disconnected.compareAndSet(false, true)) {
                if (wrappedBody != null) {
                    closeQuietly(wrappedBody);
                } else {
                    closeQuietly(response.body());
                }
                exchangeFuture.cancel(true);
            }
        }
    }

    /**
     * 응답 본문 스트림에 절대 deadline 워치독을 부착하여,
     * 진행 중인 {@code read()}가 남은 예산 시점에 정체되거나 trickle 중이면 소켓과 스트림을 강제 종료해
     * 즉시 {@link SocketTimeoutException}으로 깨어나게 한다.
     */
    private static final class DeadlineCancellingInputStream extends FilterInputStream {

        private final CompletableFuture<?> exchangeFuture;
        private final AtomicBoolean timedOut = new AtomicBoolean(false);
        private final ScheduledFuture<?> killerTask;

        private DeadlineCancellingInputStream(
                InputStream in,
                CompletableFuture<?> exchangeFuture,
                long remainingNanos) {
            super(in);
            this.exchangeFuture = exchangeFuture;
            this.killerTask = DEADLINE_WATCHDOG.schedule(() -> {
                timedOut.set(true);
                exchangeFuture.cancel(true);
                closeQuietly(in);
            }, Math.max(1L, remainingNanos), TimeUnit.NANOSECONDS);
        }

        @Override
        public int read() throws IOException {
            checkBeforeRead();
            try {
                int b = super.read();
                checkAfterRead();
                return b;
            } catch (IOException ioe) {
                if (timedOut.get() || GcsDeadlineContext.isExpired()) {
                    throw new SocketTimeoutException("GCS response stream read deadline exceeded");
                }
                throw ioe;
            }
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            checkBeforeRead();
            try {
                int n = super.read(b, off, len);
                checkAfterRead();
                return n;
            } catch (IOException ioe) {
                if (timedOut.get() || GcsDeadlineContext.isExpired()) {
                    throw new SocketTimeoutException("GCS response stream read deadline exceeded");
                }
                throw ioe;
            }
        }

        @Override
        public void close() throws IOException {
            killerTask.cancel(false);
            super.close();
        }

        private void checkBeforeRead() throws SocketTimeoutException {
            if (timedOut.get() || GcsDeadlineContext.isExpired()) {
                timedOut.set(true);
                killerTask.cancel(false);
                exchangeFuture.cancel(true);
                closeQuietly(in);
                throw new SocketTimeoutException("GCS response stream read deadline exceeded");
            }
        }

        private void checkAfterRead() throws SocketTimeoutException {
            if (timedOut.get() || GcsDeadlineContext.isExpired()) {
                timedOut.set(true);
                killerTask.cancel(false);
                exchangeFuture.cancel(true);
                closeQuietly(in);
                throw new SocketTimeoutException("GCS response stream read deadline exceeded");
            }
        }
    }

    static final class DeadlineEnforcingInputStream extends FilterInputStream {

        DeadlineEnforcingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            checkDeadline();
            int b = super.read();
            checkDeadline();
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            checkDeadline();
            int n = super.read(b, off, len);
            checkDeadline();
            return n;
        }

        private void checkDeadline() throws SocketTimeoutException {
            if (GcsDeadlineContext.isExpired()) {
                throw new SocketTimeoutException("GCS stream deadline exceeded");
            }
        }
    }

    private static void closeQuietly(AutoCloseable closable) {
        if (closable != null) {
            try {
                closable.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void interruptQuietly(Thread t) {
        if (t != null) {
            t.interrupt();
        }
    }
}
