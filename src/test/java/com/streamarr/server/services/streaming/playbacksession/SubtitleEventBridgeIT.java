package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.subtitle.v1.SubtitleEvent;
import com.streamarr.subtitle.v1.SubtitleExtractionFinished;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("IntegrationTest")
@DisplayName("Subtitle Event Bridge Integration Tests")
class SubtitleEventBridgeIT {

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
  private final BlockingQueue<UUID> toldPlaybackSessions = new LinkedBlockingQueue<>();
  // The checks run inline, so the announcer tells the playback sessions in message order.
  private final SubtitleExtractionAnnouncer announcer =
      SubtitleExtractionAnnouncer.builder()
          .playbackSessions(playback)
          .replacementTracks(
              new ReplacementSubtitleTracks(
                  (mediaFile, _) -> storedFor(mediaFile.getId()), mediaFiles))
          .eventPublisher(event -> {
            if (event instanceof PlaybackSubtitleExtractionFinishedEvent(var told, _)) {
              toldPlaybackSessions.add(told);
            }
          })
          .containedFailures(new ContainedFailureMetrics(new SimpleMeterRegistry()))
          .checkExecutor(Runnable::run)
          .build();
  private final ServerInstance serverInstance = new ServerInstance();
  private NatsMessaging nats;
  private SubtitleEventBridge bridge;
  private Connection otherProcess;

  @BeforeEach
  void connectServerInstance() {
    streams.shapeSessionsByCommand((command, session) -> {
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
    var probed = playbackStartedBeforeItsExtraction();
    NatsTraffic.publishUntil(
        otherProcess,
        SUBTITLE_EVENTS,
        extractionFinished(UUID.randomUUID(), probed.mediaFileId()).toByteArray(),
        () -> toldPlaybackSessions.contains(probed.playbackSessionId()));
    toldPlaybackSessions.clear();
  }

  @AfterEach
  void disconnectServerInstance() throws InterruptedException {
    nats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName(
      "Should leave the playback session untold when its extraction's message is this instance's"
          + " own")
  void shouldLeaveThePlaybackSessionUntoldWhenItsExtractionsMessageIsThisInstancesOwn()
      throws InterruptedException {
    var own = playbackStartedBeforeItsExtraction();
    var later = playbackStartedBeforeItsExtraction();
    var published = NatsTraffic.listen(otherProcess, SUBTITLE_EVENTS, SubtitleEvent.parser());
    bridge.onSubtitleExtractionFinished(new SubtitleExtractionFinishedEvent(own.mediaFileId()));
    // NATS sends this instance its own message before the other process's later one.
    published.through(extractionFinished(serverInstance.id(), own.mediaFileId()));

    otherProcess.publish(
        SUBTITLE_EVENTS, extractionFinished(UUID.randomUUID(), later.mediaFileId()).toByteArray());

    assertThat(toldThrough(later.playbackSessionId())).containsExactly(later.playbackSessionId());
  }

  @Test
  @DisplayName(
      "Should tell only the next extraction's playback session when another instance publishes a"
          + " kind of event this instance does not know before it")
  void shouldTellOnlyTheNextExtractionsPlaybackSessionWhenAnUnknownKindOfEventComesBeforeIt()
      throws InterruptedException {
    var unknownKind = playbackStartedBeforeItsExtraction();
    var known = playbackStartedBeforeItsExtraction();
    var otherInstanceId = UUID.randomUUID();

    otherProcess.publish(
        SUBTITLE_EVENTS,
        SubtitleEvent.newBuilder()
            .setServerInstanceId(otherInstanceId.toString())
            .setUnknownFields(
                NatsTraffic.newerKindCarrying(
                    extractionFinished(otherInstanceId, unknownKind.mediaFileId())
                        .getSubtitleExtractionFinished()))
            .build()
            .toByteArray());
    otherProcess.publish(
        SUBTITLE_EVENTS, extractionFinished(otherInstanceId, known.mediaFileId()).toByteArray());

    assertThat(toldThrough(known.playbackSessionId())).containsExactly(known.playbackSessionId());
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

  private List<UUID> toldThrough(UUID expected) throws InterruptedException {
    var told = new ArrayList<UUID>();
    var deadline = System.nanoTime() + NatsTraffic.BOUND.toNanos();
    while (told.isEmpty() || !told.getLast().equals(expected)) {
      var next = toldPlaybackSessions.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      assertThat(next).as("%s told within %s", expected, NatsTraffic.BOUND).isNotNull();
      told.add(next);
    }

    return told;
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
