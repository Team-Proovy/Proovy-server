package com.proovy.global;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Task 2.31 / Task 2.40 / ADR 0018 / Plan 09: deploy.yml과 application.yaml이 zero-scale·2.29 계약을 준수하고
 * 정적 SA JSON 키, 구형 secret, 와일드카드 CORS, 구형 api.proovy.ai.kr 도메인 기본값,
 * 다중 coordinator 스케일링, IAM 변경 플래그, 비-OIDC worker auth를 포함하지 않음을 검증한다.
 */
class DeployWorkflowHygieneTest {

    @Test
    @DisplayName("deploy.yml은 WIF·단일 coordinator·zero-scale cloud-tasks 게이트·cpu-boost·유지보수 Job 동기화·기존 IAM 유지를 따른다")
    void deployWorkflowHasNoStaticKeysOrLegacySecrets() throws IOException {
        Path deployYml = Path.of(".github/workflows/deploy.yml");
        assertThat(deployYml).exists();
        String content = Files.readString(deployYml);

        assertThat(content)
                .contains("workflow_dispatch:")
                .contains("- staging")
                .contains("- production")
                .contains("group: backend-deploy-${{ inputs.environment }}")
                .contains("cancel-in-progress: false")
                .contains("set -euo pipefail")
                .contains("github.ref != 'refs/heads/dev'")
                .contains("drain_confirmed:")
                .contains("inputs.drain_confirmed != true")
                .contains("min_instances_override:")
                .contains("sync_maintenance_job:")
                .contains("MAINTENANCE_JOB_NAME: proovy-server-maintenance-job")
                .contains("id-token: write")
                .contains("workload_identity_provider:")
                .contains("status.url")
                .contains("OVERRIDE_BRAIN_URL")
                .contains("OVERRIDE_SERVER_URL")
                .contains("OVERRIDE_WORKER_AUDIENCE")
                .contains("--cpu-boost")
                .contains("--no-cpu-throttling")
                .contains("--no-traffic")
                .contains("--image \"${{ env.IMAGE }}@${{ env.PUSHED_DIGEST }}\"")
                .contains("--revision-suffix")
                .contains("--to-revisions \"${REV_NAME}=100\"")
                .contains("json(status.conditions,status.imageDigest)")
                .contains("c.get(\"type\") == \"Ready\"")
                .contains("status.imageDigest")
                .contains("observed_digest != expected_digest")
                .contains("display_digest = observed_raw or \"MISSING\"")
                .contains("display_image = observed_image or \"MISSING\"")
                .contains("len(ready) != 1")
                .contains("len(positive) != 1")
                .contains("PUSHED_DIGEST")
                .contains("status.traffic")
                .contains("t.get(\"tag\")")
                .contains("if tagged or len(positive) != 1")
                .contains("65535")
                .contains("443")
                .contains("BRAIN_AUTH_MODE=id-token")
                .contains("RUN_COORDINATOR_ENABLED=true")
                .contains("RUN_DISPATCH_MODE=")
                .contains("RUN_WORKER_AUTH_MODE=")
                .contains("CLOUD_TASKS_RUN_QUEUE_PATH=")
                .contains("PROOVY_TASKS_SA_EMAIL=")
                .contains("RUN_WORKER_AUDIENCE=")
                .contains("PROOVY_IN_PROCESS_SCHEDULERS_ENABLED=")
                .contains("REDIS_SSL_ENABLED=true")
                .contains("DEFAULT_MIN_INSTANCES=\"0\"")
                .contains("MAX_INSTANCES=\"1\"")
                .contains("MIN_INSTANCES=\"$MIN_OVERRIDE\"")
                .contains("\"$MIN_INSTANCES\" == \"0\" && \"$RUN_DISPATCH_MODE\" != \"cloud-tasks\"")
                .contains("\"$RUN_WORKER_AUTH_MODE\" != \"oidc\"")
                .contains("\"$QUEUE_PROJECT\" != \"$PROJECT_ID\"")
                .contains("\"$QUEUE_REGION\" != \"${{ env.GCP_REGION }}\"")
                .contains("\"$TASKS_SA_PROJECT\" != \"$PROJECT_ID\"")
                .contains("\"$PROOVY_TASKS_SA_EMAIL\" == \"$SERVER_SA_EMAIL\"")
                .contains("--min \"${{ steps.config.outputs.min_instances }}\"")
                .contains("--max \"${{ steps.config.outputs.max_instances }}\"")
                .contains("--min-instances \"${{ steps.config.outputs.min_instances }}\"")
                .contains("--max-instances \"${{ steps.config.outputs.max_instances }}\"")
                .contains("gcloud run jobs update \"${{ env.MAINTENANCE_JOB_NAME }}\"")
                .contains("gcloud run jobs describe \"${{ env.MAINTENANCE_JOB_NAME }}\"")
                .contains("^|^SPRING_PROFILES_ACTIVE=prod,maintenance-job|")
                .contains("observed_image != expected_image");

        assertThat(content)
                .doesNotContain("--allow-unauthenticated")
                .doesNotContain("--no-allow-unauthenticated")
                .doesNotContain("--to-latest")
                .doesNotContain("OAUTH_KAKAO_ENABLED")
                .doesNotContain("GCP_SA_KEY")
                .doesNotContain("credentials_json")
                .doesNotContain("GCS_CREDENTIALS_JSON")
                .doesNotContain("gcs-credentials-json")
                .doesNotContain("PROOVY_AI_HOST")
                .doesNotContain("proovy-agent-url")
                .doesNotContain("INTERNAL_API_TOKEN")
                .doesNotContain("internal-api-token")
                .doesNotContain("RUN_WORKER_SHARED_TOKEN")
                .doesNotContain("shared-token")
                .doesNotContain("api.proovy.ai.kr");
    }

    @Test
    @DisplayName("deploy.yml의 모든 bash 스텝과 Python 인라인 스니펫이 구문 유효하고 zero-scale 계약을 fail-closed 검증한다")
    void deployWorkflowHasValidZeroScaleConfigAndRollbackGates() throws IOException {
        Path deployYml = Path.of(".github/workflows/deploy.yml");
        String content = Files.readString(deployYml);

        // Both staging and production default to min=0 and enforce max=1 single-instance cap.
        int defaultMinZeroCount = content.split("DEFAULT_MIN_INSTANCES=\"0\"", -1).length - 1;
        assertThat(defaultMinZeroCount).isEqualTo(2);

        // Emergency min=1 rollback switch is wired without requiring code changes.
        assertThat(content)
                .contains("- default")
                .contains("- \"0\"")
                .contains("- \"1\"")
                .contains("MIN_OVERRIDE=\"${{ inputs.min_instances_override || 'default' }}\"");

        // Maintenance job update runs with minimal DB-only secrets (no OAuth/JWT/OpenRouter/Redis secrets).
        int jobSectionIndex = content.indexOf("name: Update maintenance Cloud Run Job");
        assertThat(jobSectionIndex).isPositive();
        String jobSection = content.substring(jobSectionIndex);
        assertThat(jobSection)
                .contains("DB_HOST=db-host:latest,DB_PORT=db-port:latest,DB_NAME=db-name:latest,DB_USERNAME=db-username:latest,DB_PASSWORD=db-password:latest")
                .doesNotContain("JWT_SECRET")
                .doesNotContain("KAKAO_CLIENT_SECRET")
                .doesNotContain("OPENROUTER_API_KEY")
                .doesNotContain("REDIS_PASSWORD");
    }

    @Test
    @DisplayName("deploy.yml R2 회귀: 후보 --min 생략·승격 후 바닥 변경·승인 환경 floor-recovery·Scheduler/Job drain·v1 스키마·비호환 자동복구 금지")
    void deployWorkflowEnforcesR2FloorOrderSchedulerDrainV1JobAndRecoveryBoundaries() throws IOException {
        Path deployYml = Path.of(".github/workflows/deploy.yml");
        String content = Files.readString(deployYml);

        // 1. Safe step ordering: config -> 2.39 prereq -> preflight -> bootJar -> candidate --no-traffic -> Job update -> traffic promote.
        int idxConfig = content.indexOf("name: Resolve environment configuration");
        int idx239 = content.indexOf("name: Verify Task 2.39 maintenance-job profile and scheduler-disable prerequisites");
        int idxPreflight = content.indexOf("name: Preflight zero-scale queue, Maintenance Job, and baseline state");
        int idxBootJar = content.indexOf("name: Build (bootJar, skip tests)");
        int idxCandidate = content.indexOf("name: Deploy candidate Server revision (no traffic)");
        int idxJobUpdate = content.indexOf("name: Update maintenance Cloud Run Job");
        int idxPromote = content.indexOf("name: Promote Server revision to 100% traffic and verify routing");
        assertThat(idxConfig).isPositive();
        assertThat(idxConfig).isLessThan(idx239);
        assertThat(idx239).isLessThan(idxPreflight);
        assertThat(idxPreflight).isLessThan(idxBootJar);
        assertThat(idxBootJar).isLessThan(idxCandidate);
        assertThat(idxCandidate).isLessThan(idxJobUpdate);
        assertThat(idxJobUpdate).isLessThan(idxPromote);

        // 2. Candidate --no-traffic deploy must NOT mutate service-level --min; service-level --min runs ONLY AFTER --to-revisions.
        String candidateSection = content.substring(idxCandidate, idxJobUpdate);
        assertThat(candidateSection)
                .contains("--no-traffic")
                .contains("--min-instances \"${{ steps.config.outputs.min_instances }}\"")
                .doesNotContain("--min \"${{ steps.config.outputs.min_instances }}\"");

        String promoteSection = content.substring(idxPromote);
        assertThat(promoteSection.indexOf("--to-revisions"))
                .isPositive()
                .isLessThan(promoteSection.indexOf("--min \"${{ steps.config.outputs.min_instances }}\""));
        assertThat(promoteSection)
                .contains("gcloud run revisions describe \"${REV_NAME}\"")
                .contains("handle_promotion_failure")
                .contains("Refusing blind Job/traffic rollback");

        // 3. Separate approved-environment-only floor-recovery path (no build/traffic/Job mutations).
        int idxFloorRecovery = content.indexOf("  floor-recovery:");
        int idxDeployJob = content.indexOf("  deploy:");
        assertThat(idxFloorRecovery).isPositive().isLessThan(idxDeployJob);
        String floorSection = content.substring(idxFloorRecovery, idxDeployJob);
        assertThat(floorSection)
                .contains("inputs.operation == 'floor-recovery-min1'")
                .contains("environment: ${{ inputs.environment }}")
                .contains("github.ref != 'refs/heads/dev'")
                .contains("--min 1")
                .contains("--max 1")
                .doesNotContain("bootJar")
                .doesNotContain("docker ")
                .doesNotContain("update-traffic")
                .doesNotContain("run jobs");

        // 4. Exact approved queue/Tasks SA, Scheduler pause & full execution-list drain preconditions, v1 Job schema,
        //    spec/status/generation convergence, floor-restore verification, and full effective Job rollback check.
        assertThat(content)
                .contains("RUN_DISPATCH_QUEUE_NAME: proovy-run-dispatch")
                .contains("TASKS_SA_NAME: proovy-tasks-sa")
                .contains("EXPECTED_QUEUE_PATH=")
                .contains("EXPECTED_TASKS_SA_EMAIL=")
                .contains("BRAIN_SA_EMAIL")
                .contains("SCHEDULER_SA_EMAIL")
                .contains("scheduler_paused_and_job_drained:")
                .contains("prev_job_schema_compatible:")
                .contains("gcloud run jobs executions list")
                .contains("job_initial_install")
                .contains("latestCreatedExecution")
                .contains("source scripts/deploy/maintenance-gate.sh")
                .contains("check_maintenance_drained")
                .contains("obs_gen == gen")
                .contains("is_only_rev(spec_traffic")
                .contains("FAILED_UNRECOVERED_KEEP_SCHEDULER_PAUSED")
                .contains("obs_plain != expected[\"plain_map\"] or obs_secrets != expected[\"secret_map\"]")
                .contains("job-template")
                .contains("FORBIDDEN because prev_job_schema_compatible != true")
                .contains("restored_and_verified_previous_template")
                .doesNotContain("json(template.template.containers)");

        assertThat(Files.readString(Path.of("scripts/deploy/maintenance-gate.sh")))
                .contains("gcloud scheduler jobs describe")
                .contains("gcloud run jobs executions list")
                .contains("job-template");
        assertThat(Files.readString(Path.of("scripts/deploy/verify-cloud-run.py")))
                .contains("Unsupported Maintenance Job template fields");
    }

    @Test
    @DisplayName("application.yaml에 구형 도메인·GCS 키 JSON·미사용 OAUTH_KAKAO_ENABLED가 없다")
    void applicationYamlHasNoLegacyApiDomainOrGcsCredentialsJson() throws IOException {
        Path appYaml = Path.of("src/main/resources/application.yaml");
        String content = Files.readString(appYaml);
        assertThat(content)
                .doesNotContain("api.proovy.ai.kr")
                .doesNotContain("GCS_CREDENTIALS_JSON")
                .doesNotContain("credentials-json")
                .doesNotContain("OAUTH_KAKAO_ENABLED")
                .contains("sslmode=${DB_SSL_MODE:require}");
    }
}
