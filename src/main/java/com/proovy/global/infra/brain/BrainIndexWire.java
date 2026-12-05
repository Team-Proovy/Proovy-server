package com.proovy.global.infra.brain;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Brain {@code internal-index-v1} wire DTO 모음 ({@code contract-24.md}).
 * <p>
 * {@code readUrl}은 {@link BatchRequest#toString()}과 로그·DB에 절대 남기지 않는다.
 */
public final class BrainIndexWire {

    public static final String CONTRACT_VERSION = "internal-index-v1";
    public static final String ASSET_KIND_NOTE_ASSET = "note_asset";
    public static final String MIME_PDF = "application/pdf";
    public static final int MAX_BATCH_PAGES = 25;

    private BrainIndexWire() {
    }

    public record BatchRequest(
            @JsonProperty("contract_version") String contractVersion,
            @JsonProperty("job_id") String jobId,
            @JsonProperty("note_id") String noteId,
            @JsonProperty("asset_id") String assetId,
            @JsonProperty("asset_kind") String assetKind,
            @JsonProperty("mime") String mime,
            @JsonProperty("sha256") String sha256,
            @JsonProperty("byte_size") Long byteSize,
            @JsonProperty("total_pages") int totalPages,
            @JsonProperty("start_page") int startPage,
            @JsonProperty("end_page") int endPage,
            @JsonProperty("extraction_version") String extractionVersion,
            @JsonProperty("read_url") String readUrl) {

        @Override
        public String toString() {
            return "BatchRequest[jobId=" + jobId
                    + ", noteId=" + noteId
                    + ", assetId=" + assetId
                    + ", pages=" + startPage + ".." + endPage + "/" + totalPages
                    + ", extractionVersion=" + extractionVersion
                    + ", readUrl=" + (readUrl == null ? "absent" : "<redacted>") + "]";
        }
    }

    public record BatchResponse(
            @JsonProperty("contract_version") String contractVersion,
            @JsonProperty("job_id") String jobId,
            @JsonProperty("note_id") String noteId,
            @JsonProperty("asset_id") String assetId,
            @JsonProperty("sha256") String sha256,
            @JsonProperty("extraction_version") String extractionVersion,
            @JsonProperty("start_page") int startPage,
            @JsonProperty("end_page") int endPage,
            @JsonProperty("total_pages") int totalPages,
            @JsonProperty("batch_status") String batchStatus,
            @JsonProperty("index_status") String indexStatus,
            @JsonProperty("processed_pages") int processedPages,
            @JsonProperty("indexed_pages") int indexedPages,
            @JsonProperty("succeeded_pages") int succeededPages,
            @JsonProperty("limited_pages") int limitedPages,
            @JsonProperty("failed_pages") int failedPages,
            @JsonProperty("vlm_calls") int vlmCalls,
            @JsonProperty("pages") List<PageResult> pages) {
    }

    public record PageResult(
            @JsonProperty("page_number") int pageNumber,
            @JsonProperty("status") String status,
            @JsonProperty("extraction_method") String extractionMethod,
            @JsonProperty("page_role") String pageRole,
            @JsonProperty("is_answer_key") boolean answerKey,
            @JsonProperty("is_solution") boolean solution,
            @JsonProperty("unit_title") String unitTitle,
            @JsonProperty("problem_numbers") List<Integer> problemNumbers,
            @JsonProperty("failure_code") String failureCode) {
    }

    public record RevokeRequest(
            @JsonProperty("contract_version") String contractVersion,
            @JsonProperty("note_id") String noteId,
            @JsonProperty("asset_id") String assetId,
            @JsonProperty("job_id") String jobId,
            @JsonProperty("reason") String reason) {
    }

    public record RevokeResponse(
            @JsonProperty("contract_version") String contractVersion,
            @JsonProperty("note_id") String noteId,
            @JsonProperty("asset_id") String assetId,
            @JsonProperty("job_id") String jobId,
            @JsonProperty("scope") String scope,
            @JsonProperty("status") String status,
            @JsonProperty("already_revoked") boolean alreadyRevoked,
            @JsonProperty("purged_pages") int purgedPages) {
    }
}
