package com.proovy.global.infra.gcs;

import com.google.api.gax.retrying.RetrySettings;
import com.google.auth.Credentials;
import com.google.auth.oauth2.ComputeEngineCredentials;
import com.google.auth.oauth2.ImpersonatedCredentials;
import com.google.cloud.ReadChannel;
import com.google.cloud.http.HttpTransportOptions;
import com.google.cloud.storage.*;
import com.proovy.global.config.GcsProperties;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.maintenance.DbDeadlineSupport;
import com.proovy.global.response.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Slf4j
@Service
public class GcsServiceImpl implements GcsService {

    private final Storage storage;
    private final String bucketName;
    private final String endpoint;
    private final GcsLocalSigning localSigning;

    @Autowired
    public GcsServiceImpl(Storage storage, GcsProperties gcsProperties, GcsLocalSigning localSigning) {
        this(storage, gcsProperties.bucket(), gcsProperties.endpoint(), localSigning);
    }

    public GcsServiceImpl(Storage storage, String bucketName, String endpoint, GcsLocalSigning localSigning) {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.bucketName = Objects.requireNonNull(bucketName, "bucketName");
        this.endpoint = endpoint;
        this.localSigning = localSigning != null ? localSigning : GcsLocalSigning.disabled();
    }

    private static final long MAX_SCOPED_RPC_TIMEOUT_MS = 30_000L;
    private static final int MAX_CONCURRENT_BOUNDED_SIGNS = 4;
    private static final Semaphore BOUNDED_SIGN_PERMITS = new Semaphore(MAX_CONCURRENT_BOUNDED_SIGNS);
    private static final ExecutorService BOUNDED_SIGN_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * 활성 {@link GcsDeadlineContext}가 있으면 호출 직전 만료 여부를 검사하고,
     * 남은 wall-clock 예산으로 HTTP connect/read 타임아웃과 SDK {@link RetrySettings}를 구속한
     * {@link Storage} 클라이언트를 반환한다.
     */
    private Storage clientForRemainingBudget() {
        Long remainingMs = GcsDeadlineContext.requireRemainingBudgetMsOrNull();
        if (remainingMs == null) {
            return storage;
        }
        StorageOptions baseOptions = storage.getOptions();
        if (baseOptions == null) {
            return storage;
        }
        int timeoutMs = (int) Math.max(1L, Math.min(remainingMs, MAX_SCOPED_RPC_TIMEOUT_MS));
        HttpTransportOptions transportOptions = HttpTransportOptions.newBuilder()
                .setConnectTimeout(timeoutMs)
                .setReadTimeout(timeoutMs)
                .setHttpTransportFactory(DeadlineAwareHttpTransport::new)
                .build();
        org.threeten.bp.Duration rpcTimeout = org.threeten.bp.Duration.ofMillis(timeoutMs);
        long initialRetryDelayMs = Math.max(1L, Math.min(100L, timeoutMs / 4L));
        long maxRetryDelayMs = Math.max(initialRetryDelayMs, Math.min(250L, timeoutMs / 2L));
        RetrySettings retrySettings = RetrySettings.newBuilder()
                .setTotalTimeout(rpcTimeout)
                .setInitialRpcTimeout(rpcTimeout)
                .setMaxRpcTimeout(rpcTimeout)
                .setRpcTimeoutMultiplier(1.0)
                .setInitialRetryDelay(org.threeten.bp.Duration.ofMillis(initialRetryDelayMs))
                .setMaxRetryDelay(org.threeten.bp.Duration.ofMillis(maxRetryDelayMs))
                .setRetryDelayMultiplier(1.0)
                .setMaxAttempts(timeoutMs < 500 ? 1 : 2)
                .build();
        StorageOptions.Builder builder = baseOptions.toBuilder()
                .setTransportOptions(transportOptions)
                .setRetrySettings(retrySettings);
        Credentials boundedCreds = bindDeadlineTransport(baseOptions.getCredentials());
        if (boundedCreds != null) {
            builder.setCredentials(boundedCreds);
        }
        return builder.build().getService();
    }

    public static Credentials bindDeadlineTransport(Credentials credentials) {
        if (credentials instanceof ComputeEngineCredentials cec) {
            return cec.toBuilder()
                    .setHttpTransportFactory(DeadlineAwareHttpTransport::new)
                    .build();
        }
        if (credentials instanceof ImpersonatedCredentials ic) {
            return ic.toBuilder()
                    .setHttpTransportFactory(DeadlineAwareHttpTransport::new)
                    .build();
        }
        return credentials;
    }

    @Override
    public void deleteFile(String gcsKey) {
        deleteFile(gcsKey, null);
    }

    @Override
    public void deleteFile(String gcsKey, Long generation) {
        if (gcsKey == null || gcsKey.isBlank()) return;

        try {
            Storage client = clientForRemainingBudget();
            if (generation != null) {
                client.delete(
                        BlobId.of(bucketName, gcsKey),
                        Storage.BlobSourceOption.generationMatch(generation));
            } else {
                client.delete(BlobId.of(bucketName, gcsKey));
            }
            log.info("[GCS] 파일 삭제 성공: {}, generation={}", gcsKey, generation);
        } catch (BusinessException e) {
            throw e;
        } catch (StorageException e) {
            if (e.getCode() == 404 || (generation != null && e.getCode() == 412)) {
                log.info("[GCS] 삭제 대상 generation 부재/선행 교체로 건너뜀: {}, generation={}, code={}",
                        gcsKey, generation, e.getCode());
                return;
            }
            log.error("[GCS] 파일 삭제 실패: {}, generation={}, code={}, message={}",
                    gcsKey, generation, e.getCode(), e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    @Override
    public List<ListedBlob> listObjects(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return List.of();
        }
        try {
            Storage client = clientForRemainingBudget();
            List<ListedBlob> result = new ArrayList<>();
            com.google.api.gax.paging.Page<Blob> page = client.list(
                    bucketName,
                    Storage.BlobListOption.prefix(prefix));
            if (page != null) {
                for (Blob blob : page.iterateAll()) {
                    GcsDeadlineContext.requireRemainingBudgetMsOrNull();
                    ListedBlob mapped = toListedBlob(blob);
                    if (mapped != null) {
                        result.add(mapped);
                    }
                }
            }
            return result;
        } catch (BusinessException e) {
            throw e;
        } catch (StorageException e) {
            log.error("[GCS] 객체 목록 조회 실패: prefix={}, message={}", prefix, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    @Override
    public ListedBlobPage listObjectsPage(String prefix, String pageToken, int pageSize) {
        if (prefix == null || prefix.isBlank()) {
            return new ListedBlobPage(List.of(), null);
        }
        int boundedPageSize = Math.max(1, Math.min(pageSize, 1000));
        try {
            Storage client = clientForRemainingBudget();
            List<Storage.BlobListOption> options = new ArrayList<>();
            options.add(Storage.BlobListOption.prefix(prefix));
            options.add(Storage.BlobListOption.pageSize(boundedPageSize));
            if (pageToken != null && !pageToken.isBlank()) {
                options.add(Storage.BlobListOption.pageToken(pageToken));
            }
            com.google.api.gax.paging.Page<Blob> page = client.list(
                    bucketName,
                    options.toArray(Storage.BlobListOption[]::new));
            if (page == null) {
                if (pageToken != null && !pageToken.isBlank()) {
                    log.warn("[GCS] pageToken 요청에 null 페이지 응답 수신 (커서 보존 후 실패 전파) - prefix={}", prefix);
                    throw new BusinessException(ErrorCode.COMMON500);
                }
                return new ListedBlobPage(List.of(), null);
            }
            List<ListedBlob> result = new ArrayList<>();
            for (Blob blob : page.getValues()) {
                GcsDeadlineContext.requireRemainingBudgetMsOrNull();
                ListedBlob mapped = toListedBlob(blob);
                if (mapped != null) {
                    result.add(mapped);
                }
            }
            String nextToken = page.getNextPageToken();
            return new ListedBlobPage(result, (nextToken != null && !nextToken.isBlank()) ? nextToken : null);
        } catch (BusinessException e) {
            throw e;
        } catch (StorageException e) {
            if (pageToken != null && !pageToken.isBlank() && isInvalidPageTokenError(e)) {
                log.warn("[GCS] 무효/만료 pageToken 확정: prefix={}, code={}, reason={}, location={}, message={}",
                        prefix, e.getCode(), e.getReason(), e.getLocation(), e.getMessage());
                throw new GcsService.InvalidPageTokenException(
                        "Invalid/expired GCS pageToken (code=" + e.getCode() + ", reason=" + e.getReason() + ")", e);
            }
            log.error("[GCS] 페이지 객체 목록 조회 실패: prefix={}, code={}, reason={}, message={}",
                    prefix, e.getCode(), e.getReason(), e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    /**
     * HTTP 400 중에서도 오류 location 또는 메시지가 pageToken(page_token/continuation token)을
     * 명시적으로 지목한 경우에만 커서 무효로 판정한다.
     * 버킷/prefix/권한/일반 파라미터 400({@code invalid}/{@code invalidArgument}/{@code invalid value})은
     * 커서를 지우지 않고 일반 실패({@code COMMON500})로 보존한다.
     */
    static boolean isInvalidPageTokenError(StorageException e) {
        if (e == null || e.getCode() != 400) {
            return false;
        }
        String location = e.getLocation() != null ? e.getLocation().toLowerCase(java.util.Locale.ROOT) : "";
        if ("pagetoken".equals(location) || "page_token".equals(location)) {
            return true;
        }
        String msg = e.getMessage() != null ? e.getMessage().toLowerCase(java.util.Locale.ROOT) : "";
        return msg.contains("pagetoken")
                || msg.contains("page_token")
                || msg.contains("page token")
                || msg.contains("continuation token");
    }

    private static ListedBlob toListedBlob(Blob blob) {
        if (blob == null || blob.getName() == null || blob.isDirectory()) {
            return null;
        }
        java.time.Instant updatedAt = blob.getUpdateTimeOffsetDateTime() != null
                ? blob.getUpdateTimeOffsetDateTime().toInstant()
                : (blob.getCreateTimeOffsetDateTime() != null
                        ? blob.getCreateTimeOffsetDateTime().toInstant()
                        : null);
        return new ListedBlob(blob.getName(), blob.getGeneration(), updatedAt);
    }

    @Override
    public void deleteFiles(List<String> gcsKeys) {
        if (gcsKeys == null || gcsKeys.isEmpty()) {
            log.warn("[GCS] 삭제할 파일 목록이 비어있습니다.");
            return;
        }

        List<BlobId> blobIds = gcsKeys.stream()
                .filter(key -> key != null && !key.isBlank())
                .distinct()
                .map(key -> BlobId.of(bucketName, key))
                .collect(Collectors.toList());

        if (blobIds.isEmpty()) {
            log.warn("[GCS] 유효한 삭제 대상 key가 없습니다.");
            return;
        }

        try {
            Storage client = clientForRemainingBudget();
            List<Boolean> results = client.delete(blobIds);
            long missingCount = results.stream().filter(Boolean.FALSE::equals).count();

            if (missingCount > 0) {
                log.warn("[GCS] {} 개 파일은 이미 존재하지 않아 삭제를 건너뛰었습니다.", missingCount);
            }

            log.info("[GCS] 파일 일괄 삭제 성공: {} 개", results.size());
        } catch (BusinessException e) {
            throw e;
        } catch (StorageException e) {
            log.error("[GCS] 파일 일괄 삭제 실패: {}", e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    @Override
    public String uploadFile(String gcsKey, InputStream inputStream, long contentLength, String contentType) {
        if (gcsKey == null || gcsKey.isBlank()) {
            throw new BusinessException(ErrorCode.COMMON400);
        }

        try {
            Storage client = clientForRemainingBudget();
            BlobInfo blobInfo = BlobInfo.newBuilder(bucketName, gcsKey)
                    .setContentType(contentType)
                    .build();

            InputStream effectiveStream = GcsDeadlineContext.remainingBudgetMsOrNull() != null
                    ? new DeadlineAwareHttpTransport.DeadlineEnforcingInputStream(inputStream)
                    : inputStream;
            client.createFrom(blobInfo, effectiveStream);
            log.info("[GCS] 파일 업로드 성공: {}", gcsKey);

            return getFileUrl(gcsKey);
        } catch (BusinessException e) {
            throw e;
        } catch (IOException | StorageException e) {
            log.error("[GCS] 파일 업로드 실패: {}, message={}", gcsKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    @Override
    public String getFileUrl(String gcsKey) {
        if (localSigning.isEnabled()) {
            return localSigning.publicFileUrl(bucketName, gcsKey);
        }
        String encodedKey = URLEncoder.encode(gcsKey, StandardCharsets.UTF_8)
                .replace("+", "%20");
        String baseUrl = (endpoint != null && !endpoint.isBlank())
                ? endpoint
                : "https://storage.googleapis.com";
        return String.format("%s/%s/%s", baseUrl, bucketName, encodedKey);
    }

    @Override
    public String getThumbnailUrl(String thumbnailGcsKey) {
        if (thumbnailGcsKey == null || thumbnailGcsKey.isBlank()) return null;
        return getFileUrl(thumbnailGcsKey);
    }

    @Override
    public boolean doesFileExist(String gcsKey) {
        if (gcsKey == null || gcsKey.isBlank()) return false;

        try {
            Storage client = clientForRemainingBudget();
            Blob blob = client.get(BlobId.of(bucketName, gcsKey));
            return blob != null && blob.exists();
        } catch (BusinessException e) {
            throw e;
        } catch (StorageException e) {
            log.error("[GCS] 파일 존재 확인 실패: {}, message={}", gcsKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    @Override
    public String generatePresignedUploadUrl(String gcsKey, String contentType, int durationMinutes) {
        if (gcsKey == null || gcsKey.isBlank()) {
            throw new BusinessException(ErrorCode.COMMON400);
        }

        try {
            BlobInfo blobInfo = BlobInfo.newBuilder(bucketName, gcsKey)
                    .setContentType(contentType)
                    .build();

            URL signedUrl = signUrl(
                    blobInfo,
                    durationMinutes,
                    List.of(
                            Storage.SignUrlOption.httpMethod(HttpMethod.PUT),
                            Storage.SignUrlOption.withContentType()
                    )
            );

            log.info("[GCS] Upload Signed URL 생성 성공: {}", gcsKey);
            return signedUrl.toString();
        } catch (IllegalStateException | StorageException e) {
            log.error("[GCS] Upload Signed URL 생성 실패: {}, message={}", gcsKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    @Override
    public byte[] readFileBytes(String gcsKey) {
        if (gcsKey == null || gcsKey.isBlank()) {
            throw new BusinessException(ErrorCode.COMMON400);
        }

        try {
            Storage client = clientForRemainingBudget();
            byte[] bytes = client.readAllBytes(bucketName, gcsKey);
            if (bytes == null) {
                throw new BusinessException(ErrorCode.COMMON500);
            }
            GcsDeadlineContext.requireRemainingBudgetMsOrNull();
            return bytes;
        } catch (BusinessException e) {
            throw e;
        } catch (StorageException e) {
            log.error("[GCS] 파일 읽기 실패: {}, message={}", gcsKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    @Override
    public byte[] readFileBytesBounded(String gcsKey, long maxBytes, ErrorCode exceedErrorCode) {
        return readFileBytesBoundedPinned(gcsKey, maxBytes, exceedErrorCode).bytes();
    }

    @Override
    public PinnedBlobBytes readFileBytesBoundedPinned(String gcsKey, long maxBytes, ErrorCode exceedErrorCode) {
        if (gcsKey == null || gcsKey.isBlank() || maxBytes < 0) {
            throw new BusinessException(ErrorCode.COMMON400);
        }

        try {
            Storage metaClient = clientForRemainingBudget();
            Blob blob = metaClient.get(BlobId.of(bucketName, gcsKey));
            GcsDeadlineContext.requireRemainingBudgetMsOrNull();
            if (blob == null || !blob.exists()) {
                throw new BusinessException(ErrorCode.ASSET4007);
            }
            Long declaredSize = blob.getSize();
            if (declaredSize != null && declaredSize > maxBytes) {
                throw new BusinessException(exceedErrorCode);
            }

            int initialCapacity = declaredSize != null && declaredSize > 0
                    ? (int) Math.min(declaredSize, maxBytes)
                    : 4096;
            ByteArrayOutputStream out = new ByteArrayOutputStream(initialCapacity);
            byte[] buffer = new byte[8192];
            ByteBuffer byteBuffer = ByteBuffer.wrap(buffer);
            long total = 0L;
            Storage streamClient = clientForRemainingBudget();
            try (ReadChannel channel = streamClient.reader(blob.getBlobId())) {
                while (true) {
                    GcsDeadlineContext.requireRemainingBudgetMsOrNull();
                    byteBuffer.clear();
                    int read = channel.read(byteBuffer);
                    GcsDeadlineContext.requireRemainingBudgetMsOrNull();
                    if (read == -1) {
                        break;
                    }
                    total += read;
                    if (total > maxBytes) {
                        throw new BusinessException(exceedErrorCode);
                    }
                    out.write(buffer, 0, read);
                }
            }
            return new PinnedBlobBytes(out.toByteArray(), blob.getGeneration());
        } catch (BusinessException e) {
            throw e;
        } catch (StorageException | IOException e) {
            log.error("[GCS] 제한 바이트 파일 읽기 실패: {}, message={}", gcsKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    @Override
    public String generatePresignedDownloadUrl(String gcsKey, String fileName, int durationMinutes) {
        if (gcsKey == null || gcsKey.isBlank()) {
            throw new BusinessException(ErrorCode.COMMON400);
        }
        if (fileName == null || fileName.isBlank()) {
            throw new BusinessException(ErrorCode.COMMON400);
        }

        try {
            String encodedFileName = URLEncoder.encode(fileName, StandardCharsets.UTF_8)
                    .replace("+", "%20");
            String contentDisposition = "attachment; filename=\"" + encodedFileName + "\"";

            BlobInfo blobInfo = BlobInfo.newBuilder(bucketName, gcsKey)
                    .setContentDisposition(contentDisposition)
                    .build();

            URL signedUrl = signUrl(blobInfo, durationMinutes, List.of());

            log.debug("[GCS] Download Signed URL 생성 성공: {}", gcsKey);
            return signedUrl.toString();
        } catch (IllegalStateException | StorageException e) {
            log.error("[GCS] Download Signed URL 생성 실패: {}, message={}", gcsKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    @Override
    public String generatePresignedReadUrl(String gcsKey, int durationMinutes) {
        if (gcsKey == null || gcsKey.isBlank() || durationMinutes <= 0) {
            throw new BusinessException(ErrorCode.COMMON400);
        }

        try {
            BlobInfo blobInfo = BlobInfo.newBuilder(bucketName, gcsKey).build();
            URL signedUrl = signUrlBounded(
                    blobInfo,
                    durationMinutes,
                    List.of(Storage.SignUrlOption.httpMethod(HttpMethod.GET))
            );
            log.debug("[GCS] Read Signed URL 생성 성공: {}", gcsKey);
            return signedUrl.toString();
        } catch (BusinessException e) {
            throw e;
        } catch (IllegalStateException | StorageException e) {
            if (GcsDeadlineContext.isExpired()) {
                throw DbDeadlineSupport.deadlineExceeded();
            }
            log.error("[GCS] Read Signed URL 생성 실패: {}, message={}", gcsKey, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    private URL signUrlBounded(BlobInfo blobInfo, int durationMinutes, List<Storage.SignUrlOption> extraOptions) {
        Long initialRemainingNanos = GcsDeadlineContext.remainingNanosOrNull();
        if (initialRemainingNanos == null) {
            return signUrl(storage, blobInfo, durationMinutes, extraOptions);
        }
        if (initialRemainingNanos <= 0L) {
            throw DbDeadlineSupport.deadlineExceeded();
        }
        long deadlineNanos = System.nanoTime() + initialRemainingNanos;
        Storage scopedClient;
        try {
            scopedClient = clientForRemainingBudget();
        } catch (BusinessException e) {
            if (deadlineNanos - System.nanoTime() <= 0L || GcsDeadlineContext.isExpired()) {
                throw DbDeadlineSupport.deadlineExceeded();
            }
            throw e;
        }

        long acquireWaitNanos = deadlineNanos - System.nanoTime();
        if (acquireWaitNanos <= 0L || GcsDeadlineContext.isExpired()) {
            throw DbDeadlineSupport.deadlineExceeded();
        }
        boolean acquired;
        try {
            acquired = BOUNDED_SIGN_PERMITS.tryAcquire(acquireWaitNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw DbDeadlineSupport.deadlineExceeded();
        }
        if (!acquired) {
            throw DbDeadlineSupport.deadlineExceeded();
        }

        long preSubmitRemainingNanos = deadlineNanos - System.nanoTime();
        if (preSubmitRemainingNanos <= 0L || GcsDeadlineContext.isExpired()) {
            BOUNDED_SIGN_PERMITS.release();
            throw DbDeadlineSupport.deadlineExceeded();
        }

        // Do not call future.cancel(true): cancelling an unstarted FutureTask prevents its finally block
        // from releasing BOUNDED_SIGN_PERMITS. Instead leave the task scheduled with callerAborted so it
        // skips signing if aborted/expired before start and always releases the permit on actual exit,
        // while interrupting only an actively executing worker thread.
        AtomicBoolean callerAborted = new AtomicBoolean(false);
        AtomicReference<Thread> runningWorker = new AtomicReference<>();
        Future<URL> future;
        try {
            future = BOUNDED_SIGN_EXECUTOR.submit(() -> {
                runningWorker.set(Thread.currentThread());
                try {
                    if (callerAborted.get() || deadlineNanos - System.nanoTime() <= 0L) {
                        throw DbDeadlineSupport.deadlineExceeded();
                    }
                    try (GcsDeadlineContext.Scope ignored = GcsDeadlineContext.scope(deadlineNanos, System::nanoTime)) {
                        return signUrl(scopedClient, blobInfo, durationMinutes, extraOptions);
                    }
                } finally {
                    runningWorker.set(null);
                    Thread.interrupted();
                    BOUNDED_SIGN_PERMITS.release();
                }
            });
        } catch (RuntimeException submitFailure) {
            BOUNDED_SIGN_PERMITS.release();
            throw submitFailure;
        }

        long waitNanos = deadlineNanos - System.nanoTime();
        if (waitNanos <= 0L || GcsDeadlineContext.isExpired()) {
            callerAborted.set(true);
            Thread active = runningWorker.get();
            if (active != null) {
                active.interrupt();
            }
            throw DbDeadlineSupport.deadlineExceeded();
        }
        try {
            URL signedUrl = future.get(waitNanos, TimeUnit.NANOSECONDS);
            if (deadlineNanos - System.nanoTime() <= 0L || GcsDeadlineContext.isExpired()) {
                throw DbDeadlineSupport.deadlineExceeded();
            }
            return signedUrl;
        } catch (TimeoutException e) {
            callerAborted.set(true);
            Thread active = runningWorker.get();
            if (active != null) {
                active.interrupt();
            }
            throw DbDeadlineSupport.deadlineExceeded();
        } catch (InterruptedException e) {
            callerAborted.set(true);
            Thread active = runningWorker.get();
            if (active != null) {
                active.interrupt();
            }
            Thread.currentThread().interrupt();
            throw DbDeadlineSupport.deadlineExceeded();
        } catch (ExecutionException e) {
            if (deadlineNanos - System.nanoTime() <= 0L || GcsDeadlineContext.isExpired()) {
                throw DbDeadlineSupport.deadlineExceeded();
            }
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    static int availableBoundedSignPermitsForTest() {
        return BOUNDED_SIGN_PERMITS.availablePermits();
    }

    private URL signUrl(BlobInfo blobInfo, int durationMinutes, List<Storage.SignUrlOption> extraOptions) {
        return signUrl(storage, blobInfo, durationMinutes, extraOptions);
    }

    private URL signUrl(Storage client, BlobInfo blobInfo, int durationMinutes, List<Storage.SignUrlOption> extraOptions) {
        List<Storage.SignUrlOption> options = new ArrayList<>(extraOptions);
        options.add(Storage.SignUrlOption.withV4Signature());
        if (localSigning.isEnabled()) {
            options.add(Storage.SignUrlOption.signWith(localSigning.signer()));
            options.add(Storage.SignUrlOption.withHostName(localSigning.publicBaseUrl()));
            options.add(Storage.SignUrlOption.withPathStyle());
        }
        return client.signUrl(
                blobInfo,
                durationMinutes,
                TimeUnit.MINUTES,
                options.toArray(Storage.SignUrlOption[]::new)
        );
    }
}
