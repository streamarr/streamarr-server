package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.withActiveVariantHandles;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.JobAttemptPurpose;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.ViewerPosition;
import com.streamarr.server.domain.streaming.ViewerStatus;
import com.streamarr.server.domain.streaming.ViewerStatusSource;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.local.InMemoryStreamSessionRegistry;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Viewer Status Publisher Tests")
class ViewerStatusPublisherTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final InMemoryStreamSessionRegistry streamSessions = new InMemoryStreamSessionRegistry();
  private final RecordingWorker worker = new RecordingWorker();
  private final AtomicReference<VariantSwitchState> selected = new AtomicReference<>();
  private final AtomicReference<Runnable> afterNextRead = new AtomicReference<>();
  private final ViewerStatusPublisher publisher =
      ViewerStatusPublisher.builder()
          .jobAttemptControl(worker)
          .runtimeRegistry(streamSessions)
          .clock(new MutableClock())
          .selection(_ -> readSelection())
          .build();

  @Test
  @DisplayName(
      "Should call the variant needed last when the player returns to it while the server calls it"
          + " left")
  void shouldCallTheVariantNeededLastWhenThePlayerReturnsWhileTheServerCallsItLeft()
      throws Exception {
    var session = withActiveVariantHandles(defaultLadderSessionBuilder().build());
    streamSessions.register(session);
    var registration = session.getRegistration();
    var playing480p = playing(requestOf(registration, "480p", 1));
    selected.set(playing480p);
    publisher.sendUpdates(registration);
    selected.set(playing480p.requested(requestOf(registration, "1080p", 2)));
    var back = new AtomicReference<BoundedTask<Void>>();
    worker.beforeNextUpdate(() ->
        afterNextRead.set(() -> {
          selected.set(playing480p.requested(requestOf(registration, "480p", 3)));
          back.set(finishedOrBlocked(BoundedTask.start(() -> publisher.sendUpdates(registration))));
        }));

    publisher.sendUpdates(registration);
    back.get().await(BOUND);

    assertThat(worker.viewerStatusesOf(session.getVariantHandle("480p").orElseThrow()))
        .extracting(ViewerStatus::purpose)
        .startsWith(JobAttemptPurpose.NEEDED_VARIANT, JobAttemptPurpose.LEFT_VARIANT)
        .endsWith(JobAttemptPurpose.NEEDED_VARIANT);
  }

  // The second report's own event is still on its way.
  @Test
  @DisplayName(
      "Should give the newest position when the viewer reports again while an earlier report waits"
          + " to be applied")
  void shouldGiveTheNewestPositionWhenTheViewerReportsAgainWhileAnEarlierReportWaits()
      throws Exception {
    var session = withActiveVariantHandles(defaultLadderSessionBuilder().build());
    streamSessions.register(session);
    var registration = session.getRegistration();
    selected.set(playing(requestOf(registration, "480p", 1)));
    streamSessions.updatePlaybackState(registration, 600, PlaybackState.PLAYING);
    var reporting = new AtomicReference<BoundedTask<Void>>();
    afterNextRead.set(() -> {
      reporting.set(
          finishedOrBlocked(BoundedTask.start(() -> publisher.viewerReported(registration))));
      streamSessions.updatePlaybackState(registration, 60, PlaybackState.PAUSED);
    });

    publisher.sendUpdates(registration);
    reporting.get().await(BOUND);
    publisher.sendUpdates(registration);

    assertThat(worker.viewerStatusesOf(session.getVariantHandle("480p").orElseThrow()).getLast())
        .extracting(ViewerStatus::viewerPosition)
        .isEqualTo(Optional.of(new ViewerPosition(Duration.ofSeconds(60), false)));
  }

  private Optional<VariantSwitchState> readSelection() {
    var read = selected.get();
    Optional.ofNullable(afterNextRead.getAndSet(null)).ifPresent(Runnable::run);
    return Optional.of(read);
  }

  private static BoundedTask<Void> finishedOrBlocked(BoundedTask<Void> task) {
    await().atMost(BOUND).until(() -> task.isDone() || task.isBlockedOnAMonitor());
    return task;
  }

  private static VariantSwitchState playing(SegmentRequest first) {
    return VariantSwitchState.firstRequest(first).delivered(first).orElseThrow();
  }

  private static SegmentRequest requestOf(
      StreamSessionRegistration registration, String variantLabel, long arrival) {
    return SegmentRequest.builder()
        .registration(registration)
        .variantLabel(variantLabel)
        .segmentName(variantLabel + "/segment1.m4s")
        .arrival(arrival)
        .build();
  }

  /** Asks for an update and sends it as one step, as the server does for each worker. */
  private static final class RecordingWorker extends FakeTranscodeExecutor {

    private record Received(UUID jobAttemptId, ViewerStatus viewerStatus) {}

    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final AtomicReference<Runnable> beforeNextUpdate = new AtomicReference<>();

    private void beforeNextUpdate(Runnable callback) {
      beforeNextUpdate.set(callback);
    }

    private List<ViewerStatus> viewerStatusesOf(TranscodeHandle handle) {
      return received.stream()
          .filter(each -> each.jobAttemptId().equals(handle.attemptId()))
          .map(Received::viewerStatus)
          .toList();
    }

    @Override
    public void sendViewerStatus(UUID jobAttemptId, ViewerStatusSource source) {
      Optional.ofNullable(beforeNextUpdate.getAndSet(null)).ifPresent(Runnable::run);
      synchronized (received) {
        source
            .takeUpdateFor(jobAttemptId)
            .ifPresent(viewerStatus -> received.add(new Received(jobAttemptId, viewerStatus)));
      }
    }
  }
}
