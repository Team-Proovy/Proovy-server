package com.proovy.domain.asset.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.thumbnail.ThumbnailService;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Server 힙과 격리된 메모리(-Xmx)·시간 제한 서브프로세스에서 PDF 파싱 검증 및 첫 페이지 썸네일 렌더링을 수행한다.
 * <p>
 * 프로토콜:
 * - args[0]: "VALIDATE" | "RENDER_THUMBNAIL"
 * - args[1]: 결과 바이트를 기록할 출력 파일 경로 (Logback 등 stdout 오염 방지)
 * - stdin: 원본 PDF 바이트
 * - exit 0: 출력 파일에 결과 기록 완료
 * - exit 11: ASSET4001 (손상·암호화·비정상 PDF)
 * - exit 12: ASSET4002 (용량·쪽수·스트림·메모리·렌더 한도 초과)
 * - exit 13 / 기타 non-zero: 워커 인프라/I/O 장애 (재시도 가능 COMMON500으로 처리)
 */
public final class PdfWorkerMain {

    public static final int EXIT_INVALID_PDF = 11;
    public static final int EXIT_LIMIT_EXCEEDED = 12;
    public static final int EXIT_INFRA_ERROR = 13;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PdfWorkerMain() {
    }

    public static void main(String[] args) {
        if (args.length < 2) {
            System.exit(EXIT_INFRA_ERROR);
            return;
        }
        String mode = args[0];
        Path outputPath = Path.of(args[1]);
        try {
            byte[] input = readAllBounded(System.in, AssetContentValidator.PDF_MAX_BYTES + 1L);
            byte[] outputBytes;
            if ("VALIDATE".equals(mode)) {
                AssetContentValidator.ValidatedAssetMetadata meta =
                        AssetContentValidator.validatePdfDirect(input);
                outputBytes = MAPPER.writeValueAsBytes(meta);
            } else if ("RENDER_THUMBNAIL".equals(mode)) {
                outputBytes = ThumbnailService.createPdfThumbnailDirect(input);
            } else {
                System.exit(EXIT_INFRA_ERROR);
                return;
            }
            try {
                Files.write(outputPath, outputBytes);
            } catch (IOException ioe) {
                System.err.println("OUTPUT_WRITE_ERROR: " + ioe.getMessage());
                System.exit(EXIT_INFRA_ERROR);
            }
        } catch (BusinessException e) {
            String code = e.getErrorCode().name();
            System.err.println(code);
            if ("ASSET4002".equals(code)) {
                System.exit(EXIT_LIMIT_EXCEEDED);
            } else if ("ASSET4001".equals(code)) {
                System.exit(EXIT_INVALID_PDF);
            } else {
                System.exit(EXIT_INFRA_ERROR);
            }
        } catch (OutOfMemoryError oom) {
            System.err.println("OOM");
            System.exit(EXIT_LIMIT_EXCEEDED);
        } catch (Throwable t) {
            System.err.println(t.getClass().getSimpleName() + ": " + t.getMessage());
            System.exit(EXIT_INFRA_ERROR);
        }
    }

    private static byte[] readAllBounded(InputStream in, long maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0L;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new BusinessException(com.proovy.global.response.ErrorCode.ASSET4002);
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }
}
