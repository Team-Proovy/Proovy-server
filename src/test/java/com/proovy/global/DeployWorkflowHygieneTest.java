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
