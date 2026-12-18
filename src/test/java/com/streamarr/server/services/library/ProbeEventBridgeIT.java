package com.streamarr.server.services.library;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.UnknownFieldSet;
import com.streamarr.probe.v1.ProbeAttemptEnded;
import com.streamarr.probe.v1.ProbeEvent;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("Probe Event Bridge Integration Tests")
class ProbeEventBridgeIT {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final Duration CONNECT_BOUND = Duration.ofSeconds(30);
  private static final String PROBE_EVENTS = "streamarr.probe.events";

  private final ServerInstance serverInstance = new ServerInstance();
  private final ProbeAttemptEnds attemptEnds = new ProbeAttemptEnds(new SimpleMeterRegistry());
  private NatsMessaging nats;
  private ProbeEventBridge bridge;
  private Connection otherProcess;
  private Subscription published;

  @BeforeEach
  void connectServerInstance() throws InterruptedException {
    var server = NatsServerContainer.shared();
    nats = new NatsMessaging(new NatsProperties(server.url()));
    bridge =
        ProbeEventBridge.builder()
            .nats(nats)
            .serverInstance(serverInstance)
            .attemptEnds(attemptEnds)
            .build();
    nats.start();
    otherProcess = server.connect();
    published = otherProcess.subscribe(PROBE_EVENTS);
    awaitReceiving();
  }

  @AfterEach
  void disconnectServerInstance() throws InterruptedException {
    nats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName("Should publish the media file when a probe attempt ends on this server instance")
  void shouldPublishTheMediaFileWhenAProbeAttemptEndsOnThisServerInstance()
      throws InterruptedException {
    var mediaFileId = UUID.randomUUID();

    bridge.onExecutionComplete(completed(MediaProbeTask.NAME, mediaFileId));

    assertThat(nextPublishedByThisInstance())
        .isEqualTo(attemptEnded(serverInstance.id(), mediaFileId));
  }

  @Test
  @DisplayName("Should publish nothing when the execution of another task completes")
  void shouldPublishNothingWhenTheExecutionOfAnotherTaskCompletes() throws InterruptedException {
    var probedFileId = UUID.randomUUID();

    bridge.onExecutionComplete(completed("keyframe-packet-scan", UUID.randomUUID()));
    bridge.onExecutionComplete(completed(MediaProbeTask.NAME, probedFileId));

    assertThat(nextPublishedByThisInstance())
        .isEqualTo(attemptEnded(serverInstance.id(), probedFileId));
  }

  @Test
  @DisplayName(
      "Should end the waits for a media file's probe when its attempt ends on another instance")
  void shouldEndTheWaitsForAMediaFilesProbeWhenItsAttemptEndsOnAnotherInstance()
      throws InterruptedException {
    var mediaFileId = UUID.randomUUID();
    try (var end = attemptEnds.next(mediaFileId)) {

      otherProcess.publish(
          PROBE_EVENTS, attemptEnded(UUID.randomUUID(), mediaFileId).toByteArray());

      assertThat(end.await(BOUND)).isTrue();
    }
  }

  @Test
  @DisplayName("Should keep waiting when the message of an ended attempt is this instance's own")
  void shouldKeepWaitingWhenTheMessageOfAnEndedAttemptIsThisInstancesOwn()
      throws InterruptedException {
    var ownFileId = UUID.randomUUID();
    var laterFileId = UUID.randomUUID();
    try (var ownEnd = attemptEnds.next(ownFileId);
        var laterEnd = attemptEnds.next(laterFileId)) {

      otherProcess.publish(
          PROBE_EVENTS, attemptEnded(serverInstance.id(), ownFileId).toByteArray());
      otherProcess.publish(
          PROBE_EVENTS, attemptEnded(UUID.randomUUID(), laterFileId).toByteArray());

      assertThat(laterEnd.await(BOUND)).isTrue();
      assertThat(ownEnd.await(Duration.ZERO)).isFalse();
    }
  }

  @Test
  @DisplayName(
      "Should skip the event and keep receiving when another instance publishes a kind of event"
          + " this instance does not know")
  void shouldSkipTheEventAndKeepReceivingWhenAnotherInstancePublishesAnUnknownKindOfEvent()
      throws InterruptedException {
    var mediaFileId = UUID.randomUUID();
    var newerKind =
        UnknownFieldSet.newBuilder()
            .addField(
                99,
                UnknownFieldSet.Field.newBuilder()
                    .addLengthDelimited(ByteString.copyFromUtf8(mediaFileId.toString()))
                    .build())
            .build();
    try (var end = attemptEnds.next(mediaFileId)) {

      otherProcess.publish(
          PROBE_EVENTS,
          ProbeEvent.newBuilder()
              .setServerInstanceId(UUID.randomUUID().toString())
              .setUnknownFields(newerKind)
              .build()
              .toByteArray());
      otherProcess.publish(
          PROBE_EVENTS, attemptEnded(UUID.randomUUID(), mediaFileId).toByteArray());

      assertThat(end.await(BOUND)).isTrue();
    }
  }

  // The client connects and subscribes on threads of its own, so the test publishes until an end
  // arrives.
  private void awaitReceiving() throws InterruptedException {
    var probedFileId = UUID.randomUUID();
    var probe = attemptEnded(UUID.randomUUID(), probedFileId).toByteArray();
    try (var end = attemptEnds.next(probedFileId)) {
      await()
          .atMost(CONNECT_BOUND)
          .until(
              () -> {
                otherProcess.publish(PROBE_EVENTS, probe);
                return end.await(Duration.ZERO);
              });
    }
  }

  private ProbeEvent nextPublishedByThisInstance() throws InterruptedException {
    for (var message = published.nextMessage(BOUND);
        message != null;
        message = published.nextMessage(BOUND)) {
      var event = parse(message.getData());
      if (serverInstance.isSelf(event.getServerInstanceId())) {
        return event;
      }
    }

    throw new AssertionError("This instance published no probe event within " + BOUND);
  }

  private static ProbeEvent parse(byte[] data) {
    try {
      return ProbeEvent.parseFrom(data);
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A probe event that does not parse", e);
    }
  }

  private static ProbeEvent attemptEnded(UUID serverInstanceId, UUID mediaFileId) {
    return ProbeEvent.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setProbeAttemptEnded(ProbeAttemptEnded.newBuilder().setMediaFileId(mediaFileId.toString()))
        .build();
  }

  private static ExecutionComplete completed(String taskName, UUID mediaFileId) {
    var execution =
        new Execution(
            Instant.EPOCH, new TaskInstance<>(taskName, mediaFileId.toString(), (Void) null));
    return ExecutionComplete.success(execution, Instant.EPOCH, Instant.EPOCH);
  }
}
