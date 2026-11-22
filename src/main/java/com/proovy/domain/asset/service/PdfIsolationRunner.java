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
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

/**
 * PDF 파싱/렌더링을 제한된 힙(-Xmx)과 타임아웃을 가진 별도 JVM 프로세스로 격리 실행한다.
 */
@Slf4j
public final class PdfIsolationRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String WORKER_MAX_HEAP = "-Xmx128m";
    private static final long VALIDATE_TIMEOUT_SECONDS = 15L;
    private static final long RENDER_TIMEOUT_SECONDS = 20L;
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
        byte[] result = runWorker("VALIDATE", pdfBytes, VALIDATE_TIMEOUT_SECONDS);
        try {
            return MAPPER.readValue(result, AssetContentValidator.ValidatedAssetMetadata.class);
        } catch (Exception e) {
            log.warn("[PdfIsolation] 워커 메타데이터 역직렬화 실패: {}", e.getMessage());
            throw new BusinessException(ErrorCode.ASSET4001);
        }
    }

    public static byte[] renderPdfThumbnail(byte[] pdfBytes) {
        if (pdfBytes == null || pdfBytes.length == 0) {
            throw new BusinessException(ErrorCode.ASSET4001);
        }
        if (pdfBytes.length > AssetContentValidator.PDF_MAX_BYTES) {
            throw new BusinessException(ErrorCode.ASSET4002);
        }
        return runWorker("RENDER_THUMBNAIL", pdfBytes, RENDER_TIMEOUT_SECONDS);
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

    private static byte[] runWorker(String mode, byte[] input, long timeoutSeconds) {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = resolveWorkerClasspath();
        boolean fatJar = isSpringBootFatJar(classpath);

        Path outputFile = null;
        Process process = null;
        try {
            outputFile = Files.createTempFile("proovy-pdf-out-", ".bin");

            List<String> cmd = new ArrayList<>();
            cmd.add(javaBin);
            cmd.add(WORKER_MAX_HEAP);
            cmd.add("-XX:+ExitOnOutOfMemoryError");
            cmd.add("-Djava.awt.headless=true");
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

            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(input);
                stdin.flush();
            } catch (Exception ignored) {
                // 워커가 조기 종료한 경우 broken pipe 가능 — exit code로 판별
            }

            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                log.warn("[PdfIsolation] 워커 타임아웃 ({}s) - mode: {}", timeoutSeconds, mode);
                throw new BusinessException(ErrorCode.ASSET4002);
            }

            stdoutReader.join(2_000);
            stderrReader.join(2_000);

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
            log.warn("[PdfIsolation] 워커 비정상 종료 - mode: {}, exitCode: {}, stderr: {}",
                    mode, exitCode, errText);
            if (errText.contains("OutOfMemoryError")) {
                throw new BusinessException(ErrorCode.ASSET4002);
            }
            throw new BusinessException(ErrorCode.ASSET4001);
        } catch (BusinessException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            throw new BusinessException(ErrorCode.ASSET4002);
        } catch (Exception e) {
            log.error("[PdfIsolation] 워커 실행 실패 - mode: {}, error: {}", mode, e.getMessage(), e);
            throw new BusinessException(ErrorCode.COMMON500);
        } finally {
            if (outputFile != null) {
                try {
                    Files.deleteIfExists(outputFile);
                } catch (Exception ignored) {
                }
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
