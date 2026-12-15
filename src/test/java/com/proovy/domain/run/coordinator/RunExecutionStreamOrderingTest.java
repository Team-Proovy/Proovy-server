package com.proovy.domain.run.coordinator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.proovy.domain.run.brain.InternalRunRequest;
import com.proovy.domain.run.brain.RunOperation;
import com.proovy.domain.run.brain.SourceEvent;
import com.proovy.domain.run.brain.SourceEventType;
import com.proovy.domain.run.event.ActivityAppendResult;
import com.proovy.domain.run.event.RunEventStore;
import com.proovy.domain.run.repository.AiRunRepository;
import com.proovy.domain.run.terminal.RunTerminalService;
import com.proovy.global.infra.brain.BrainCallException;
import com.proovy.global.infra.brain.BrainFailureKind;
import com.proovy.global.infra.brain.BrainRunClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Reactor {@code Flux.toStream(8)}의 {@code BlockingIterable}이 큐에 적재된 {@code onNext}(예: {@code activity.canceled})보다
 * 뒤이은 {@code onError(STREAM_ENDED_WITHOUT_TERMINAL)}를 먼저 던져 마지막 Activity를 유실하지 않는지 결정적으로 검증한다.
 */
class RunExecutionStreamOrderingTest {

    @Test
    void queuedActivityBeforeImmediateEofErrorIsPersistedBeforePropagatingEof() {
        UUID runId = UUID.randomUUID();
        BrainRunClient brain = mock(BrainRunClient.class);
        RunEventStore events = mock(RunEventStore.class);
        RunTerminalService terminals = mock(RunTerminalService.class);
        RunClaimStore claims = mock(RunClaimStore.class);
        AiRunRepository runs = mock(AiRunRepository.class);
        RunAssetAccessProvider access = mock(RunAssetAccessProvider.class);
        InternalRunRequest request = mock(InternalRunRequest.class);

        SourceEvent activityCanceled = new SourceEvent(
                "brain-source-v1",
                runId.toString(),
                1,
                "fence-1",
                runId + ":activity-1:canceled",
                OffsetDateTime.ofInstant(Instant.parse("2026-12-12T00:00:00Z"), ZoneOffset.UTC),
                SourceEventType.ACTIVITY_CANCELED,
                JsonNodeFactory.instance.objectNode()
                        .put("kind", "input_analysis")
                        .put("activity_id", "activity-1"));

        // Synchronously queues BOTH onNext(activity.canceled) AND onError(STREAM_ENDED_WITHOUT_TERMINAL)
        // before the blocking iterator reads the first item.
        when(brain.stream(request)).thenReturn(
                Flux.just(activityCanceled)
                        .concatWith(Mono.error(BrainCallException.of(
                                RunOperation.STREAM, BrainFailureKind.STREAM_ENDED_WITHOUT_TERMINAL))));
        when(events.appendActivity(activityCanceled))
                .thenReturn(new ActivityAppendResult(ActivityAppendResult.Outcome.APPENDED, 4L));

        RunCoordinatorProperties props = new RunCoordinatorProperties(
                true, "test-owner", 1,
                new RunCoordinatorProperties.BrainCapacity(1, 1),
                Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(30),
                Duration.ofSeconds(10), Duration.ZERO,
                new RunCoordinatorProperties.Redelivery(1, 1, Duration.ofMillis(10), Duration.ofMillis(50)),
                new RunCoordinatorProperties.Recovery(Duration.ofSeconds(10), 1, 1),
                Duration.ZERO, Duration.ofSeconds(3));
        RunExecution.Dependencies deps = new RunExecution.Dependencies(
                brain, events, terminals, claims, runs, access, props,
                new RunCoordinatorMetrics(new SimpleMeterRegistry()), "test-owner", Clock.systemUTC());
        ClaimedRun claim = new ClaimedRun(runId, 1, "fence-1");
        RunExecution execution = new RunExecution(claim, RunExecution.Mode.DISPATCH, deps, ignored -> {});

        assertThatThrownBy(() -> execution.consume(request))
                .isInstanceOf(BrainCallException.class)
                .extracting(ex -> ((BrainCallException) ex).kind())
                .isEqualTo(BrainFailureKind.STREAM_ENDED_WITHOUT_TERMINAL);

        // The queued activity.canceled MUST have been persisted BEFORE STREAM_ENDED_WITHOUT_TERMINAL was thrown.
        verify(events).appendActivity(activityCanceled);
    }

    @Test
    void stopSignalCleanlyEndsMaterializedStreamAsStopped() {
        UUID runId = UUID.randomUUID();
        BrainRunClient brain = mock(BrainRunClient.class);
        RunEventStore events = mock(RunEventStore.class);
        InternalRunRequest request = mock(InternalRunRequest.class);
        when(brain.stream(request)).thenReturn(Flux.never());

        RunCoordinatorProperties props = new RunCoordinatorProperties(
                true, "test-owner", 1,
                new RunCoordinatorProperties.BrainCapacity(1, 1),
                Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(30),
                Duration.ofSeconds(10), Duration.ZERO,
                new RunCoordinatorProperties.Redelivery(1, 1, Duration.ofMillis(10), Duration.ofMillis(50)),
                new RunCoordinatorProperties.Recovery(Duration.ofSeconds(10), 1, 1),
                Duration.ZERO, Duration.ofSeconds(3));
        RunExecution.Dependencies deps = new RunExecution.Dependencies(
                brain, events, mock(RunTerminalService.class), mock(RunClaimStore.class),
                mock(AiRunRepository.class), mock(RunAssetAccessProvider.class), props,
                new RunCoordinatorMetrics(new SimpleMeterRegistry()), "test-owner", Clock.systemUTC());
        ClaimedRun claim = new ClaimedRun(runId, 1, "fence-1");
        RunExecution execution = new RunExecution(claim, RunExecution.Mode.DISPATCH, deps, ignored -> {});
        execution.stop(RunExecution.StopReason.SHUTDOWN);

        assertThat(execution.consume(request)).isEqualTo(RunExecution.Result.STOPPED);
    }
}
