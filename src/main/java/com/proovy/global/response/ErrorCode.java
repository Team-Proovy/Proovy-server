package com.proovy.global.response;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    // Common
    COMMON200("COMMON200", "요청에 성공했습니다.", HttpStatus.OK),
    COMMON201("COMMON201", "생성되었습니다.", HttpStatus.CREATED),
    COMMON400("COMMON400", "잘못된 요청입니다.", HttpStatus.BAD_REQUEST),
    COMMON500("COMMON500", "서버 내부 오류가 발생했습니다.", HttpStatus.INTERNAL_SERVER_ERROR),
    COMMON503("COMMON503", "일시적으로 요청을 처리할 수 없습니다. 잠시 후 다시 시도해 주세요.", HttpStatus.SERVICE_UNAVAILABLE),

    // Auth
    AUTH4001("AUTH4001", "Redirect URI가 일치하지 않습니다.", HttpStatus.BAD_REQUEST),
    AUTH4002("AUTH4002", "state 값이 일치하지 않습니다.", HttpStatus.UNAUTHORIZED),
    AUTH4003("AUTH4003", "현재 비활성화된 소셜 로그인입니다.", HttpStatus.BAD_REQUEST),
    AUTH4010("AUTH4010", "인증 토큰이 필요합니다.", HttpStatus.UNAUTHORIZED),
    AUTH4011("AUTH4011", "유효하지 않은 인증 코드입니다.", HttpStatus.UNAUTHORIZED),
    AUTH4012("AUTH4012", "토큰이 만료되었습니다.", HttpStatus.UNAUTHORIZED),
    AUTH4013("AUTH4013", "유효하지 않은 토큰입니다.", HttpStatus.UNAUTHORIZED),
    AUTH4018("AUTH4018", "회원가입 세션이 만료되었습니다. 다시 시도해주세요.", HttpStatus.UNAUTHORIZED),
    AUTH4008("AUTH4008", "닉네임은 2~10자로 입력해주세요.", HttpStatus.BAD_REQUEST),
    AUTH4009("AUTH4009", "필수 정보를 모두 입력해주세요.", HttpStatus.BAD_REQUEST),
    AUTH4291("AUTH4291", "요청이 너무 많습니다. 잠시 후 다시 시도해주세요.", HttpStatus.TOO_MANY_REQUESTS),
    AUTH5021("AUTH5021", "카카오 서버 오류가 발생했습니다.", HttpStatus.INTERNAL_SERVER_ERROR),
    AUTH5022("AUTH5022", "네이버 서버 오류가 발생했습니다.", HttpStatus.INTERNAL_SERVER_ERROR),
    AUTH5023("AUTH5023", "구글 서버 오류가 발생했습니다.", HttpStatus.INTERNAL_SERVER_ERROR),

    // User
    USER4001("USER4001", "유효하지 않은 플랜 타입입니다.", HttpStatus.BAD_REQUEST),
    USER4002("USER4002", "이미 해당 플랜을 사용 중입니다.", HttpStatus.BAD_REQUEST),
    USER4003("USER4003", "하위 플랜으로는 변경할 수 없습니다.", HttpStatus.BAD_REQUEST),
    USER4004("USER4004", "FREE 플랜은 취소할 수 없습니다.", HttpStatus.BAD_REQUEST),
    USER4005("USER4005", "이미 동일한 플랜 변경이 예약되어 있습니다.", HttpStatus.BAD_REQUEST),
    USER4006("USER4006", "활성화된 구독이 있습니다. 구독 취소 후 탈퇴해주세요.", HttpStatus.BAD_REQUEST),
    USER4007("USER4007", "취소 예약된 구독이 없습니다.", HttpStatus.BAD_REQUEST),
    USER4041("USER4041", "사용자를 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    USER4042("USER4042", "활성화된 구독을 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    USER4091("USER4091", "이미 존재하는 사용자입니다.", HttpStatus.CONFLICT),
    USER4092("USER4092", "동시에 처리된 구독 변경 요청이 있습니다. 다시 시도해주세요.", HttpStatus.CONFLICT),

    // Storage
    STORAGE4001("STORAGE4001", "파일을 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    STORAGE4002("STORAGE4002", "스토리지 용량이 부족합니다.", HttpStatus.BAD_REQUEST),
    STORAGE4003("STORAGE4003", "검색어는 최소 2자 이상부터 입력 가능합니다.", HttpStatus.BAD_REQUEST),
    STORAGE4004("STORAGE4004", "허용되지 않은 파일 형식입니다.", HttpStatus.BAD_REQUEST),
    STORAGE4031("STORAGE4031", "자산 접근 권한이 없습니다.", HttpStatus.FORBIDDEN),
    STORAGE4005("STORAGE4005", "노트의 스토리지 용량(512MB)을 초과합니다.", HttpStatus.FORBIDDEN),

    // Asset
    ASSET4001("ASSET4001", "지원하지 않는 파일 형식입니다. PDF, PNG, JPEG, WEBP만 업로드 가능합니다.", HttpStatus.BAD_REQUEST),
    ASSET4002("ASSET4002", "파일 크기가 플랜 제한을 초과합니다.", HttpStatus.BAD_REQUEST),
    ASSET4005("ASSET4005", "파일명은 2자 이상 255자 이하로 입력해주세요.", HttpStatus.BAD_REQUEST),
    ASSET4031("ASSET4031", "해당 자산에 대한 접근 권한이 없습니다.", HttpStatus.FORBIDDEN),
    ASSET4041("ASSET4041", "자산을 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    ASSET4006("ASSET4006", "업로드가 완료되지 않은 파일입니다.", HttpStatus.BAD_REQUEST),
    ASSET4007("ASSET4007", "S3에 파일이 업로드되지 않았습니다.", HttpStatus.BAD_REQUEST),
    ASSET4091("ASSET4091", "이미 확인된 자산입니다.", HttpStatus.CONFLICT),
    ASSET4092("ASSET4092", "답변 생성에 사용된 자료는 아직 삭제할 수 없습니다.", HttpStatus.CONFLICT),
    ASSET4003("ASSET4003", "PDF 파일만 미리보기가 가능합니다.", HttpStatus.BAD_REQUEST),

    // Conversation (Chat)
    CONV4041("CONV4041", "채팅 세션을 찾을 수 없거나 접근 권한이 없습니다.", HttpStatus.NOT_FOUND),
    CONV4042("CONV4042", "대화를 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    CONV4031("CONV4031", "해당 대화에 접근할 권한이 없습니다.", HttpStatus.FORBIDDEN),
    CONV4001("CONV4001", "잘못된 기능 값이 포함되어 있습니다.", HttpStatus.BAD_REQUEST),
    CONV5001("CONV5001", "Proovy-ai 통신 중 오류가 발생했습니다.", HttpStatus.INTERNAL_SERVER_ERROR),
    CONV5002("CONV5002", "Proovy-ai 스트리밍 중 오류가 발생했습니다.", HttpStatus.INTERNAL_SERVER_ERROR),

    // Run (브라우저 run API browser-run-v1 — 문구는 계약 fixture와 같아야 한다)
    RUN4001("RUN4001", "요청 형식이 올바르지 않습니다.", HttpStatus.BAD_REQUEST),
    RUN4002("RUN4002", "지원하지 않는 요청 항목이 포함되어 있습니다.", HttpStatus.BAD_REQUEST),
    RUN4003("RUN4003", "이벤트 재개 위치가 올바르지 않습니다.", HttpStatus.BAD_REQUEST),
    RUN4004("RUN4004", "다른 실행의 이벤트 재개 위치입니다.", HttpStatus.BAD_REQUEST),
    RUN4021("RUN4021", "사용 가능한 잔여 사용량이 부족합니다.", HttpStatus.PAYMENT_REQUIRED),
    RUN4041("RUN4041", "대상을 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    RUN4091("RUN4091", "이 노트에서 진행 중인 답변이 있습니다.", HttpStatus.CONFLICT),
    RUN4092("RUN4092", "이미 사용된 요청 ID입니다.", HttpStatus.CONFLICT),
    RUN4221("RUN4221", "첨부 또는 참조한 자료를 사용할 수 없습니다.", HttpStatus.UNPROCESSABLE_ENTITY),
    RUN4291("RUN4291", "요청이 너무 많습니다. 잠시 후 다시 시도해 주세요.", HttpStatus.TOO_MANY_REQUESTS),

    // Note
    NOTE4001("NOTE4001", "노트 제목은 30자 이내로 입력해주세요.", HttpStatus.BAD_REQUEST),
    NOTE4002("NOTE4002", "노트 제목을 입력해주세요.", HttpStatus.BAD_REQUEST),
    NOTE4041("NOTE4041", "노트를 찾을 수 없습니다.", HttpStatus.NOT_FOUND),
    NOTE4031("NOTE4031", "노트 접근 권한이 없습니다.", HttpStatus.FORBIDDEN),
    NOTE5001("NOTE5001", "AI 노트 제목 생성에 실패했습니다.", HttpStatus.INTERNAL_SERVER_ERROR),

    // Credit
    CREDIT4001("CREDIT4001", "날짜 형식이 올바르지 않습니다.", HttpStatus.BAD_REQUEST),
    CREDIT4002("CREDIT4002", "조회 기간은 최대 90일까지 가능합니다.", HttpStatus.BAD_REQUEST),
    CREDIT4041("CREDIT4041", "크레딧 잔액 정보를 찾을 수 없습니다.", HttpStatus.NOT_FOUND),

    // Tool
    TOOL4001("TOOL4001", "유효하지 않은 도구 코드입니다.", HttpStatus.BAD_REQUEST);

    private final String code;
    private final String message;
    private final HttpStatus httpStatus;
}
