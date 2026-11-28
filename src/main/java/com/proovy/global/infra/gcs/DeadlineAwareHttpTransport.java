package com.proovy.global.infra.gcs;

import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * {@link GcsDeadlineContext}의 남은 wall-clock 예산을 실제 HTTP 소켓 connect/read 타임아웃,
 * 요청 본문 스트리밍 쓰기, 응답 본문 스트리밍 읽기 전체에 집행하는 {@link HttpTransport}.
 *
 * <p>개별 TCP 청크가 느리게 도착(trickle)하거나 SDK 재시도가 발생해도 매 시도·청크마다
 * 남은 예산을 재계산하여 초과 시 즉시 연결을 끊고 {@link SocketTimeoutException}을 발생시킨다.
 */
public final class DeadlineAwareHttpTransport extends HttpTransport {

    private static final String[] SUPPORTED_METHODS = {
            "DELETE", "GET", "HEAD", "OPTIONS", "POST", "PUT", "TRACE"
    };

    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 30_000;

    @Override
    public boolean supportsMethod(String method) {
        return method != null && Arrays.binarySearch(SUPPORTED_METHODS, method) >= 0;
    }

    @Override
    protected LowLevelHttpRequest buildRequest(String method, String url) throws IOException {
        Long remaining = GcsDeadlineContext.remainingBudgetMsOrNull();
        if (remaining != null && remaining <= 0L) {
            throw new SocketTimeoutException("GCS RPC deadline exceeded before opening HTTP connection");
        }
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(false);
        return new DeadlineAwareLowLevelHttpRequest(conn, method);
    }

    private static final class DeadlineAwareLowLevelHttpRequest extends LowLevelHttpRequest {

        private final HttpURLConnection connection;
        private final String method;
        private int connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        private int readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

        private DeadlineAwareLowLevelHttpRequest(HttpURLConnection connection, String method) {
            this.connection = connection;
            this.method = method;
        }

        @Override
        public void addHeader(String name, String value) {
            connection.addRequestProperty(name, value);
        }

        @Override
        public void setTimeout(int connectTimeout, int readTimeout) {
            this.connectTimeoutMs = connectTimeout;
            this.readTimeoutMs = readTimeout;
        }

        @Override
        public LowLevelHttpResponse execute() throws IOException {
            int effectiveConnect = clampTimeoutToDeadline(connectTimeoutMs, DEFAULT_CONNECT_TIMEOUT_MS);
            int effectiveRead = clampTimeoutToDeadline(readTimeoutMs, DEFAULT_READ_TIMEOUT_MS);
            connection.setConnectTimeout(effectiveConnect);
            connection.setReadTimeout(effectiveRead);

            if (getStreamingContent() != null) {
                String contentType = getContentType();
                if (contentType != null) {
                    connection.setRequestProperty("Content-Type", contentType);
                }
                String contentEncoding = getContentEncoding();
                if (contentEncoding != null) {
                    connection.setRequestProperty("Content-Encoding", contentEncoding);
                }
                long contentLength = getContentLength();
                if (contentLength >= 0L) {
                    connection.setRequestProperty("Content-Length", Long.toString(contentLength));
                }
                if ("POST".equals(method) || "PUT".equals(method) || contentLength != 0L) {
                    connection.setDoOutput(true);
                    if (contentLength >= 0L && contentLength <= Integer.MAX_VALUE) {
                        connection.setFixedLengthStreamingMode((int) contentLength);
                    } else if (contentLength > Integer.MAX_VALUE) {
                        connection.setFixedLengthStreamingMode(contentLength);
                    } else {
                        connection.setChunkedStreamingMode(0);
                    }
                    try (OutputStream out = new DeadlineEnforcingOutputStream(connection.getOutputStream(), connection)) {
                        getStreamingContent().writeTo(out);
                        out.flush();
                    } catch (IOException ioEx) {
                        connection.disconnect();
                        throw ioEx;
                    }
                }
            } else if ("POST".equals(method) || "PUT".equals(method)) {
                connection.setRequestProperty("Content-Length", "0");
            }

            if (GcsDeadlineContext.isExpired()) {
                connection.disconnect();
                throw new SocketTimeoutException("GCS RPC deadline exceeded before receiving response");
            }

            boolean succeeded = false;
            try {
                connection.connect();
                DeadlineAwareLowLevelHttpResponse response = new DeadlineAwareLowLevelHttpResponse(connection);
                if (GcsDeadlineContext.isExpired()) {
                    response.disconnect();
                    throw new SocketTimeoutException("GCS RPC deadline exceeded upon response headers");
                }
                succeeded = true;
                return response;
            } finally {
                if (!succeeded) {
                    connection.disconnect();
                }
            }
        }

        private static int clampTimeoutToDeadline(int configuredMs, int fallbackMs) throws SocketTimeoutException {
            int base = configuredMs > 0 ? configuredMs : fallbackMs;
            Long remaining = GcsDeadlineContext.remainingBudgetMsOrNull();
            if (remaining == null) {
                return base;
            }
            if (remaining <= 0L) {
                throw new SocketTimeoutException("GCS RPC deadline exceeded");
            }
            int boundedRemaining = (int) Math.min(remaining, Integer.MAX_VALUE);
            return Math.max(1, Math.min(base, boundedRemaining));
        }
    }

    private static final class DeadlineAwareLowLevelHttpResponse extends LowLevelHttpResponse {

        private final HttpURLConnection connection;
        private final int statusCode;
        private final String responseMessage;
        private final List<String> headerNames = new ArrayList<>();
        private final List<String> headerValues = new ArrayList<>();

        private DeadlineAwareLowLevelHttpResponse(HttpURLConnection connection) throws IOException {
            this.connection = connection;
            int code = connection.getResponseCode();
            this.statusCode = code == -1 ? 0 : code;
            this.responseMessage = connection.getResponseMessage();
            for (Map.Entry<String, List<String>> entry : connection.getHeaderFields().entrySet()) {
                String key = entry.getKey();
                if (key != null && entry.getValue() != null) {
                    for (String val : entry.getValue()) {
                        if (val != null) {
                            headerNames.add(key);
                            headerValues.add(val);
                        }
                    }
                }
            }
        }

        @Override
        public InputStream getContent() throws IOException {
            InputStream raw;
            try {
                raw = connection.getInputStream();
            } catch (IOException ioe) {
                raw = connection.getErrorStream();
            }
            if (raw == null) {
                return null;
            }
            return new DeadlineEnforcingInputStream(raw, connection);
        }

        @Override
        public String getContentEncoding() {
            return connection.getContentEncoding();
        }

        @Override
        public long getContentLength() {
            return connection.getContentLengthLong();
        }

        @Override
        public String getContentType() {
            return connection.getContentType();
        }

        @Override
        public String getStatusLine() {
            String result = connection.getHeaderField(0);
            return result != null && result.startsWith("HTTP/1.") ? result : null;
        }

        @Override
        public int getStatusCode() {
            return statusCode;
        }

        @Override
        public String getReasonPhrase() {
            return responseMessage;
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
            connection.disconnect();
        }
    }

    static final class DeadlineEnforcingInputStream extends FilterInputStream {

        private final HttpURLConnection connection;

        DeadlineEnforcingInputStream(InputStream in, HttpURLConnection connection) {
            super(in);
            this.connection = connection;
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
                if (connection != null) {
                    connection.disconnect();
                }
                throw new SocketTimeoutException("GCS stream read deadline exceeded");
            }
        }
    }

    private static final class DeadlineEnforcingOutputStream extends FilterOutputStream {

        private final HttpURLConnection connection;

        private DeadlineEnforcingOutputStream(OutputStream out, HttpURLConnection connection) {
            super(out);
            this.connection = connection;
        }

        @Override
        public void write(int b) throws IOException {
            checkDeadline();
            out.write(b);
            checkDeadline();
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            checkDeadline();
            out.write(b, off, len);
            checkDeadline();
        }

        private void checkDeadline() throws SocketTimeoutException {
            if (GcsDeadlineContext.isExpired()) {
                connection.disconnect();
                throw new SocketTimeoutException("GCS stream write deadline exceeded");
            }
        }
    }
}
