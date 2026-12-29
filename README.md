# Proovy API

이공계 대학생을 위한 AI 튜터 서비스 백엔드

## 기술 스택

- **언어**: Java 21
- **프레임워크**: Spring Boot 3.x
- **데이터베이스**: PostgreSQL
- **캐시**: Redis
- **빌드 도구**: Gradle
- **API 문서**: Springdoc OpenAPI (Swagger)
- **아키텍처**: DDD (Domain-Driven Design)

## 배포 환경

| 서비스 | URL |
|--------|-----|
| 프론트엔드 | https://proovy.ai.kr/ |
| API 게이트웨이 | https://api.proovy.ai.kr/ |
| Spring API | https://api.proovy.ai.kr/api/* |
| AI API | https://api.proovy.ai.kr/ai/* |
| Swagger UI | https://api.proovy.ai.kr/swagger-ui/index.html#/ |

## 프로젝트 구조

```
proovy-api/
├── src/
│   ├── main/
│   │   ├── java/com/proovy/
│   │   │   ├── ProovyApiApplication.java
│   │   │   ├── global/                    # 전역 설정 및 공통 기능
│   │   │   │   ├── config/                # 설정 클래스
│   │   │   │   ├── response/              # API 공통 응답 포맷
│   │   │   │   ├── exception/             # 전역 예외 처리
│   │   │   │   ├── security/              # 인증/인가 설정 (JWT, OAuth)
│   │   │   │   ├── util/                  # 유틸리티 클래스
│   │   │   │   ├── tool/                  # 도구 설정 및 관리
│   │   │   │   └── infra/                 # 외부 인프라 연동
│   │   │   │       ├── s3/                # AWS S3 연동
│   │   │   │       └── http/              # HTTP 클라이언트
│   │   │   │
│   │   │   └── domain/                    # 도메인별 비즈니스 로직 (DDD)
│   │   │       ├── auth/                  # 인증 도메인
│   │   │       │   ├── controller/        # 소셜 로그인, 회원가입, 토큰 갱신
│   │   │       │   ├── service/
│   │   │       │   ├── dto/
│   │   │       │   ├── provider/          # OAuth 제공자별 구현
│   │   │       │   └── entity/
│   │   │       │
│   │   │       ├── user/                  # 사용자 도메인
│   │   │       │   ├── controller/        # 프로필 조회/수정, 회원 탈퇴
│   │   │       │   ├── service/
│   │   │       │   ├── dto/
│   │   │       │   ├── entity/            # User, Plan 엔티티
│   │   │       │   └── repository/
│   │   │       │
│   │   │       ├── note/                  # 노트 도메인
│   │   │       │   ├── controller/        # 노트 CRUD, 목록 조회
│   │   │       │   ├── service/
│   │   │       │   ├── dto/
│   │   │       │   ├── entity/            # Note 엔티티
│   │   │       │   └── repository/
│   │   │       │
│   │   │       ├── asset/                 # 자산 도메인 (파일 관리)
│   │   │       │   ├── controller/        # 파일 업로드/다운로드/삭제
│   │   │       │   ├── service/           # S3 연동, 스토리지 관리
│   │   │       │   ├── dto/
│   │   │       │   ├── entity/            # Asset 엔티티
│   │   │       │   └── repository/
│   │   │       │
│   │   │       ├── storage/               # 스토리지 도메인
│   │   │       │   ├── controller/        # 스토리지 현황 조회
│   │   │       │   ├── service/
│   │   │       │   └── dto/
│   │   │       │
│   │   │       ├── ocr/                   # OCR 도메인
│   │   │       │   ├── controller/        # OCR 처리 API
│   │   │       │   ├── service/           # AI 서버 연동
│   │   │       │   ├── dto/
│   │   │       │   └── entity/            # OcrResult 엔티티
│   │   │       │
│   │   │       ├── conversation/          # 대화 도메인
│   │   │       │   ├── controller/        # 대화 전송, 목록 조회
│   │   │       │   ├── service/           # AI 응답 생성, 도구 실행
│   │   │       │   ├── dto/
│   │   │       │   ├── entity/            # Conversation, Message 엔티티
│   │   │       │   └── repository/
│   │   │       │
│   │   │       ├── credit/                # 크레딧 도메인
│   │   │       │   ├── controller/        # 크레딧 조회, 사용, 내역
│   │   │       │   ├── service/           # 크레딧 차감/충전 로직
│   │   │       │   ├── dto/
│   │   │       │   │   ├── request/
│   │   │       │   │   └── response/
│   │   │       │   ├── entity/            # CreditBalance, CreditHistory 엔티티
│   │   │       │   └── repository/
│   │   │       │
│   │   │       └── embedding/             # 임베딩 도메인
│   │   │           ├── NoteEmbedding.java
│   │   │           ├── NoteEmbeddingRepository.java
│   │   │           └── service/
│   │   │
│   │   └── resources/
│   │       ├── application.yaml           # 애플리케이션 설정
│   │       └── db/migration/              # DB 마이그레이션
│   │
│   └── test/                              # 테스트 코드
│       └── java/com/proovy/
│
├── build.gradle                           # Gradle 빌드 설정
├── settings.gradle
└── README.md
```

## 도메인별 기능 설명

### 1. Auth 도메인
- 소셜 로그인 (OAuth)
- 휴대폰 인증 발송/확인
- 회원가입 완료
- 토큰 갱신 (Access/Refresh Token)
- 로그아웃

### 2. User 도메인
- 내 정보 조회 (프로필, 요금제, 크레딧)
- 내 정보 수정 (닉네임, 학과 등)
- 회원 탈퇴

### 3. Note 도메인
- 노트 목록 조회 (페이징)
- 노트 상세 조회 (채팅방 입장)
- 노트 제목 수정
- 노트 삭제

### 4. Asset 도메인 (파일 관리)
- 파일 업로드 (Presigned URL 방식)
- 파일 업로드 완료 확인
- 파일 다운로드 URL 발급
- 파일 뷰어 URL 발급
- 파일 목록 조회
- 파일 삭제 (단일/일괄)

### 5. Storage 도메인
- 전체 스토리지 현황 조회

### 6. OCR 도메인
- 이미지/PDF에서 텍스트 추출
- OCR 처리 상태 조회
- AI 서버 연동

### 7. Conversation 도메인
- Note가 유일한 대화 단위 (`conversationId = noteId`), 메시지는 Note에 직접 연결
- 캔버스 이미지 업로드
- 대화 검색
- 신규 run 접수·SSE·취소는 `POST /api/conversations`·`/api/ai-runs/*`(browser-run-v1). 구형 `/stream/v2`·ChatSession 경로는 없다

### 8. Credit 도메인
- 크레딧 잔액 조회
- 크레딧 사용 (차감)
- 크레딧 사용 내역 조회 (페이징, 필터링)
- 크레딧 비용 정보 조회
- 예상 크레딧 비용 조회

### 9. Run 도메인 (S07 저장 기반)
- `ai_runs`·`ai_run_events`·`run_asset_dependencies`, `verified_solutions`, `request_usage_*` ledger
- 상태 전이·불변 snapshot·Active Run 제약은 DB baseline에서 강제

## 데이터베이스

- 제품 schema는 빈 DB에서 `db/migration/V1__product_baseline.sql`로 생성한다. 과거 migration·데이터 이관은 없으며 이후 변경은 `V2__...`부터 versioned migration으로 추가한다.
- `baseline-on-migrate`는 꺼져 있어 과거 schema/history가 있는 DB에서는 기동이 실패한다.
- Server ↔ Brain DB role 경계는 `db/provisioning/role-boundary.sql`(Flyway 미실행, 운영자 적용)로 고정한다.

### DB 통합 테스트

실제 Postgres에 테스트마다 격리 database를 만들어 제약·role·baseline을 검사한다 (superuser 접속 필요).

```bash
docker run -d --name proovy-postgres-test -p 127.0.0.1:21432:5432 \
  -e POSTGRES_USER=proovy -e POSTGRES_PASSWORD=proovy123 postgres:15-alpine
PROOVY_TEST_PG_URL=jdbc:postgresql://127.0.0.1:21432/postgres \
PROOVY_TEST_PG_USER=proovy PROOVY_TEST_PG_PASSWORD=proovy123 \
PROOVY_REQUIRE_DB_TESTS=true ./gradlew test
```

환경변수가 없으면 DB 테스트는 skip(미실행)되고, `PROOVY_REQUIRE_DB_TESTS=true`(CI)이면 실패한다.

**전용 일회용 Postgres 클러스터에서만 실행한다.** role 경계 테스트는 cluster 단위 role(`proovy_server`, `brain_*`)을
만들고 비밀번호를 덮어쓰며, database를 지워도 role은 남는다. 공유·운영 클러스터를 `PROOVY_TEST_PG_URL`로 지정하지 않는다.

### 실제 Brain 연동 테스트 (task 1.87) — **CI에서는 실행되지 않는다**

`com.proovy.integration.brain.ServerBrainIntegrationTest`는 proovy-brain `testkit/`이 띄운 실제 Python 내부 API·runtime과
Server 전체 경로를 연결해 spec 07 Verification을 검사한다. proovy-brain이 private이라 Server CI는 Brain을 checkout할 수 없고,
사용자 결정으로 **CI에서는 skip**한다. skip은 통과가 아니다 — 테스트 로그에 `NOT EXECUTED — real Brain integration …` 이유가
남고 JUnit 보고서에는 skipped로 집계된다. 결과는 아래 로컬 명령으로 만들고 이슈·PR에 Server·Brain commit과 함께 기록한다.

```bash
# proovy-brain checkout(uv sync --locked 완료)을 원하는 commit에 맞춘 뒤
BRAIN_DIR=../proovy-brain PG_CONTAINER=proovy-postgres-brain-it scripts/brain-integration/run-local.sh
# JDK가 없으면 GRADLE_IN_DOCKER=1 (eclipse-temurin:21-jdk 임시 컨테이너, --network host)
```

스크립트는 격리 Postgres(tmpfs) → Brain testkit supervisor → Gradle(`PROOVY_REQUIRE_BRAIN_IT=true`라 미구성 시 실패) → 정리 순서로
돌고, Brain fixture sha256이 `src/test/resources/contracts/brain/PIN*.json`과 같은지·Brain commit이 checkout과 같은지도 검사한다.
모델·Daytona는 offline fake seat이고 일부 결과(자료 부재 안내·scope 밖 출처·변조 envelope)는 testkit scripted다 — 수학 품질·실제
provider·Cloud Run identity는 이 테스트가 인증하지 않는다(S14).

## API 문서

- **Swagger UI**: https://api.proovy.ai.kr/swagger-ui/index.html#/

## Cloud Run 배포·유지보수·롤백 경계

- `.github/workflows/deploy.yml`은 `refs/heads/dev`에서만 실행할 수 있으며, `drain_confirmed=true`는 **운영자가 사전에 수행한 차단/배수 확인 게이트**입니다(불리언 입력 자체가 트래픽을 배수하지 않음).
- **Zero-Scale(`min=0`) fail-closed 게이트 (Task 2.40)**: 스테이징과 운영 모두 `MIN_INSTANCES=0` 배포는 `RUN_DISPATCH_MODE=cloud-tasks`를 필수 요구하며, 동일 프로젝트·리전(`asia-northeast3`)의 `CLOUD_TASKS_RUN_QUEUE_PATH`, 전용 `PROOVY_TASKS_SA_EMAIL`, `RUN_WORKER_AUTH_MODE=oidc`, `https://` `RUN_WORKER_AUDIENCE == status.url` 검증을 통과하지 못하면 인증·배포 전에 즉시 차단됩니다.
- **긴급 `min=1` 롤백 스위치**: 코드 변경 없이 지연·콜드 스타트 완화가 필요하면 `workflow_dispatch`에서 `min_instances_override=1`을 선택해 즉시 `MIN_INSTANCES=1`로 복귀할 수 있습니다(`--max=1` 단일 인스턴스 상한 및 `--cpu-boost` 유지).
- **유지보수 Cloud Run Job 동기화**: `cloud-tasks` 모드(`sync_maintenance_job=true`)에서는 서비스 승격 전 `proovy-server-maintenance-job`도 동일한 `${IMAGE}@${PUSHED_DIGEST}`와 `SPRING_PROFILES_ACTIVE=prod,maintenance-job`으로 갱신·검증합니다(`proovyCloudRunDeployer`에 `run.jobs.get`, `run.jobs.update` 권한 필요).
- **최초 배포 재시도**. Scheduler가 아직 없으면 첫 Job 이미지 동기화에서 Job에 `proovy-maintenance-bootstrap=pending` 라벨을 함께 기록합니다. Job 갱신 뒤 배포가 끊겼다면 접수 차단과 실행 금지를 유지하고 같은 배포 워크플로를 다시 실행합니다. Ready 상태와 generation이 일치하고, Job이 skeleton이거나 digest 이미지와 해당 라벨을 가지고 있으며 실행 이력이 비어 있어야 Scheduler 부재가 허용됩니다. Scheduler를 확인한 후의 Job 동기화는 이 라벨을 제거합니다. 운영자가 라벨을 수동으로 추가할 필요는 없습니다.
- 기존 앱 서비스에 Flyway(V10–V13)를 포함한 새 리비전을 올리기 전에는 라이브 경로 및 tag 경로의 신규 접수를 중지하고, 진행 중인 요청·업로드·비종료 run과 백그라운드 작업(예약된 자산 정리 포함)이 모두 정지·배수될 때까지 대기한 뒤 현재 이미지 digest·트래픽·스키마 기준선을 기록하고 검증이 끝날 때까지 접수 차단을 유지해야 합니다(초기 skeleton 서비스는 기존 앱 writer가 없음을 명시 확인; 실제 운영자 배수 증빙은 별도 릴리스 선행 조건).
- 배포 시 기존 revision tag 유무를 먼저 검사하고, `--no-traffic`으로 리비전을 생성해 `Ready=True`와 `imageDigest` 일치를 확인한 뒤에만 `--to-revisions <REV>=100`으로 전환합니다.
- 후보 전용/혼합 쓰기(V10 `purpose`·outbox, V11 `turn_attachment` staging, V12 `run_dispatch_reservations`, V13 유지보수 커서·썸네일 작업)가 발생한 뒤에는 **트래픽 전환만으로는 DB 롤백이 성립하지 않으므로**, 신규 접수를 닫은 상태에서 forward fix 또는 별도 계획된 스키마/데이터 복구를 사용하고 Brain·Front 버전 호환성을 함께 맞춥니다.
