package com.proovy.domain.run.dispatch;

import java.time.Duration;

/**
 * 사전 커밋 지연 wake 큐 경계(Cloud Tasks REST API v2 또는 테스트용 스텁).
 * 태스크 생성은 양의 생존 증거(CREATED 또는 getTask LIVE) 없이는 커밋을 허용하지 않는다.
 */
public interface RunWakeQueue {

    enum CreateOutcome {
        /** 새 태스크가 생성되어 생존이 확정됐다. */
        CREATED,
        /** 동일 이름의 태스크가 이미 존재하거나 삭제 tombstone 상태다 — 반드시 getTask로 생존을 확인해야 한다. */
        ALREADY_EXISTS,
        /** 네트워크 단절·타임아웃·5xx로 생성 여부를 알 수 없다 — getTask 또는 새 세대로 해소해야 한다. */
        AMBIGUOUS,
        /** 큐·인증 장애로 생성이 명확히 실패했다 — 커밋·차감 없이 503으로 반환한다. */
        UNAVAILABLE
    }

    enum GetOutcome {
        /** 정확히 그 이름의 태스크가 현재 큐에 살아 있다(tombstone 아님). */
        LIVE,
        /** 404 NOT_FOUND: 태스크가 없거나 삭제된 tombstone이다 — 절대 재사용하지 않고 새 세대를 발급해야 한다. */
        NOT_FOUND,
        /** 조회 자체가 실패해 생존 여부를 확정할 수 없다. */
        UNRESOLVED
    }

    CreateOutcome createDelayedTask(String taskName, RunWakePayload payload, Duration delay);

    GetOutcome getTask(String taskName);
}
