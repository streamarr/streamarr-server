package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.dispatched;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.report;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.reportingSession;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.exceptions.ProbeContractViolationException;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.CancelProbeCommand;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeCancelReason;
import com.streamarr.transcode.v1.ProbeFailure;
import com.streamarr.transcode.v1.ProbeRequest;
import com.streamarr.transcode.v1.StartProbeCommand;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Worker Probe Dispatch Tests")
class WorkerProbeDispatchTest {

  // The registry visits workers in hash order: WORKER_ID hashes to 0 and this ID to 1.
  private static final UUID LATER_VISITED_WORKER = new UUID(0, 1);

  @ParameterizedTest(name = "explicit nil={0}")
  @ValueSource(booleans = {false, true})
  @DisplayName("Should refuse a probe when its attempt identifier is omitted or nil")
  void shouldRefuseProbeWhenItsAttemptIdentifierIsOmittedOrNil(boolean explicitNil)
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().clearProbeAttemptId();
    if (explicitNil) {
      request.setProbeAttemptId(toProto(new UUID(0, 0)));
    }

    var decoded = ProbeRequest.parseFrom(request.build().toByteArray());

    assertThat(sessions.dispatchProbe(decoded))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.INVALID_REQUEST));
    assertThat(runningProbes(sessions, 1)).isZero();
  }

  @Test
  @DisplayName(
      "Should complete another worker's probe and a replacement when the replaced session's"
          + " segment publication is held")
  void shouldCompleteAnotherWorkersProbeAndAReplacementWhenTheReplacedSessionsPublicationIsHeld()
      throws Exception {
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
    var sessions = listener.sessions();
    var oldRegistration = registration().build();
    var old = ReportingWorker.connect(listener, oldRegistration, new CapturingResponses());
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var secondRegistration = registration(UUID.randomUUID());
    secondRegistration.getCapabilitiesBuilder().addProbeVersions(1);
    var second =
        ReportingWorker.connect(listener, secondRegistration.build(), new CapturingResponses());
    var request = probe().build();
    var pending = dispatched(sessions.dispatchProbe(request));
    var result = invalidMediaReply(request);
    var report = ProbeAttemptReport.newBuilder().setResult(result).build();
    var publicationEntered = new CountDownLatch(1);
    var releasePublication = new CountDownLatch(1);
    var replacementAccepted = new CountDownLatch(1);
    var replacementResponses =
        new CapturingResponses(response -> {
          if (response.hasSessionAccepted()) {
            replacementAccepted.countDown();
          }
        });
    store.publishNextAs(() -> holdPublication(publicationEntered, releasePublication));
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var publishing =
          executor.submit(() -> old.upload(old.segmentOf(job, SegmentNames.mediaSegmentName(0))));
      try {
        assertThat(publicationEntered.await(5, TimeUnit.SECONDS)).isTrue();
        var replacing =
            executor.submit(
                () -> ReportingWorker.connect(listener, oldRegistration, replacementResponses));
        assertThat(replacementAccepted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(replacing.get(5, TimeUnit.SECONDS).isConnected())
            .as("The replacement must not wait for the old session's segment publication")
            .isTrue();
        var reporting = executor.submit(() -> second.report(request, report));
        assertThat(pending.get(1, TimeUnit.SECONDS).getResult())
            .as("The other worker's reply must complete its probe while the publication is held")
            .isEqualTo(result);
        reporting.get(1, TimeUnit.SECONDS);
        assertThat(publishing).as("The held segment publication must still be blocked").isNotDone();
      } finally {
        releasePublication.countDown();
      }

      assertThat(publishing.get(5, TimeUnit.SECONDS).isOk())
          .as("The released segment publication must succeed")
          .isTrue();
    }
  }

  @ParameterizedTest(name = "advertised version={0}, explicit zero={1}")
  @CsvSource({"0,false", "0,true", "1,false", "1,true"})
  @DisplayName("Should reject unversioned probes even when a worker advertises version zero")
  void shouldRejectUnversionedProbesEvenWhenWorkerAdvertisesVersionZero(
      int advertisedVersion, boolean explicitZero) throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(advertisedVersion);
    var responses = new CapturingResponses();
    ReportingWorker.connect(listener, registration.build(), responses);
    var request = probe().clearProbeVersion();
    if (explicitZero) {
      request.setProbeVersion(0);
    }

    var decodedRequest = ProbeRequest.parseFrom(request.build().toByteArray());
    var dispatched = sessions.dispatchProbe(decodedRequest);

    assertSoftly(softly -> {
      softly
          .assertThat(dispatched)
          .as("unversioned request must be rejected")
          .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.INVALID_REQUEST));
      softly
          .assertThat(
              responses.values.stream().filter(EstablishWorkerSessionResponse::hasStartProbe))
          .as("worker must not receive an unversioned start command")
          .isEmpty();
    });
  }

  @ParameterizedTest(name = "explicit zero={0}")
  @ValueSource(booleans = {false, true})
  @DisplayName("Should reject an unversioned reply when the pending probe requested version one")
  void shouldRejectUnversionedReplyWhenPendingProbeRequestedVersionOne(boolean explicitZero)
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().build();
    var pending = dispatched(sessions.dispatchProbe(request));
    var reply =
        ProbeAttemptResult.newBuilder()
            .setProbeAttemptId(request.getProbeAttemptId())
            .setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA);
    if (explicitZero) {
      reply.setProbeVersion(0);
    }

    var decoded = ProbeAttemptResult.parseFrom(reply.build().toByteArray());

    assertThat(
            report(
                    listener,
                    reportingSession(worker.workerSessionId(), registration.getWorker()),
                    decoded)
                .isAnswered())
        .isFalse();
    assertThatThrownBy(() -> pending.get(1, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(ProbeExecutionException.class);
    assertThat(runningProbes(sessions, 1)).isZero();
  }

  @Test
  @DisplayName("Should keep a worker available for transcodes when it advertises no probe support")
  void shouldKeepWorkerAvailableForTranscodesWhenItAdvertisesNoProbeSupport() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var responses = new CapturingResponses();
    ReportingWorker.connect(listener, registration().build(), responses);

    assertThat(sessions.dispatchProbe(probe().build()))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.NO_COMPATIBLE_WORKER));

    var job =
        VariantJob.newBuilder()
            .setJobAttemptId(toProto(UUID.randomUUID()))
            .setSource(source())
            .build();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    assertThat(responses.values)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(
            EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED,
            EstablishWorkerSessionResponse.CommandCase.START_VARIANT);
  }

  @Test
  @DisplayName("Should dispatch a probe when its version and source namespace are advertised")
  void shouldDispatchProbeWhenItsVersionAndSourceNamespaceAreAdvertised() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var responses = new CapturingResponses();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, registration.build(), responses);
    var request = probe().build();

    var attempt = dispatched(sessions.dispatchProbe(request));

    assertThat(attempt).isNotDone();
    assertThat(startCommands(responses))
        .containsExactly(
            StartProbeCommand.newBuilder()
                .setTarget(registration.getWorker())
                .setRequest(request)
                .build());
    assertThat(responses.errors).isEmpty();
  }

  @Test
  @DisplayName(
      "Should report a compatible probe worker when a connected worker advertises the version and"
          + " source namespace")
  void
      shouldReportACompatibleProbeWorkerWhenAConnectedWorkerAdvertisesTheVersionAndSourceNamespace() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());

    assertThat(sessions.hasProbeWorker(SOURCE_NAMESPACE_ID, 1)).isTrue();
  }

  @ParameterizedTest
  @EnumSource(Incompatibility.class)
  @DisplayName(
      "Should report no compatible probe worker when the connected worker lacks the version or"
          + " source namespace")
  void shouldReportNoCompatibleProbeWorkerWhenTheConnectedWorkerLacksTheVersionOrSourceNamespace(
      Incompatibility incompatibility) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());

    var compatible =
        switch (incompatibility) {
          case PROBE_VERSION -> sessions.hasProbeWorker(SOURCE_NAMESPACE_ID, 2);
          case SOURCE_NAMESPACE -> sessions.hasProbeWorker(UUID.randomUUID(), 1);
        };

    assertThat(compatible).isFalse();
  }

  @Test
  @DisplayName("Should report no compatible probe worker when no worker is connected")
  void shouldReportNoCompatibleProbeWorkerWhenNoWorkerIsConnected() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();

    assertThat(sessions.hasProbeWorker(SOURCE_NAMESPACE_ID, 1)).isFalse();
  }

  @ParameterizedTest
  @EnumSource(Incompatibility.class)
  @DisplayName(
      "Should refuse a probe as incompatible when the worker does not advertise its version or"
          + " source namespace")
  void shouldRefuseProbeAsIncompatibleWhenWorkerDoesNotAdvertiseItsVersionOrSourceNamespace(
      Incompatibility incompatibility) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var responses = new CapturingResponses();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, registration.build(), responses);

    var attempt = sessions.dispatchProbe(incompatibleProbe(incompatibility));

    assertThat(attempt).isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.NO_COMPATIBLE_WORKER));
    assertThat(startCommands(responses)).isEmpty();
    assertThat(responses.errors).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(Incompatibility.class)
  @DisplayName(
      "Should refuse a probe as incompatible, not busy, when a stream fills the incompatible"
          + " worker")
  void shouldRefuseProbeAsIncompatibleNotBusyWhenStreamFillsIncompatibleWorker(
      Incompatibility incompatibility) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    assertThat(sessions.dispatch(registered(stream()), Optional.empty())).isPresent();

    var attempt = sessions.dispatchProbe(incompatibleProbe(incompatibility));

    assertThat(attempt)
        .as("A worker that can never run the probe must not make it wait as busy")
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.NO_COMPATIBLE_WORKER));
  }

  @Test
  @DisplayName("Should refuse a probe as invalid when its source is missing")
  void shouldRefuseProbeAsInvalidWhenItsSourceIsMissing() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());

    assertThat(sessions.dispatchProbe(probe().clearSource().build()))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.INVALID_REQUEST));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("compatibleAndIncompatibleVisitingOrders")
  @DisplayName(
      "Should refuse a probe as busy when a probe fills the compatible worker and another worker"
          + " lacks the probe version")
  void shouldRefuseProbeAsBusyWhenProbeFillsCompatibleWorkerAndAnotherLacksProbeVersion(
      UUID compatibleWorker, UUID incompatibleWorker) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var compatible = registration(compatibleWorker);
    compatible.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, compatible.build(), new CapturingResponses());
    var incompatible =
        registration(incompatibleWorker)
            .setBackgroundProbeCapacity(2)
            .setKeyframePacketScanCapacity(1);
    incompatible.getCapabilitiesBuilder().addProbeVersions(2);
    ReportingWorker.connect(listener, incompatible.build(), new CapturingResponses());
    assertThat(sessions.dispatchProbe(probe().build()))
        .isInstanceOf(ProbeDispatch.Dispatched.class);

    var attempt = sessions.dispatchProbe(probe().build());

    assertThat(attempt).isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.WORKERS_BUSY));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("fullAndFreeVisitingOrders")
  @DisplayName(
      "Should dispatch a probe to a free compatible worker when a probe fills another compatible"
          + " worker")
  void shouldDispatchProbeToFreeCompatibleWorkerWhenProbeFillsAnotherCompatibleWorker(
      UUID fullWorker, UUID freeWorker) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    registerFullProbeWorker(listener, fullWorker);
    var freeResponses = new CapturingResponses();
    var free = registration(freeWorker);
    free.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, free.build(), freeResponses);
    var request = probe().build();

    var attempt = sessions.dispatchProbe(request);

    assertThat(attempt).isInstanceOf(ProbeDispatch.Dispatched.class);
    assertThat(startCommands(freeResponses))
        .extracting(StartProbeCommand::getRequest)
        .containsExactly(request);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unreachableAndFullVisitingOrders")
  @DisplayName(
      "Should refuse a probe as unreachable when one compatible worker cannot receive it and a"
          + " probe fills the other")
  void shouldRefuseProbeAsUnreachableWhenOneCompatibleWorkerCannotReceiveItAndProbeFillsOther(
      UUID unreachableWorker, UUID fullWorker) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    registerFullProbeWorker(listener, fullWorker);
    registerProbeWorker(listener, unreachableWorker, rejectingStartProbes());

    var attempt = sessions.dispatchProbe(probe().build());

    assertThat(attempt)
        .as("Busy capacity must not hide a compatible worker that failed to receive the probe")
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.WORKER_UNREACHABLE));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unreachableAndFreeVisitingOrders")
  @DisplayName(
      "Should dispatch a probe to a free compatible worker when another compatible worker cannot"
          + " receive it")
  void shouldDispatchProbeToFreeCompatibleWorkerWhenAnotherCompatibleWorkerCannotReceiveIt(
      UUID unreachableWorker, UUID freeWorker) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    registerProbeWorker(listener, unreachableWorker, rejectingStartProbes());
    var freeResponses = new CapturingResponses();
    registerProbeWorker(listener, freeWorker, freeResponses);
    var request = probe().build();

    var attempt = sessions.dispatchProbe(request);

    assertThat(attempt).isInstanceOf(ProbeDispatch.Dispatched.class);
    assertThat(startCommands(freeResponses))
        .extracting(StartProbeCommand::getRequest)
        .containsExactly(request);
  }

  static Stream<Arguments> unreachableAndFullVisitingOrders() {
    return Stream.of(
        arguments(named("unreachable worker visited first", WORKER_ID), LATER_VISITED_WORKER),
        arguments(named("full worker visited first", LATER_VISITED_WORKER), WORKER_ID));
  }

  static Stream<Arguments> unreachableAndFreeVisitingOrders() {
    return Stream.of(
        arguments(named("unreachable worker visited first", WORKER_ID), LATER_VISITED_WORKER),
        arguments(named("free worker visited first", LATER_VISITED_WORKER), WORKER_ID));
  }

  static Stream<Arguments> compatibleAndIncompatibleVisitingOrders() {
    return Stream.of(
        arguments(named("compatible worker visited first", WORKER_ID), LATER_VISITED_WORKER),
        arguments(named("incompatible worker visited first", LATER_VISITED_WORKER), WORKER_ID));
  }

  static Stream<Arguments> fullAndFreeVisitingOrders() {
    return Stream.of(
        arguments(named("full worker visited first", WORKER_ID), LATER_VISITED_WORKER),
        arguments(named("free worker visited first", LATER_VISITED_WORKER), WORKER_ID));
  }

  @Test
  @DisplayName(
      "Should complete a probe and release its probe capacity when the current session returns the"
          + " requested version")
  void shouldCompleteProbeAndReleaseItsProbeCapacityWhenCurrentSessionReturnsRequestedVersion()
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(2);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().setProbeVersion(2).build();
    var attempt = dispatched(sessions.dispatchProbe(request));
    var result =
        ProbeAttemptResult.newBuilder()
            .setProbeAttemptId(request.getProbeAttemptId())
            .setProbeVersion(2)
            .setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA)
            .build();

    assertThat(
            report(
                    listener,
                    reportingSession(worker.workerSessionId(), registration.getWorker()),
                    result)
                .isAnswered())
        .isTrue();

    assertThat(attempt.get(1, TimeUnit.SECONDS).getResult()).isEqualTo(result);
    assertThat(runningProbes(sessions, 2)).isZero();
    assertThat(sessions.dispatchProbe(probe().setProbeVersion(2).build()))
        .isInstanceOf(ProbeDispatch.Dispatched.class);
  }

  @ParameterizedTest
  @CsvSource(
      value = {
        "2|1|Worker probe reply version mismatch: expected 2, received 1",
        "-1|1|Worker probe reply version mismatch: expected 4294967295, received 1",
        "2|-1|Worker probe reply version mismatch: expected 2, received 4294967295"
      },
      delimiter = '|')
  @DisplayName(
      "Should fail the pending probe as misconfigured without accepting data when its reply has"
          + " another version")
  void shouldFailPendingProbeAsMisconfiguredWithoutAcceptingDataWhenItsReplyHasAnotherVersion(
      int requestedVersion, int reportedVersion, String diagnostic) throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(requestedVersion);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().setProbeVersion(requestedVersion).build();
    var attempt = dispatched(sessions.dispatchProbe(request));
    var result =
        ProbeAttemptResult.newBuilder()
            .setProbeAttemptId(request.getProbeAttemptId())
            .setProbeVersion(reportedVersion)
            .setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA)
            .build();

    assertThat(
            report(
                    listener,
                    reportingSession(worker.workerSessionId(), registration.getWorker()),
                    result)
                .isAnswered())
        .isFalse();

    assertThatThrownBy(() -> attempt.get(1, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasRootCauseMessage(diagnostic)
        .cause()
        .isNotInstanceOf(ProbeContractViolationException.class)
        .isInstanceOfSatisfying(
            ProbeExecutionException.class,
            failure -> assertThat(failure.reason()).isEqualTo(ItemFailureReason.MISCONFIGURED));
    assertThat(runningProbes(sessions, requestedVersion)).isZero();
  }

  @Test
  @DisplayName("Should fail a pending probe for retry when its worker session disconnects")
  void shouldFailPendingProbeForRetryWhenItsWorkerSessionDisconnects() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().build();
    var attempt = dispatched(sessions.dispatchProbe(request));

    worker.disconnect();

    assertThatThrownBy(() -> attempt.get(1, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(ProbeExecutionException.class);
  }

  @Test
  @DisplayName(
      "Should refuse a probe as having no connected worker when the only worker disconnects")
  void shouldRefuseProbeAsHavingNoConnectedWorkerWhenTheOnlyWorkerDisconnects() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());

    worker.disconnect();

    assertThat(sessions.dispatchProbe(probe().build()))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.NO_CONNECTED_WORKER));
  }

  @Test
  @DisplayName("Should dispatch the same attempt again when its disconnected worker reconnects")
  void shouldDispatchSameAttemptAgainWhenItsDisconnectedWorkerReconnects() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().build();
    dispatched(sessions.dispatchProbe(request));
    worker.disconnect();

    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());

    assertThat(sessions.dispatchProbe(request)).isInstanceOf(ProbeDispatch.Dispatched.class);
  }

  @Test
  @DisplayName(
      "Should retain probe capacity until the worker acknowledges termination when a"
          + " probe is cancelled")
  void shouldRetainProbeCapacityUntilTheWorkerAcknowledgesTerminationWhenAProbeIsCancelled()
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var responses = new CapturingResponses();
    var worker = ReportingWorker.connect(listener, registration.build(), responses);
    var request = probe().build();
    var attempt = dispatched(sessions.dispatchProbe(request));

    assertThat(attempt.cancel(true)).isTrue();

    var expected =
        CancelProbeCommand.newBuilder()
            .setTarget(registration.getWorker())
            .setProbeAttemptId(request.getProbeAttemptId())
            .setReason(ProbeCancelReason.PROBE_CANCEL_REASON_OTHER)
            .build();
    assertThat(responses.values.getLast().getCancelProbe()).isEqualTo(expected);
    assertThat(runningProbes(sessions, 1)).isEqualTo(1);
    assertThat(sessions.dispatchProbe(probe().build()))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.WORKERS_BUSY));

    worker.endWithoutReport(request);

    assertThat(attempt).isCancelled();
    assertThat(runningProbes(sessions, 1)).isZero();
  }

  @Test
  @DisplayName(
      "Should fail a disconnected probe without waiting when a segment publication is"
          + " in progress")
  void shouldFailADisconnectedProbeWithoutWaitingWhenASegmentPublicationIsInProgress()
      throws Exception {
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
    var sessions = listener.sessions();
    var registration = registration().setAvailableSlots(2);
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var attempt = dispatched(sessions.dispatchProbe(probe().build()));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    store.publishNextAs(() -> holdPublication(entered, release));

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var publishing =
          executor.submit(
              () -> worker.upload(worker.segmentOf(job, SegmentNames.mediaSegmentName(0))));
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        executor.submit(worker::disconnect).get(5, TimeUnit.SECONDS);

        assertThatThrownBy(() -> attempt.get(1, TimeUnit.SECONDS))
            .isInstanceOf(ExecutionException.class)
            .hasCauseInstanceOf(ProbeExecutionException.class);
      } finally {
        release.countDown();
      }

      assertThat(publishing.get(5, TimeUnit.SECONDS).isOk()).isTrue();
    }
  }

  @Test
  @DisplayName("Should send one cancel when publication is blocked and the worker ends later")
  void shouldSendOneCancelWhenPublicationIsBlockedAndWorkerEndsLater() throws Exception {
    var store = new ScriptedSegmentStore();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
    var sessions = listener.sessions();
    var registration = registration().setAvailableSlots(2);
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var responses = new CapturingResponses();
    var worker = ReportingWorker.connect(listener, registration.build(), responses);
    var request = probe().build();
    var attempt = dispatched(sessions.dispatchProbe(request));
    var job = variantJob();
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    store.publishNextAs(() -> holdPublication(entered, release));

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var publishing =
          executor.submit(
              () -> worker.upload(worker.segmentOf(job, SegmentNames.mediaSegmentName(0))));
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var canceling = executor.submit(() -> attempt.cancel(true));
        assertThat(canceling.get(3, TimeUnit.SECONDS)).isTrue();
        assertThat(responses.values.getLast().getCancelProbe().getProbeAttemptId())
            .isEqualTo(request.getProbeAttemptId());

        executor.submit(() -> worker.endWithoutReport(request)).get(5, TimeUnit.SECONDS);

        assertThat(runningProbes(sessions, 1)).isZero();
        assertThat(publishing).isNotDone();
      } finally {
        release.countDown();
      }

      assertThat(publishing.get(5, TimeUnit.SECONDS).isOk()).isTrue();
    }

    assertThat(responses.values)
        .filteredOn(EstablishWorkerSessionResponse::hasCancelProbe)
        .hasSize(1);
    assertThat(attempt).isCancelled();
    assertThat(responses.errors).isEmpty();
    assertThat(runningProbes(sessions, 1)).isZero();
  }

  @Test
  @DisplayName("Should remove the registered worker and its meters when cancellation times out")
  void shouldRemoveRegisteredWorkerAndItsMetersWhenCancellationTimesOut() {
    var meters = new SimpleMeterRegistry();
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().meterRegistry(meters));
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var responses = new CapturingResponses();
    var worker = ReportingWorker.connect(listener, registration.build(), responses);
    var attempt = dispatched(sessions.dispatchProbe(probe().build()));

    assertThat(worker.workerSessionId()).isNotEqualTo(worker.workerId());
    assertThat(meters.find("streamarr.streaming.playback_slots").gauge()).isNotNull();
    assertThat(attempt.cancel(true)).isTrue();

    assertThat(worker.sessionEnd())
        .succeedsWithin(Duration.ofSeconds(10))
        .extracting(Status::getCode)
        .isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    assertThat(sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID)).isFalse();
    assertThat(meters.find("streamarr.streaming.playback_slots").gauge()).isNull();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(WhileWriting.class)
  @DisplayName(
      "Should discard a waiting cancel when the probe ends or grace expires before the write")
  void shouldDiscardWaitingCancelWhenProbeEndsOrGraceExpiresBeforeWrite(WhileWriting outcome)
      throws Exception {
    var listener =
        InProcessListener.serving(
            InProcessListener.defaultSessions()
                .configuration(
                    WorkerSessionServerConfiguration.builder()
                        .probeCancellationTimeout(
                            outcome == WhileWriting.TIMEOUT
                                ? Duration.ofMillis(500)
                                : Duration.ofSeconds(10))
                        .build()));
    var sessions = listener.sessions();
    var entered = new CountDownLatch(1);
    var release = new CompletableFuture<Void>();
    var responses =
        new CapturingResponses(response -> {
          if (response.hasStartVariant()) {
            entered.countDown();
            release.orTimeout(15, TimeUnit.SECONDS).join();
          }
        });
    var registration = registration().setBackgroundProbeCapacity(2);
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), responses);
    var target = worker.executionTarget();
    var request = probe().build();
    var attempt = dispatched(sessions.dispatchProbe(request));
    var cancel = new FutureTask<>(() -> attempt.cancel(true));
    // Eviction removes the connection, then fails this probe; the session's end waits behind the
    // parked write.
    var witness =
        outcome == WhileWriting.TIMEOUT
            ? Optional.of(dispatched(sessions.dispatchProbe(probe().build())))
            : Optional.<Future<ProbeAttemptReport>>empty();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var writing =
          executor.submit(
              () -> sessions.dispatchTo(target, registered(variantJob()), Optional.empty()));
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        LiveWorkerConnectionRegistryFixture.startBlocked(cancel);
        assertThat(attempt).isCancelled();

        var settled =
            switch (outcome) {
              case ENDED -> {
                assertThat(
                        executor.submit(() -> runningProbes(sessions, 1)).get(3, TimeUnit.SECONDS))
                    .isOne();
                worker.endWithoutReport(request);
                yield runningProbes(sessions, 1) == 0;
              }
              case REPORTED ->
                  report(
                          listener,
                          reportingSession(worker.workerSessionId(), registration.getWorker()),
                          invalidMediaReply(request))
                      .isAnswered();
              case TIMEOUT -> {
                assertThat(witness.orElseThrow())
                    .failsWithin(Duration.ofSeconds(5))
                    .withThrowableOfType(ExecutionException.class)
                    .withCauseInstanceOf(ProbeExecutionException.class);
                yield !sessions.hasConnectedWorker(SOURCE_NAMESPACE_ID);
              }
            };
        assertThat(settled).isTrue();
        assertThat(writing).isNotDone();
        assertThat(cancel).isNotDone();
      } finally {
        release.complete(null);
      }

      writing.get(5, TimeUnit.SECONDS);
      assertThat(cancel.get(5, TimeUnit.SECONDS)).isTrue();
    }

    assertThat(responses.values)
        .anyMatch(EstablishWorkerSessionResponse::hasStartVariant)
        .noneMatch(EstablishWorkerSessionResponse::hasCancelProbe);
    assertThat(runningProbes(sessions, 1)).isZero();
    if (outcome == WhileWriting.TIMEOUT) {
      assertThat(worker.sessionEnd())
          .succeedsWithin(Duration.ofSeconds(5))
          .extracting(Status::getCode)
          .isEqualTo(Status.Code.DEADLINE_EXCEEDED);
      registerProbeWorker(listener, WORKER_ID, new CapturingResponses());
    }

    assertThat(sessions.dispatchProbe(probe().build()))
        .isInstanceOf(ProbeDispatch.Dispatched.class);
  }

  private enum WhileWriting {
    ENDED,
    REPORTED,
    TIMEOUT
  }

  @Test
  @DisplayName(
      "Should preserve the original pending probe when the same attempt is dispatched again")
  void shouldPreserveOriginalPendingProbeWhenSameAttemptIsDispatchedAgain() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration =
        registration().setBackgroundProbeCapacity(2).setKeyframePacketScanCapacity(1);
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var responses = new CapturingResponses();
    var worker = ReportingWorker.connect(listener, registration.build(), responses);
    var request = probe().build();
    var original = dispatched(sessions.dispatchProbe(request));

    assertThat(sessions.dispatchProbe(request))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.ATTEMPT_IN_PROGRESS));

    var reply =
        ProbeAttemptResult.newBuilder()
            .setProbeAttemptId(request.getProbeAttemptId())
            .setProbeVersion(1)
            .setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA)
            .build();
    assertThat(
            report(
                    listener,
                    reportingSession(worker.workerSessionId(), registration.getWorker()),
                    reply)
                .isAnswered())
        .isTrue();
    assertThat(original.get(1, TimeUnit.SECONDS).getResult()).isEqualTo(reply);
    assertThat(responses.values.stream().filter(EstablishWorkerSessionResponse::hasStartProbe))
        .hasSize(1);
    assertThat(runningProbes(sessions, 1)).isZero();
  }

  private static SegmentPublication holdPublication(
      CountDownLatch entered, CountDownLatch release) {
    entered.countDown();
    try {
      assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
      return SegmentPublication.PUBLISHED;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  @DisplayName(
      "Should start an attempt only once when the same probe is dispatched to eligible workers")
  void shouldStartAttemptOnlyOnceWhenSameProbeIsDispatchedToEligibleWorkers(int workerCount) {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var responses = new CapturingResponses();
    for (var workerIndex = 0; workerIndex < workerCount; workerIndex++) {
      var workerId = UUID.randomUUID();
      var registration =
          registration().setBackgroundProbeCapacity(2).setKeyframePacketScanCapacity(1);
      registration.getWorkerBuilder().setWorkerId(toProto(workerId));
      registration.getCapabilitiesBuilder().addProbeVersions(1);
      ReportingWorker.connect(listener, registration.build(), responses);
    }

    var request = probe().build();
    var original = dispatched(sessions.dispatchProbe(request));

    var duplicate = sessions.dispatchProbe(request);

    assertThat(
            responses.values.stream()
                .filter(EstablishWorkerSessionResponse::hasStartProbe)
                .map(EstablishWorkerSessionResponse::getStartProbe))
        .as(
            "one start command across %s eligible worker(s) for attempt %s",
            workerCount, request.getProbeAttemptId())
        .hasSize(1);
    assertThat(duplicate).isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.ATTEMPT_IN_PROGRESS));
    assertThat(original).isNotDone();
    assertThat(runningProbes(sessions, 1)).isEqualTo(1);
  }

  @ParameterizedTest
  @EnumSource(ReplyMismatch.class)
  @DisplayName(
      "Should retain the pending probe when a reply belongs to another worker session or attempt")
  void shouldRetainPendingProbeWhenReplyBelongsToAnotherWorkerSessionOrAttempt(
      ReplyMismatch mismatch) throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().build();
    var pending = dispatched(sessions.dispatchProbe(request));
    var reply = invalidMediaReply(request);
    var session = reportingSession(worker.workerSessionId(), registration.getWorker());

    var accepted =
        switch (mismatch) {
          case WORKER ->
              report(
                  listener,
                  reportingSession(
                      worker.workerSessionId(), registration(UUID.randomUUID()).getWorker()),
                  reply);
          case SESSION ->
              report(
                  listener, reportingSession(UUID.randomUUID(), registration.getWorker()), reply);
          case ATTEMPT ->
              report(
                  listener,
                  session,
                  reply.toBuilder().setProbeAttemptId(toProto(UUID.randomUUID())).build());
        };

    assertThat(accepted.isAnswered()).isFalse();
    assertThat(pending).isNotDone();
    assertThat(runningProbes(sessions, 1)).isEqualTo(1);
    assertThat(report(listener, session, reply).isAnswered()).isTrue();
    assertThat(pending.get(1, TimeUnit.SECONDS).getResult()).isEqualTo(reply);
  }

  @Test
  @DisplayName("Should reject a repeated reply when its probe already completed")
  void shouldRejectRepeatedReplyWhenItsProbeAlreadyCompleted() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().build();
    dispatched(sessions.dispatchProbe(request));
    var reply = invalidMediaReply(request);
    var session = reportingSession(worker.workerSessionId(), registration.getWorker());
    assertThat(report(listener, session, reply).isAnswered()).isTrue();

    assertThat(report(listener, session, reply).isAnswered()).isFalse();
  }

  @Test
  @DisplayName(
      "Should decline a probe dispatch when its connection disappears during the command send")
  void shouldDeclineProbeDispatchWhenItsConnectionDisappearsDuringCommandSend() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var entered = new CountDownLatch(1);
    var release = new Semaphore(0);
    var responses =
        new CapturingResponses(response -> {
          if (response.hasStartProbe()) {
            entered.countDown();
            release.acquireUninterruptibly();
          }
        });
    var worker = ReportingWorker.connect(listener, registration.build(), responses);
    var request = probe().build();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var dispatch = executor.submit(() -> sessions.dispatchProbe(request));
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        worker.disconnect();
      } finally {
        release.release();
      }

      assertThat(dispatch.get(5, TimeUnit.SECONDS))
          .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.WORKER_UNREACHABLE));
    }

    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    assertThat(sessions.dispatchProbe(request)).isInstanceOf(ProbeDispatch.Dispatched.class);
  }

  @Test
  @DisplayName(
      "Should reserve an attempt across workers until termination is acknowledged"
          + " when its probe is cancelled")
  void shouldReserveAnAttemptAcrossWorkersUntilTerminationIsAcknowledgedWhenItsProbeIsCancelled()
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().build();
    var attempt = dispatched(sessions.dispatchProbe(request));
    var otherWorker = UUID.randomUUID();
    registration.getWorkerBuilder().setWorkerId(toProto(otherWorker));
    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());

    assertThat(attempt.cancel(true)).isTrue();

    assertThat(sessions.dispatchProbe(request))
        .as("A free worker must not start an attempt another worker is still cancelling")
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.ATTEMPT_IN_PROGRESS));
    worker.endWithoutReport(request);
    assertThat(sessions.dispatchProbe(request)).isInstanceOf(ProbeDispatch.Dispatched.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  @DisplayName("Should release an attempt reservation when the worker replies with any version")
  void shouldReleaseAttemptReservationWhenWorkerRepliesWithAnyVersion(int replyVersion)
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var worker = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().build();
    assertThat(sessions.dispatchProbe(request)).isInstanceOf(ProbeDispatch.Dispatched.class);
    var reply =
        ProbeAttemptResult.newBuilder()
            .setProbeAttemptId(request.getProbeAttemptId())
            .setProbeVersion(replyVersion)
            .setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA)
            .build();

    assertThat(
            report(
                    listener,
                    reportingSession(worker.workerSessionId(), registration.getWorker()),
                    reply)
                .isAnswered())
        .isEqualTo(replyVersion == 1);

    assertThat(sessions.dispatchProbe(request)).isInstanceOf(ProbeDispatch.Dispatched.class);
  }

  @Test
  @DisplayName("Should release an attempt reservation when its first delivery fails")
  void shouldReleaseAttemptReservationWhenItsFirstDeliveryFails() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var failNextDelivery = new AtomicBoolean(true);
    var responses =
        new CapturingResponses(response -> {
          if (response.hasStartProbe() && failNextDelivery.getAndSet(false)) {
            throw new IllegalStateException("Simulated command delivery failure");
          }
        });
    ReportingWorker.connect(listener, registration.build(), responses);
    var request = probe().build();

    assertThat(sessions.dispatchProbe(request))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.WORKER_UNREACHABLE));

    assertThat(sessions.dispatchProbe(request)).isInstanceOf(ProbeDispatch.Dispatched.class);
  }

  private WorkerRegistration.Builder registration() {
    return WorkerRegistration.newBuilder()
        .setWorker(
            WorkerIdentity.newBuilder()
                .setWorkerId(toProto(WORKER_ID))
                .setBootId(toProto(UUID.randomUUID())))
        .setCapabilities(
            WorkerCapabilities.newBuilder().addSourceNamespaceIds(toProto(SOURCE_NAMESPACE_ID)))
        .setAvailableSlots(1)
        .setBackgroundProbeCapacity(1)
        .setKeyframePacketScanCapacity(1);
  }

  @Test
  @DisplayName("Should fail an abandoned probe when its worker reconnects")
  void shouldFailAbandonedProbeWhenItsWorkerReconnects() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var abandoned = dispatched(sessions.dispatchProbe(probe().build()));

    ReportingWorker.connect(listener, registration.build(), new CapturingResponses());

    assertThatThrownBy(() -> abandoned.get(1, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(ProbeExecutionException.class);
  }

  @Test
  @DisplayName("Should ignore a reply from the old session when its worker reconnects")
  void shouldIgnoreReplyFromOldSessionWhenItsWorkerReconnects() throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var old = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var request = probe().build();
    dispatched(sessions.dispatchProbe(request));
    var replacing =
        ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var replacement = dispatched(sessions.dispatchProbe(request));
    var reply = invalidMediaReply(request);

    assertThat(
            report(
                    listener,
                    reportingSession(old.workerSessionId(), registration.getWorker()),
                    reply)
                .isAnswered())
        .isFalse();

    assertThat(replacement).isNotDone();
    assertThat(
            report(
                    listener,
                    reportingSession(replacing.workerSessionId(), registration.getWorker()),
                    reply)
                .isAnswered())
        .isTrue();
    assertThat(replacement.get(1, TimeUnit.SECONDS).getResult()).isEqualTo(reply);
  }

  private WorkerRegistration.Builder registration(UUID workerId) {
    var registration = registration();
    registration.getWorkerBuilder().setWorkerId(toProto(workerId));
    return registration;
  }

  private ReportingWorker registerProbeWorker(
      InProcessListener listener, UUID workerId, CapturingResponses responses) {
    var registration = registration(workerId);
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    return ReportingWorker.connect(listener, registration.build(), responses);
  }

  // The worker registers alone, so the probe that fills its only unit of probe capacity reaches it
  // whatever order the registry visits workers in later.
  private void registerFullProbeWorker(InProcessListener listener, UUID workerId) {
    registerProbeWorker(listener, workerId, new CapturingResponses());
    assertThat(listener.sessions().dispatchProbe(probe().build()))
        .isInstanceOf(ProbeDispatch.Dispatched.class);
  }

  private static int runningProbes(WorkerSessions sessions, int probeVersion) {
    return sessions.probeCapacity(SOURCE_NAMESPACE_ID, probeVersion).runningProbes();
  }

  private static CapturingResponses rejectingStartProbes() {
    return new CapturingResponses(response -> {
      if (response.hasStartProbe()) {
        throw new IllegalStateException("Simulated command delivery failure");
      }
    });
  }

  private VariantJob stream() {
    return VariantJob.newBuilder()
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setSource(source())
        .build();
  }

  // A job whose worker can upload its segments: the upload names its stream, job and variant.
  private VariantJob variantJob() {
    return stream().toBuilder()
        .setStreamSessionId(toProto(UUID.randomUUID()))
        .setJobId(toProto(UUID.randomUUID()))
        .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
        .build();
  }

  private ProbeRequest.Builder probe() {
    return ProbeRequest.newBuilder()
        .setProbeAttemptId(toProto(UUID.randomUUID()))
        .setProbeVersion(1)
        .setSource(source());
  }

  @Test
  @DisplayName(
      "Should refuse a probe attempt still pending on the replaced session until the drain releases"
          + " it when its worker reconnects")
  void shouldRefuseAStillPendingProbeAttemptUntilTheDrainReleasesItWhenItsWorkerReconnects()
      throws Exception {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration().setBackgroundProbeCapacity(2);
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var old = ReportingWorker.connect(listener, registration.build(), new CapturingResponses());
    var requests = List.of(probe().build(), probe().build());
    var oldResults =
        requests.stream().map(request -> dispatched(sessions.dispatchProbe(request))).toList();
    var firstEnded = new CompletableFuture<ProbeRequest>();
    var drainRelease = new CountDownLatch(1);
    for (var request : requests) {
      var call = old.openReportCall();
      call.sendMetadata(old.metadata(request).setReportLengthBytes(1));
      // The replacing registration ends the call while it drains, and the first end holds it.
      call.answer()
          .whenComplete((_, _) -> {
            if (firstEnded.complete(request)) {
              awaitRelease(drainRelease);
            }
          });
    }

    var responses = new CapturingResponses();
    ReportingWorker replacement;
    try (var replacing =
        BoundedTask.start(
            () -> ReportingWorker.connect(listener, registration.build(), responses))) {
      try {
        var pending = stillPending(requests, firstEnded.get(5, TimeUnit.SECONDS));
        assertThat(oldResults.get(requests.indexOf(pending))).isNotDone();
        try (var duplicate = BoundedTask.start(() -> sessions.dispatchProbe(pending))) {
          assertThat(duplicate.await(Duration.ofSeconds(5)))
              .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.ATTEMPT_IN_PROGRESS));
        }
      } finally {
        drainRelease.countDown();
      }

      replacement = replacing.await(Duration.ofSeconds(5));
    }

    var pending = stillPending(requests, firstEnded.join());
    assertThat(oldResults)
        .allSatisfy(result ->
            assertThat(result)
                .failsWithin(Duration.ofSeconds(5))
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(ProbeExecutionException.class));
    var restarted = dispatched(sessions.dispatchProbe(pending));
    assertThat(startCommands(responses))
        .extracting(StartProbeCommand::getRequest)
        .containsExactly(pending);
    var reply = invalidMediaReply(pending);
    assertThat(
            report(
                    listener,
                    reportingSession(replacement.workerSessionId(), registration.getWorker()),
                    reply)
                .isAnswered())
        .isTrue();
    assertThat(restarted.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(reply);
  }

  private static ProbeRequest stillPending(List<ProbeRequest> requests, ProbeRequest ended) {
    return requests.stream().filter(request -> request != ended).findFirst().orElseThrow();
  }

  private static void awaitRelease(CountDownLatch release) {
    try {
      assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  @DisplayName("Should release probe capacity when sending its start command fails")
  void shouldReleaseProbeCapacityWhenSendingItsStartCommandFails() {
    var listener = InProcessListener.withDefaults();
    var sessions = listener.sessions();
    var registration = registration();
    registration.getCapabilitiesBuilder().addProbeVersions(1);
    var responses =
        new CapturingResponses(response -> {
          if (response.hasStartProbe()) {
            throw new IllegalStateException("Simulated command delivery failure");
          }
        });
    ReportingWorker.connect(listener, registration.build(), responses);

    assertThat(sessions.dispatchProbe(probe().build()))
        .isEqualTo(new ProbeDispatch.Refused(ProbeRefusal.WORKER_UNREACHABLE));

    assertThat(runningProbes(sessions, 1)).isZero();
    assertThat(responses.values)
        .extracting(EstablishWorkerSessionResponse::getCommandCase)
        .containsExactly(EstablishWorkerSessionResponse.CommandCase.SESSION_ACCEPTED);
  }

  private MediaSourceRef source() {
    return MediaSourceRef.newBuilder()
        .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
        .setRelativeKey("movie.mkv")
        .build();
  }

  private ProbeRequest incompatibleProbe(Incompatibility incompatibility) {
    return switch (incompatibility) {
      case PROBE_VERSION -> probe().setProbeVersion(2).build();
      case SOURCE_NAMESPACE ->
          probe()
              .setSource(source().toBuilder().setSourceNamespaceId(toProto(UUID.randomUUID())))
              .build();
    };
  }

  private static ProbeAttemptResult invalidMediaReply(ProbeRequest request) {
    return ProbeAttemptResult.newBuilder()
        .setProbeAttemptId(request.getProbeAttemptId())
        .setProbeVersion(request.getProbeVersion())
        .setFailure(ProbeFailure.PROBE_FAILURE_INVALID_MEDIA)
        .build();
  }

  private static List<StartProbeCommand> startCommands(CapturingResponses responses) {
    return responses.values.stream()
        .filter(EstablishWorkerSessionResponse::hasStartProbe)
        .map(EstablishWorkerSessionResponse::getStartProbe)
        .toList();
  }

  private enum Incompatibility {
    PROBE_VERSION,
    SOURCE_NAMESPACE
  }

  private enum ReplyMismatch {
    WORKER,
    SESSION,
    ATTEMPT
  }

  private static final class CapturingResponses
      implements StreamObserver<EstablishWorkerSessionResponse> {
    private final List<EstablishWorkerSessionResponse> values = new CopyOnWriteArrayList<>();
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private final Consumer<EstablishWorkerSessionResponse> beforeCapture;

    private CapturingResponses() {
      this(_ -> {});
    }

    private CapturingResponses(Consumer<EstablishWorkerSessionResponse> beforeCapture) {
      this.beforeCapture = beforeCapture;
    }

    @Override
    public void onNext(EstablishWorkerSessionResponse response) {
      beforeCapture.accept(response);
      values.add(response);
    }

    @Override
    public void onError(Throwable error) {
      errors.add(error);
    }

    @Override
    public void onCompleted() {
      // No asynchronous work is needed by the recording observer.
    }
  }
}
