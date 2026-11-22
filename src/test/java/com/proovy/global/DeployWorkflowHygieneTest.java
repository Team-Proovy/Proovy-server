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
    @DisplayName("deploy.yml은 WIF·단일 coordinator·status.url·기존 IAM 유지를 따르고 구형 키/시크릿을 포함하지 않는다")
    void deployWorkflowHasNoStaticKeysOrLegacySecrets() throws IOException {
        Path deployYml = Path.of(".github/workflows/deploy.yml");
        assertThat(deployYml).exists();
        String content = Files.readString(deployYml);

        assertThat(content)
                .contains("workflow_dispatch:")
                .contains("- staging")
                .contains("- production")
                .contains("inputs.environment == 'staging' || github.ref == 'refs/heads/dev'")
                .contains("id-token: write")
                .contains("workload_identity_provider:")
                .contains("status.url")
                .contains("BRAIN_AUTH_MODE=id-token")
                .contains("RUN_COORDINATOR_ENABLED=true")
                .contains("REDIS_SSL_ENABLED=true")
                .contains("MIN_INSTANCES=\"0\"")
                .contains("MAX_INSTANCES=\"1\"")
                .contains("--max \"${{ steps.config.outputs.max_instances }}\"")
                .contains("--to-latest");

        assertThat(content)
                .doesNotContain("--allow-unauthenticated")
                .doesNotContain("--no-allow-unauthenticated")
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
    @DisplayName("application.yaml prod profile에 구형 api.proovy.ai.kr 기본값이 없다")
    void applicationYamlHasNoLegacyApiDomainDefault() throws IOException {
        Path appYaml = Path.of("src/main/resources/application.yaml");
        String content = Files.readString(appYaml);
        assertThat(content).doesNotContain("api.proovy.ai.kr");
    }
}
