package com.proovy.domain.asset.index;

import java.util.Optional;

/**
 * 색인 job 전용 단기 서명 URL 발급 경계.
 * 사용자 run grant({@code RunAssetAccessProvider})와 완전히 분리된다.
 */
public interface AssetIndexGrantProvider {

    record JobAssetGrant(String readUrl, Long byteSize) {
        @Override
        public String toString() {
            return "JobAssetGrant[byteSize=" + byteSize
                    + ", readUrl=" + (readUrl == null ? "absent" : "<redacted>") + "]";
        }
    }

    /**
     * 현재 펜싱된 실행 중 job과 대상 Note Asset PDF가 모두 ACTIVE이고 무결성(sha256·pageCount)이 일치할 때만
     * job 전용 단기 GET 서명 URL을 발급한다. 삭제·취소·lease 만료 시 {@link Optional#empty()}.
     */
    Optional<JobAssetGrant> issueGrantFor(AssetIndexJob job);
}
