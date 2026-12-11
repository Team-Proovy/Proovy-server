package com.proovy.domain.asset.index;

import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * 색인 job 전용 단기 서명 URL 발급 경계.
 * 사용자 run grant({@code RunAssetAccessProvider})와 완전히 분리되며,
 * lease 만료·펜스 상실({@link GrantOutcome.LeaseLost})과 자산/노트 삭제·비활성({@link GrantOutcome.AssetUnavailable})을
 * 명확히 구별한다.
 */
public interface AssetIndexGrantProvider {

    record JobAssetGrant(String readUrl, Long byteSize) {
        @Override
        public String toString() {
            return "JobAssetGrant[byteSize=" + byteSize
                    + ", readUrl=" + (readUrl == null ? "absent" : "<redacted>") + "]";
        }
    }

    sealed interface GrantOutcome permits GrantOutcome.Issued, GrantOutcome.LeaseLost, GrantOutcome.AssetUnavailable {
        record Issued(JobAssetGrant grant) implements GrantOutcome {
        }

        record LeaseLost() implements GrantOutcome {
        }

        record AssetUnavailable() implements GrantOutcome {
        }
    }

    /**
     * 현재 펜싱된 실행 중 job의 lease 유효성과 대상 Note Asset PDF의 ACTIVE·무결성 상태를 판별해
     * {@link GrantOutcome}을 반환한다.
     */
    GrantOutcome resolveGrantFor(AssetIndexJob job);

    /**
     * 절대 {@code deadlineNanos}({@code Long.MAX_VALUE}이면 무제한) 내에서 DB 검증과 GCS 서명 URL 발급을 수행한다.
     */
    default GrantOutcome resolveGrantFor(AssetIndexJob job, long deadlineNanos, LongSupplier nanoTimeSupplier) {
        return resolveGrantFor(job);
    }

    /** 편의 메서드: 발급 성공 시에만 {@link JobAssetGrant}를 반환한다. */
    default Optional<JobAssetGrant> issueGrantFor(AssetIndexJob job) {
        return resolveGrantFor(job) instanceof GrantOutcome.Issued issued
                ? Optional.of(issued.grant())
                : Optional.empty();
    }
}
