package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.UnknownFieldSet;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.subtitle.v1.SubtitleEvent;
import com.streamarr.subtitle.v1.SubtitleExtractionFinished;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("Subtitle Event Bridge Integration Tests")
class SubtitleEventBridgeIT {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final Duration CONNECT_BOUND = Duration.ofSeconds(30);
  private static final String SUBTITLE_EVENTS = "streamarr.subtitle.events";
  private static final SubtitleRendition ENGLISH =
      SubtitleRendition.builder()
          .trackNumber(0)
          .name(new RenditionName("English", Set.of()))
          .languageTag(Optional.empty())
          .build();

  private final Map<UUID, StreamSessionSubtitles> storedExtractions = new ConcurrentHashMap<>();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final PlaybackSessionService playback = playbackServiceBuilder(streams).build();
  private final CapturingEventPublisher notices = new CapturingEventPublisher();
  private final SubtitleExtractionAnnouncer announcer =
      SubtitleExtractionAnnouncer.builder()
          .playbackSessions(playback)
          .replacementTracks(
              new ReplacementSubtitleTracks(
                  (mediaFile, _) -> storedFor(mediaFile.getId()), mediaFiles))
          .eventPublisher(notices)
          .containedFailures(new ContainedFailureMetrics(new SimpleMeterRegistry()))
          .checkExecutor(Runnable::run)
          .build();
  private final ServerInstance serverInstance = new ServerInstance();
  private NatsMessaging nats;
  private SubtitleEventBridge bridge;
  private Connection otherProcess;
  private Subscription published;

  @BeforeEach
  void connectServerInstance() {
    streams.shapeSessionsByCommand(
        (command, session) -> {
          var mediaFile = buildMatchedMediaFile(UUID.randomUUID());
          mediaFile.setId(command.mediaFileId());
          mediaFiles.save(mediaFile);
          return session.subtitles(storedFor(command.mediaFileId()));
        });
    var server = NatsServerContainer.shared();
    nats = new NatsMessaging(new NatsProperties(server.url()));
    bridge =
        SubtitleEventBridge.builder()
            .nats(nats)
            .serverInstance(serverInstance)
            .announcer(announcer)
            .build();
    nats.start();
    otherProcess = server.connect();
    published = otherProcess.subscribe(SUBTITLE_EVENTS);
    awaitReceiving();
  }

  @AfterEach
  void disconnectServerInstance() throws InterruptedException {
    nats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName(
      "Should publish the media file when its subtitle extraction finishes on this server instance")
  void shouldPublishTheMediaFileWhenItsSubtitleExtractionFinishesOnThisServerInstance()
      throws InterruptedException {
    var mediaFileId = UUID.randomUUID();

    bridge.onSubtitleExtractionFinished(new SubtitleExtractionFinishedEvent(mediaFileId));

    assertThat(nextPublishedByThisInstance())
        .isEqualTo(extractionFinished(serverInstance.id(), mediaFileId));
  }

  @Test
  @DisplayName(
      "Should tell the playback session when its media file's extraction finishes on another"
          + " server instance")
  void shouldTellThePlaybackSessionWhenItsMediaFilesExtractionFinishesOnAnotherServerInstance() {
    var started = playbackStartedBeforeItsExtraction();

    otherProcess.publish(
        SUBTITLE_EVENTS,
        extractionFinished(UUID.randomUUID(), started.mediaFileId()).toByteArray());

    await()
        .atMost(BOUND)
        .untilAsserted(
            () -> assertThat(toldPlaybackSessions()).contains(started.playbackSessionId()));
  }

  @Test
  @DisplayName(
      "Should leave the playback session untold when the finished extraction's message is this"
          + " instance's own")
  void shouldLeaveThePlaybackSessionUntoldWhenTheFinishedExtractionsMessageIsThisInstancesOwn() {
    var own = playbackStartedBeforeItsExtraction();
    var later = playbackStartedBeforeItsExtraction();

    otherProcess.publish(
        SUBTITLE_EVENTS, extractionFinished(serverInstance.id(), own.mediaFileId()).toByteArray());
    otherProcess.publish(
        SUBTITLE_EVENTS, extractionFinished(UUID.randomUUID(), later.mediaFileId()).toByteArray());

    await()
        .atMost(BOUND)
        .untilAsserted(
            () -> assertThat(toldPlaybackSessions()).contains(later.playbackSessionId()));
    assertThat(toldPlaybackSessions()).doesNotContain(own.playbackSessionId());
  }

  @Test
  @DisplayName(
      "Should skip the event and keep receiving when another instance publishes a kind of event"
          + " this instance does not know")
  void shouldSkipTheEventAndKeepReceivingWhenAnotherInstancePublishesAnUnknownKindOfEvent() {
    var started = playbackStartedBeforeItsExtraction();
    var newerKind =
        UnknownFieldSet.newBuilder()
            .addField(
                99,
                UnknownFieldSet.Field.newBuilder()
                    .addLengthDelimited(ByteString.copyFromUtf8(started.mediaFileId().toString()))
                    .build())
            .build();

    otherProcess.publish(
        SUBTITLE_EVENTS,
        SubtitleEvent.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setUnknownFields(newerKind)
            .build()
            .toByteArray());
    otherProcess.publish(
        SUBTITLE_EVENTS,
        extractionFinished(UUID.randomUUID(), started.mediaFileId()).toByteArray());

    await()
        .atMost(BOUND)
        .untilAsserted(
            () -> assertThat(toldPlaybackSessions()).containsOnlyOnce(started.playbackSessionId()));
  }

  // The client connects and subscribes on threads of its own, so the test publishes until a
  // playback session is told.
  private void awaitReceiving() {
    var probed = playbackStartedBeforeItsExtraction();
    var probe = extractionFinished(UUID.randomUUID(), probed.mediaFileId()).toByteArray();
    await()
        .atMost(CONNECT_BOUND)
        .until(
            () -> {
              otherProcess.publish(SUBTITLE_EVENTS, probe);
              return toldPlaybackSessions().contains(probed.playbackSessionId());
            });
  }

  private StartedPlayback playbackStartedBeforeItsExtraction() {
    var command = startPlaybackBuilder().build();
    var started = acceptedPlayback(playback.start(command));
    storedExtractions.put(
        command.mediaFileId(), StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH)));
    return new StartedPlayback(started.playbackSessionId(), command.mediaFileId());
  }

  private StreamSessionSubtitles storedFor(UUID mediaFileId) {
    return storedExtractions.getOrDefault(mediaFileId, StreamSessionSubtitles.none());
  }

  private List<UUID> toldPlaybackSessions() {
    return notices.getEventsOfType(PlaybackSubtitleExtractionFinishedEvent.class).stream()
        .map(PlaybackSubtitleExtractionFinishedEvent::playbackSessionId)
        .toList();
  }

  private SubtitleEvent nextPublishedByThisInstance() throws InterruptedException {
    for (var message = published.nextMessage(BOUND);
        message != null;
        message = published.nextMessage(BOUND)) {
      var event = parse(message.getData());
      if (serverInstance.isSelf(event.getServerInstanceId())) {
        return event;
      }
    }

    throw new AssertionError("This instance published no subtitle event within " + BOUND);
  }

  private static SubtitleEvent parse(byte[] data) {
    try {
      return SubtitleEvent.parseFrom(data);
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A subtitle event that does not parse", e);
    }
  }

  private static SubtitleEvent extractionFinished(UUID serverInstanceId, UUID mediaFileId) {
    return SubtitleEvent.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setSubtitleExtractionFinished(
            SubtitleExtractionFinished.newBuilder().setMediaFileId(mediaFileId.toString()))
        .build();
  }

  private record StartedPlayback(UUID playbackSessionId, UUID mediaFileId) {}
}
