package com.proovy.global;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Task 2.31 / ADR 0018 / Plan 09: deploy.yml과 application.yaml이 2.29 계약을 준수하고
 * 정적 SA JSON 키, 구형 secret, 와일드카드 CORS, 구형 api.proovy.ai.kr 도메인 기본값,
 * 다중 coordinator 스케일링, IAM 변경 플래그를 포함하지 않음을 검증한다.
 */
class DeployWorkflowHygieneTest {

    @Test
    @DisplayName("deploy.yml은 WIF·단일 coordinator·no-cpu-throttling·환경별 concurrency·status.url·기존 IAM 유지를 따른다")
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
                .contains("id-token: write")
                .contains("workload_identity_provider:")
                .contains("status.url")
                .contains("OVERRIDE_BRAIN_URL")
                .contains("OVERRIDE_SERVER_URL")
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
                .contains("REDIS_SSL_ENABLED=true")
                .contains("MIN_INSTANCES=\"0\"")
                .contains("MAX_INSTANCES=\"1\"")
                .contains("--max \"${{ steps.config.outputs.max_instances }}\"");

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
                .doesNotContain("api.proovy.ai.kr");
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
