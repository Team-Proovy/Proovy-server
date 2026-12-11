package com.proovy.domain.run.brain;

import static com.proovy.domain.run.brain.InternalRunContract.MAX_ASSET_PAGES;
import static com.proovy.domain.run.brain.InternalRunContract.MAX_FILE_NAME_CHARS;
import static com.proovy.domain.run.brain.InternalRunContract.MAX_READ_URL_CHARS;
import static com.proovy.domain.run.brain.InternalRunContract.opaqueId;
import static com.proovy.domain.run.brain.InternalRunContract.optionalRange;
import static com.proovy.domain.run.brain.InternalRunContract.optionalText;
import static com.proovy.domain.run.brain.InternalRunContract.require;
import static com.proovy.domain.run.brain.InternalRunContract.text;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * run 시작 시 전달하는 Note의 활성 {@code NOTE_ASSET} PDF 항목.
 * {@code indexJobId}는 Server가 채택한 권위 있는 {@code asset_index_jobs.job_id}이며(미색인이면 생략),
 * 공개 DTO·브라우저 SSE에는 노출하지 않는다.
 * {@code readUrl}은 전달마다 새로 발급하며 fingerprint·로그·{@link #toString()}에서 제외한다.
 */
public record ActiveNotePdf(
        String assetId,
        String fileName,
        String sha256,
        Integer pageCount,
        NoteAssetIndexStatus indexStatus,
        @JsonInclude(JsonInclude.Include.NON_NULL) String indexJobId,
        String readUrl) {

    public ActiveNotePdf(
            String assetId,
            String fileName,
            String sha256,
            Integer pageCount,
            NoteAssetIndexStatus indexStatus,
            String readUrl) {
        this(assetId, fileName, sha256, pageCount, indexStatus, null, readUrl);
    }

    public ActiveNotePdf {
        assetId = opaqueId(assetId, "active_note_pdfs.asset_id");
        fileName = text(fileName, "active_note_pdfs.file_name", 1, MAX_FILE_NAME_CHARS);
        sha256 = InternalRunContract.sha256(sha256, "active_note_pdfs.sha256");
        pageCount = optionalRange(require(pageCount, "active_note_pdfs.page_count"), 1, MAX_ASSET_PAGES,
                "active_note_pdfs.page_count");
        indexStatus = require(indexStatus, "active_note_pdfs.index_status");
        indexJobId = indexJobId == null ? null : opaqueId(indexJobId, "active_note_pdfs.index_job_id");
        readUrl = optionalText(readUrl, "active_note_pdfs.read_url", 1, MAX_READ_URL_CHARS);
    }

    /** URL을 바꾼 사본(재전달 시 짧은 read URL 재발급). 의미 필드는 그대로다. */
    public ActiveNotePdf withReadUrl(String newReadUrl) {
        return new ActiveNotePdf(assetId, fileName, sha256, pageCount, indexStatus, indexJobId, newReadUrl);
    }

    @Override
    public String toString() {
        return "ActiveNotePdf[assetId=" + assetId + ", pageCount=" + pageCount + ", indexStatus=" + indexStatus
                + ", indexJobId=" + (indexJobId == null ? "absent" : indexJobId)
                + ", readUrl=" + (readUrl == null ? "absent" : "<redacted>") + "]";
    }
}
