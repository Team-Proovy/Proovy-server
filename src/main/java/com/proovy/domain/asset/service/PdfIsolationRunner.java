package com.proovy.domain.asset.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.response.ErrorCode;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

/**
 * PDF 파싱/렌더링을 제한된 동시성·힙(-Xmx)·단일 deadline을 가진 별도 JVM 프로세스로 격리 실행한다.
 */
@Slf4j
public final class PdfIsolationRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String WORKER_MAX_HEAP = "-Xmx128m";
    private static final long VALIDATE_TIMEOUT_SECONDS = 15L;
    private static final long RENDER_TIMEOUT_SECONDS = 20L;
    private static final int MAX_CONCURRENT_WORKERS = 4;
    private static final long PERMIT_ACQUIRE_TIMEOUT_SECONDS = 10L;
    private static final Semaphore WORKER_PERMITS = new Semaphore(MAX_CONCURRENT_WORKERS);
    private static final String SPRING_BOOT_PROPERTIES_LAUNCHER =
            "org.springframework.boot.loader.launch.PropertiesLauncher";

    private PdfIsolationRunner() {
    }

    public static AssetContentValidator.ValidatedAssetMetadata validatePdf(byte[] pdfBytes) {
        if (pdfBytes == null || pdfBytes.length == 0) {
            throw new BusinessException(ErrorCode.ASSET4001);
        }
        if (pdfBytes.length > AssetContentValidator.PDF_MAX_BYTES) {
            throw new BusinessException(ErrorCode.ASSET4002);
        }
        byte[] result = runWorker("VALIDATE", pdfBytes, TimeUnit.SECONDS.toMillis(VALIDATE_TIMEOUT_SECONDS));
        try {
            return MAPPER.readValue(result, AssetContentValidator.ValidatedAssetMetadata.class);
        } catch (Exception e) {
            log.warn("[PdfIsolation] 워커 메타데이터 역직렬화 실패 (인프라/프로토콜 오류): {}", e.getMessage());
            throw new BusinessException(ErrorCode.COMMON500);
        }
    }

    public static byte[] renderPdfThumbnail(byte[] pdfBytes) {
        return renderPdfThumbnail(pdfBytes, TimeUnit.SECONDS.toMillis(RENDER_TIMEOUT_SECONDS));
    }

    /**
     * 호출자의 남은 시간 예산({@code maxBudgetMs})과 기본 상한(20초) 중 작은 값으로
     * 워커 permit 대기 및 프로세스 실행 전체를 단일 deadline으로 제한한다.
     */
    public static byte[] renderPdfThumbnail(byte[] pdfBytes, long maxBudgetMs) {
        if (pdfBytes == null || pdfBytes.length == 0) {
            throw new BusinessException(ErrorCode.ASSET4001);
        }
        if (pdfBytes.length > AssetContentValidator.PDF_MAX_BYTES) {
            throw new BusinessException(ErrorCode.ASSET4002);
        }
        long defaultMs = TimeUnit.SECONDS.toMillis(RENDER_TIMEOUT_SECONDS);
        long effectiveMs = maxBudgetMs > 0L ? Math.min(defaultMs, maxBudgetMs) : defaultMs;
        return runWorker("RENDER_THUMBNAIL", pdfBytes, Math.max(1L, effectiveMs));
    }

    private static String resolveWorkerClasspath() {
        Set<String> entries = new LinkedHashSet<>();
        for (ClassLoader cl = PdfIsolationRunner.class.getClassLoader(); cl != null; cl = cl.getParent()) {
            if (cl instanceof URLClassLoader urlCl) {
                for (URL url : urlCl.getURLs()) {
                    if ("file".equalsIgnoreCase(url.getProtocol())) {
                        try {
                            entries.add(Path.of(url.toURI()).toString());
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
        if (!entries.isEmpty()) {
            return String.join(File.pathSeparator, entries);
        }
        return System.getProperty("java.class.path", "");
    }

    private static boolean isSpringBootFatJar(String classpath) {
        if (classpath == null || classpath.contains(File.pathSeparator) || !classpath.endsWith(".jar")) {
            return false;
        }
        try (JarFile jar = new JarFile(classpath)) {
            return jar.getEntry("BOOT-INF/classes/") != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] runWorker(String mode, byte[] input, long timeoutMs) {
        long boundedTimeoutMs = Math.max(1L, timeoutMs);
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundedTimeoutMs);
        long permitWaitMs = Math.min(TimeUnit.SECONDS.toMillis(PERMIT_ACQUIRE_TIMEOUT_SECONDS), boundedTimeoutMs);

        boolean acquired = false;
        try {
            acquired = WORKER_PERMITS.tryAcquire(Math.max(1L, permitWaitMs), TimeUnit.MILLISECONDS);
            if (!acquired) {
                log.warn("[PdfIsolation] 워커 동시 실행 슬롯 대기 초과 ({}ms) - mode: {}", permitWaitMs, mode);
                throw new BusinessException(ErrorCode.COMMON500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.COMMON500);
        }

        if (remainingDeadlineMs(deadlineNanos) <= 0L) {
            WORKER_PERMITS.release();
            log.warn("[PdfIsolation] permit 획득 직후 남은 시간 예산 소진 ({}ms) - mode: {}", boundedTimeoutMs, mode);
            throw new BusinessException(ErrorCode.COMMON500);
        }

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = resolveWorkerClasspath();
        boolean fatJar = isSpringBootFatJar(classpath);

        Path outputFile = null;
        Process process = null;

        try {
            outputFile = Files.createTempFile("proovy-pdf-out-", ".bin");

            List<String> cmd = new ArrayList<>();
            cmd.add(javaBin);
            cmd.add("-Xms16m");
            cmd.add(WORKER_MAX_HEAP);
            cmd.add("-XX:+UseSerialGC");
            cmd.add("-XX:TieredStopAtLevel=1");
            cmd.add("-XX:+ExitOnOutOfMemoryError");
            cmd.add("-Djava.awt.headless=true");
            cmd.add("-Djava.security.egd=file:/dev/./urandom");
            if (fatJar) {
                cmd.add("-Dloader.main=" + PdfWorkerMain.class.getName());
                cmd.add("-cp");
                cmd.add(classpath);
                cmd.add(SPRING_BOOT_PROPERTIES_LAUNCHER);
            } else {
                cmd.add(PdfWorkerMain.class.getName());
            }
            cmd.add(mode);
            cmd.add(outputFile.toAbsolutePath().toString());

            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (!fatJar && classpath != null && !classpath.isBlank()) {
                pb.environment().put("CLASSPATH", classpath);
            }
            process = pb.start();

            final Process p = process;
            final ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
            final ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
            Thread stdoutReader = new Thread(() -> drainBounded(p.getInputStream(), stdoutBuf, 16_384),
                    "pdf-worker-stdout");
            Thread stderrReader = new Thread(() -> drainBounded(p.getErrorStream(), stderrBuf, 16_384),
                    "pdf-worker-stderr");
            stdoutReader.start();
            stderrReader.start();

            // stdin 쓰기까지 동일 deadline 내에서 비동기/타임아웃 제어
            Thread stdinWriter = new Thread(() -> {
                try (OutputStream stdin = p.getOutputStream()) {
                    stdin.write(input);
                    stdin.flush();
                } catch (Exception ignored) {
                }
            }, "pdf-worker-stdin");
            stdinWriter.start();

            long remainingMs = remainingDeadlineMs(deadlineNanos);
            boolean finished = remainingMs > 0 && process.waitFor(remainingMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                stdinWriter.interrupt();
                log.warn("[PdfIsolation] 워커 실행/전송 deadline 초과 ({}ms, 재시도 가능 오류로 보존) - mode: {}, stderr: {}",
                        boundedTimeoutMs, mode, stderrBuf);
                // 시작/전송 지연 타임아웃은 파일 검증 거부가 아니므로 PENDING 보존을 위해 COMMON500 반환
                throw new BusinessException(ErrorCode.COMMON500);
            }

            joinBounded(stdinWriter, deadlineNanos);
            joinBounded(stdoutReader, deadlineNanos);
            joinBounded(stderrReader, deadlineNanos);

            int exitCode = process.exitValue();
            if (exitCode == 0) {
                return Files.readAllBytes(outputFile);
            }
            if (exitCode == PdfWorkerMain.EXIT_LIMIT_EXCEEDED) {
                throw new BusinessException(ErrorCode.ASSET4002);
            }
            if (exitCode == PdfWorkerMain.EXIT_INVALID_PDF) {
                throw new BusinessException(ErrorCode.ASSET4001);
            }
            String errText = stderrBuf.toString();
            log.warn("[PdfIsolation] 워커 인프라/실행 장애 - mode: {}, exitCode: {}, stderr: {}",
                    mode, exitCode, errText);
            if (errText.contains("OutOfMemoryError")) {
                throw new BusinessException(ErrorCode.ASSET4002);
            }
            // 미정의 exitCode 및 EXIT_INFRA_ERROR는 파일 검증 거부가 아닌 재시도 가능 내부 오류(COMMON500)로 처리
            throw new BusinessException(ErrorCode.COMMON500);
        } catch (BusinessException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            throw new BusinessException(ErrorCode.COMMON500);
        } catch (Exception e) {
            log.error("[PdfIsolation] 워커 실행 실패 - mode: {}, error: {}", mode, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        } finally {
            boolean deferredPermitRelease = false;
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                if (!awaitProcessExit(process, 5_000L)) {
                    // 자식이 아직 살아 있으면 OS 종료가 확인되는 시점까지 permit을 유지한다.
                    deferredPermitRelease = true;
                    final boolean hadPermit = acquired;
                    process.onExit().whenComplete((p, ex) -> {
                        if (hadPermit) {
                            WORKER_PERMITS.release();
                        }
                    });
                }
            }
            if (outputFile != null) {
                try {
                    Files.deleteIfExists(outputFile);
                } catch (Exception ignored) {
                }
            }
            if (acquired && !deferredPermitRelease) {
                WORKER_PERMITS.release();
            }
        }
    }

    private static long remainingDeadlineMs(long deadlineNanos) {
        return TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
    }

    private static void joinBounded(Thread thread, long deadlineNanos) throws InterruptedException {
        long rem = remainingDeadlineMs(deadlineNanos);
        if (rem > 0) {
            thread.join(Math.min(1_000L, rem));
        }
    }

    private static boolean awaitProcessExit(Process process, long maxWaitMs) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
        boolean interrupted = false;
        try {
            while (process.isAlive()) {
                long rem = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
                if (rem <= 0) {
                    return !process.isAlive();
                }
                try {
                    if (process.waitFor(rem, TimeUnit.MILLISECONDS)) {
                        return true;
                    }
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void drainBounded(InputStream in, ByteArrayOutputStream out, int maxBytes) {
        try {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                if (total < maxBytes) {
                    int toWrite = Math.min(read, maxBytes - total);
                    out.write(buf, 0, toWrite);
                    total += toWrite;
                }
            }
        } catch (Exception ignored) {
        }
    }
}
