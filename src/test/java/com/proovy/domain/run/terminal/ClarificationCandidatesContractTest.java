package com.proovy.domain.run.terminal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.proovy.domain.run.brain.InternalRunWire;
import com.proovy.domain.run.brain.SourceEvent;
import com.proovy.domain.run.contract.AssistantMessageContent;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ClarificationCandidatesContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void acceptsValidClarificationCandidatesAndReplaysCamelCaseBrowserPayload() throws Exception {
        SourceEvent source = InternalRunWire.read("""
                {
                  "contract_version": "brain-source-v1",
                  "run_id": "run-7",
                  "attempt": 1,
                  "fence_token": "fence-9f8c",
                  "source_event_id": "run-7:terminal:r0:b4c05df04575822cec85",
                  "occurred_at": "2026-10-01T09:00:00Z",
                  "type": "run.completed",
                  "payload": {
                    "response_disposition": "clarification_only",
                    "clarification_reason": "ambiguous_target",
                    "clarification_candidates": [
                      {
                        "asset_id": "asset-note-pdf-1",
                        "file_name": "미적분_기출문제집.pdf",
                        "page_number": 18,
                        "unit_title": "1단원 수열의 극한",
                        "problem_number": "34"
                      },
                      {
                        "asset_id": "asset-note-pdf-2",
                        "file_name": "심화문제집.pdf",
                        "page_number": 64,
                        "unit_title": null,
                        "problem_number": "34"
                      }
                    ],
                    "assistant_response": {
                      "schema_version": "assistant-response-v1",
                      "response_pages": [
                        {
                          "response_page_id": "page-1",
                          "presentation": "main",
                          "result_blocks": [
                            {
                              "block_id": "block-1",
                              "kind": "rich_text",
                              "body": "34번 문제가 여러 곳에 있습니다. 어느 문제를 풀까요?"
                            }
                          ]
                        }
                      ],
                      "source_references": []
                    },
                    "verified_solutions": [],
                    "selected_page_provenance": [],
                    "model": "fake/main-model",
                    "tier": "main",
                    "verification_summary": [],
                    "source_labels": []
                  }
                }
                """, SourceEvent.class);

        AcceptedTerminal accepted = TerminalAcceptance.accept(
                source, TerminalAcceptanceScope.textOnly("run-7", 1, "fence-9f8c", 1L, 10L));
        assertThat(accepted).isInstanceOf(AcceptedCompletion.class);
        AcceptedCompletion completion = (AcceptedCompletion) accepted;

        assertThat(completion.clarificationCandidates()).isNotNull();
        assertThat(completion.clarificationCandidates().size()).isEqualTo(2);
        assertThat(completion.clarificationCandidates().get(0).get("assetId").asText()).isEqualTo("asset-note-pdf-1");
        assertThat(completion.clarificationCandidates().get(0).get("fileName").asText()).isEqualTo("미적분_기출문제집.pdf");
        assertThat(completion.clarificationCandidates().get(0).get("pageNumber").asInt()).isEqualTo(18);
        assertThat(completion.clarificationCandidates().get(0).get("unitTitle").asText()).isEqualTo("1단원 수열의 극한");
        assertThat(completion.clarificationCandidates().get(0).get("problemNumber").asText()).isEqualTo("34");
        assertThat(completion.clarificationCandidates().get(1).get("unitTitle").isNull()).isTrue();

        ObjectNode summary = TerminalReplay.completedSummary(
                UUID.randomUUID().toString(),
                completion.disposition(),
                completion.clarificationReason(),
                completion.model(),
                completion.tier(),
                completion.clarificationCandidates());
        ObjectNode browserPayload = TerminalReplay.completedPayload(
                summary,
                new TerminalReplay.CompletedMessage(
                        UUID.randomUUID(),
                        completion.responsePages(),
                        completion.sourceReferences(),
                        completion.plainText(),
                        completion.contentSha256(),
                        completion.verificationSummary(),
                        null,
                        null,
                        null),
                assetId -> true);
        assertThat(browserPayload.get("clarificationCandidates")).isEqualTo(completion.clarificationCandidates());

        AssistantMessageContent content = new AssistantMessageContent(
                "clarification_only",
                "ambiguous_target",
                browserPayload.get("assistantResponse"),
                List.of(),
                null,
                null,
                null,
                null,
                null,
                browserPayload.get("clarificationCandidates"));
        String serialized = JSON.writeValueAsString(content);
        assertThat(serialized).contains("\"clarificationCandidates\"");
        assertThat(serialized).doesNotContain("clarification_candidates");
    }

    @Test
    void rejectsClarificationCandidatesOnEmptyOrDuplicate() {
        SourceEvent emptyCandidates = InternalRunWire.read("""
                {
                  "contract_version": "brain-source-v1",
                  "run_id": "run-7",
                  "attempt": 1,
                  "fence_token": "fence-9f8c",
                  "source_event_id": "run-7:terminal:r0:b4c05df04575822cec85",
                  "occurred_at": "2026-10-01T09:00:00Z",
                  "type": "run.completed",
                  "payload": {
                    "response_disposition": "clarification_only",
                    "clarification_reason": "ambiguous_target",
                    "clarification_candidates": [],
                    "assistant_response": {
                      "schema_version": "assistant-response-v1",
                      "response_pages": [
                        {
                          "response_page_id": "page-1",
                          "presentation": "main",
                          "result_blocks": [
                            {"block_id": "block-1", "kind": "rich_text", "body": "어느 문제인가요?"}
                          ]
                        }
                      ],
                      "source_references": []
                    },
                    "verified_solutions": [],
                    "selected_page_provenance": [],
                    "model": "fake/main-model",
                    "tier": "main",
                    "verification_summary": [],
                    "source_labels": []
                  }
                }
                """, SourceEvent.class);

        assertThatThrownBy(() -> TerminalAcceptance.accept(
                emptyCandidates, TerminalAcceptanceScope.textOnly("run-7", 1, "fence-9f8c", 1L, 10L)))
                .isInstanceOf(TerminalRejection.class);

        SourceEvent duplicateCandidates = InternalRunWire.read("""
                {
                  "contract_version": "brain-source-v1",
                  "run_id": "run-7",
                  "attempt": 1,
                  "fence_token": "fence-9f8c",
                  "source_event_id": "run-7:terminal:r0:b4c05df04575822cec85",
                  "occurred_at": "2026-10-01T09:00:00Z",
                  "type": "run.completed",
                  "payload": {
                    "response_disposition": "clarification_only",
                    "clarification_reason": "ambiguous_target",
                    "clarification_candidates": [
                      {"asset_id": "a1", "file_name": "a.pdf", "page_number": 5, "unit_title": null, "problem_number": "3"},
                      {"asset_id": "a1", "file_name": "a.pdf", "page_number": 5, "unit_title": "1단원", "problem_number": "3"}
                    ],
                    "assistant_response": {
                      "schema_version": "assistant-response-v1",
                      "response_pages": [
                        {
                          "response_page_id": "page-1",
                          "presentation": "main",
                          "result_blocks": [
                            {"block_id": "block-1", "kind": "rich_text", "body": "어느 문제인가요?"}
                          ]
                        }
                      ],
                      "source_references": []
                    },
                    "verified_solutions": [],
                    "selected_page_provenance": [],
                    "model": "fake/main-model",
                    "tier": "main",
                    "verification_summary": [],
                    "source_labels": []
                  }
                }
                """, SourceEvent.class);

        assertThatThrownBy(() -> TerminalAcceptance.accept(
                duplicateCandidates, TerminalAcceptanceScope.textOnly("run-7", 1, "fence-9f8c", 1L, 10L)))
                .isInstanceOf(TerminalRejection.class);

        assertThatThrownBy(() -> new AssistantMessageContent(
                "clarification_only", "ambiguous_target", JsonNodeFactory.instance.objectNode(),
                List.of(), null, null, null, null, null, JsonNodeFactory.instance.arrayNode()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsBracketMarkersInProblemNumberMatchingBrainValidator() {
        SourceEvent bracketedProblemNumber = InternalRunWire.read("""
                {
                  "contract_version": "brain-source-v1",
                  "run_id": "run-7",
                  "attempt": 1,
                  "fence_token": "fence-9f8c",
                  "source_event_id": "run-7:terminal:r0:b4c05df04575822cec85",
                  "occurred_at": "2026-10-01T09:00:00Z",
                  "type": "run.completed",
                  "payload": {
                    "response_disposition": "clarification_only",
                    "clarification_reason": "ambiguous_target",
                    "clarification_candidates": [
                      {"asset_id": "a1", "file_name": "a.pdf", "page_number": 5, "unit_title": "1단원", "problem_number": "[[34]]"}
                    ],
                    "assistant_response": {
                      "schema_version": "assistant-response-v1",
                      "response_pages": [
                        {
                          "response_page_id": "page-1",
                          "presentation": "main",
                          "result_blocks": [
                            {"block_id": "block-1", "kind": "rich_text", "body": "어느 문제인가요?"}
                          ]
                        }
                      ],
                      "source_references": []
                    },
                    "verified_solutions": [],
                    "selected_page_provenance": [],
                    "model": "fake/main-model",
                    "tier": "main",
                    "verification_summary": [],
                    "source_labels": []
                  }
                }
                """, SourceEvent.class);

        assertThatThrownBy(() -> TerminalAcceptance.accept(
                bracketedProblemNumber, TerminalAcceptanceScope.textOnly("run-7", 1, "fence-9f8c", 1L, 10L)))
                .isInstanceOf(TerminalRejection.class);
    }

    @Test
    void rejectsExplicitNullClarificationCandidatesWhileAcceptingAbsent() {
        SourceEvent explicitNull = InternalRunWire.read("""
                {
                  "contract_version": "brain-source-v1",
                  "run_id": "run-7",
                  "attempt": 1,
                  "fence_token": "fence-9f8c",
                  "source_event_id": "run-7:terminal:r0:b4c05df04575822cec85",
                  "occurred_at": "2026-10-01T09:00:00Z",
                  "type": "run.completed",
                  "payload": {
                    "response_disposition": "clarification_only",
                    "clarification_reason": "ambiguous_target",
                    "clarification_candidates": null,
                    "assistant_response": {
                      "schema_version": "assistant-response-v1",
                      "response_pages": [
                        {
                          "response_page_id": "page-1",
                          "presentation": "main",
                          "result_blocks": [
                            {"block_id": "block-1", "kind": "rich_text", "body": "어느 문제인가요?"}
                          ]
                        }
                      ],
                      "source_references": []
                    },
                    "verified_solutions": [],
                    "selected_page_provenance": [],
                    "model": "fake/main-model",
                    "tier": "main",
                    "verification_summary": [],
                    "source_labels": []
                  }
                }
                """, SourceEvent.class);

        assertThatThrownBy(() -> TerminalAcceptance.accept(
                explicitNull, TerminalAcceptanceScope.textOnly("run-7", 1, "fence-9f8c", 1L, 10L)))
                .isInstanceOf(TerminalRejection.class);
    }
}
