package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
import com.streamarr.transcode.v1.SubtitleExtractionTrack;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Subtitle extraction attempts")
class SubtitleExtractionAttemptsTest {

  private static final UUID WORKER_SESSION_ID = UUID.randomUUID();
  // The attempts visit worker sessions in hash order: this ID hashes to 0 and the next one to 1.
  private static final UUID FIRST_VISITED_SESSION = new UUID(0, 0);
  private static final UUID LATER_VISITED_SESSION = new UUID(0, 1);
  private static final Duration NO_TIMEOUT_IN_THE_TEST = Duration.ofHours(1);

  private final List<EstablishWorkerSessionResponse> commands = new CopyOnWriteArrayList<>();
  private final SubtitleExtractionAttempts attempts =
      new SubtitleExtractionAttempts(NO_TIMEOUT_IN_THE_TEST);

  @Test
  @DisplayName(
      "Should keep the attempt running when its worker session ends an attempt that it does not"
          + " run")
  void shouldKeepTheAttemptRunningWhenItsWorkerSessionEndsAnAttemptThatItDoesNotRun() {
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    attempts.start(request(UUID.randomUUID()).build()).orElseThrow();

    assertThat(attempts.endWithoutReport(WORKER_SESSION_ID, UUID.randomUUID())).isFalse();
    assertThat(currentCapacity())
        .isEqualTo(SubtitleExtractionCapacity.builder().waitedAttempts(1).build());
  }

  @Test
  @DisplayName("Should keep the attempt running when another worker session ends it")
  void shouldKeepTheAttemptRunningWhenAnotherWorkerSessionEndsIt() {
    var attemptId = UUID.randomUUID();
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    attempts.start(request(attemptId).build()).orElseThrow();

    assertThat(attempts.endWithoutReport(UUID.randomUUID(), attemptId)).isFalse();
    assertThat(currentCapacity())
        .isEqualTo(SubtitleExtractionCapacity.builder().waitedAttempts(1).build());
  }

  @Test
  @DisplayName("Should send no second start command when an attempt with the same id still runs")
  void shouldSendNoSecondStartCommandWhenAnAttemptWithTheSameIdStillRuns() {
    var request = request(UUID.randomUUID()).build();
    attempts.connect(WORKER_SESSION_ID, registration(2), commands::add);
    attempts.start(request).orElseThrow();

    assertThat(attempts.start(request)).isEmpty();
    assertThat(commands).hasSize(1);
    assertThat(currentCapacity())
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).waitedAttempts(1).build());
  }

  @Test
  @DisplayName(
      "Should start no attempt when no worker session runs the attempt's subtitle extraction"
          + " version")
  void shouldStartNoAttemptWhenNoWorkerSessionRunsTheAttemptsSubtitleExtractionVersion() {
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);

    var started =
        attempts.start(
            request(UUID.randomUUID())
                .setSubtitleExtractionVersion(SubtitleExtractionVersion.CURRENT + 1)
                .build());

    assertThat(started).isEmpty();
    assertThat(commands).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start no attempt when no worker session holds the attempt's source namespace")
  void shouldStartNoAttemptWhenNoWorkerSessionHoldsTheAttemptsSourceNamespace() {
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);

    var started =
        attempts.start(
            request(UUID.randomUUID())
                .setSource(source().setSourceNamespaceId(toProto(UUID.randomUUID())))
                .build());

    assertThat(started).isEmpty();
    assertThat(commands).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave every running attempt untaken and free its units when its worker session ends")
  void shouldLeaveEveryRunningAttemptUntakenAndFreeItsUnitsWhenItsWorkerSessionEnds()
      throws Exception {
    var attemptId = UUID.randomUUID();
    attempts.connect(WORKER_SESSION_ID, registration(1), commands::add);
    var running = attempts.start(request(attemptId).build()).orElseThrow();

    attempts.disconnect(WORKER_SESSION_ID);

    assertThat(running.awaitEnd()).isEmpty();
    assertThat(currentCapacity()).isEqualTo(SubtitleExtractionCapacity.NONE);
    assertThat(attempts.endWithoutReport(WORKER_SESSION_ID, attemptId)).isFalse();
  }

  @Test
  @DisplayName(
      "Should keep the unit of a timed-out attempt taken without counting the attempt as waited")
  void shouldKeepTheUnitOfATimedOutAttemptTakenWithoutCountingTheAttemptAsWaited()
      throws Exception {
    var timingOut = new SubtitleExtractionAttempts(Duration.ofNanos(1));
    timingOut.connect(WORKER_SESSION_ID, registration(2), commands::add);
    var running = timingOut.start(request(UUID.randomUUID()).build()).orElseThrow();

    assertThat(running.awaitEnd()).contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
    assertThat(timingOut.capacity(SOURCE_NAMESPACE_ID, SubtitleExtractionVersion.CURRENT))
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).build());
  }

  @Test
  @DisplayName(
      "Should send the attempt to the next worker session and free the unit when one session"
          + " cannot receive the start command")
  void shouldSendTheAttemptToTheNextWorkerSessionAndFreeTheUnitWhenOneCannotReceiveTheStart() {
    attempts.connect(FIRST_VISITED_SESSION, registration(1), _ -> false);
    attempts.connect(LATER_VISITED_SESSION, registration(1), commands::add);

    assertThat(attempts.start(request(UUID.randomUUID()).build())).isPresent();
    assertThat(commands).hasSize(1);
    assertThat(currentCapacity())
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).waitedAttempts(1).build());
  }

  @Test
  @DisplayName(
      "Should leave the attempt untaken and free the unit when the worker's control stream is"
          + " gone before its disconnect")
  void shouldLeaveTheAttemptUntakenAndFreeTheUnitWhenTheControlStreamIsGoneBeforeItsDisconnect() {
    var registry =
        LiveWorkerConnectionRegistryFixture.registryWith(
            WorkerSessionServerConfiguration.builder()
                .subtitleExtractionTimeout(Duration.ofNanos(1))
                .build());
    var registration = registration(1);
    registry.register(
        fromProto(registration.getWorker().getWorkerId()), registration, goneControlStream());

    assertThat(registry.subtitleExtractions().start(request(UUID.randomUUID()).build())).isEmpty();
    assertThat(
            registry
                .subtitleExtractions()
                .capacity(SOURCE_NAMESPACE_ID, SubtitleExtractionVersion.CURRENT))
        .isEqualTo(SubtitleExtractionCapacity.builder().freeUnits(1).build());
  }

  private SubtitleExtractionCapacity currentCapacity() {
    return attempts.capacity(SOURCE_NAMESPACE_ID, SubtitleExtractionVersion.CURRENT);
  }

  private static WorkerRegistration registration(int subtitleExtractionCapacity) {
    return WorkerRegistration.newBuilder()
        .setWorker(
            WorkerIdentity.newBuilder()
                .setWorkerId(toProto(UUID.randomUUID()))
                .setBootId(toProto(UUID.randomUUID())))
        .setSubtitleExtractionCapacity(subtitleExtractionCapacity)
        .setCapabilities(
            WorkerCapabilities.newBuilder()
                .addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID))
                .addSubtitleExtractionVersions(SubtitleExtractionVersion.CURRENT))
        .build();
  }

  // A worker call that died, before the registry processes its disconnect: every send fails.
  private static StreamObserver<EstablishWorkerSessionResponse> goneControlStream() {
    return new StreamObserver<>() {
      @Override
      public void onNext(EstablishWorkerSessionResponse response) {
        if (!response.hasSessionAccepted()) {
          throw Status.CANCELLED.withDescription("call already cancelled").asRuntimeException();
        }
      }

      @Override
      public void onError(Throwable error) {
        // The call is gone, so nothing reaches the worker.
      }

      @Override
      public void onCompleted() {
        // The call is gone, so nothing reaches the worker.
      }
    };
  }

  private static SubtitleExtractionRequest.Builder request(UUID attemptId) {
    return SubtitleExtractionRequest.newBuilder()
        .setSubtitleExtractionAttemptId(toProto(attemptId))
        .setSubtitleExtractionVersion(SubtitleExtractionVersion.CURRENT)
        .setSource(source())
        .addTracks(SubtitleExtractionTrack.newBuilder().setStreamIndex(2));
  }

  private static MediaSourceRef.Builder source() {
    return MediaSourceRef.newBuilder()
        .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
        .setRelativeKey("film.mkv");
  }
}
