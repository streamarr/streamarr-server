package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.sessionWithDurationBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.directPlayableProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.support.SessionAudioDeliveryTestSupport.renditionsOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.PlaybackDelivery;
import com.streamarr.server.services.streaming.events.CopiedVariantRanShortEvent;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.events.ShortCopyEndedNormallyEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Short Copy Listener Tests")
class ShortCopyListenerTest {

  private final AudioSessionRig rig = new AudioSessionRig();
  private final FakeSegmentStore segmentStore = rig.segmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private final ProducerLifecycleService lifecycle = rig.lifecycle();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final ShortCopyListener listener = new ShortCopyListener(lifecycle, events);
  private final PlaybackSessionService playback =
      playbackServiceBuilder(rig.streamingService()).build();

  @Test
  @DisplayName("Should publish one normal end when a short copy's completion is repeated")
  void shouldPublishOneNormalEndWhenAShortCopysCompletionIsRepeated() {
    var copy = started(defaultSessionBuilder().build());
    storeSegments(copy, 4);
    var completion = completionBuilderOf(copy).build();

    listener.onJobAttemptCompleted(completion);
    listener.onJobAttemptCompleted(completion);

    assertThat(events.getEventsOfType(ShortCopyEndedNormallyEvent.class))
        .containsExactly(new ShortCopyEndedNormallyEvent(copy.getRegistration()));
    assertThat(events.getEventsOfType(CopiedVariantRanShortEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end playback normally at the last stored segment's end when a completed copy stored too few segments")
  void shouldEndPlaybackNormallyAtTheLastStoredSegmentsEndWhenACompletedCopyStoredTooFewSegments() {
    var copy = started(defaultSessionBuilder().build());
    storeSegments(copy, 4);

    listener.onJobAttemptCompleted(completionBuilderOf(copy).build());

    assertThat(copy.getShortCopy()).contains(new ShortCopy(3, Duration.ofSeconds(24), true));
    assertThat(copy.getNormalEnd()).contains(Duration.ofSeconds(24));
    assertThat(events.getEventsOfType(CopiedVariantRanShortEvent.class)).isEmpty();
  }

  // The worker's report of the earlier start's job attempt arrives after the restart (ADR 0129).
  @Test
  @DisplayName(
      "Should leave the restarted copy as it is when a job attempt from before the restart reports"
          + " an early end")
  void shouldLeaveTheRestartedCopyAsItIsWhenAJobAttemptFromBeforeTheRestartReportsAnEarlyEnd() {
    var earlier = started(defaultSessionBuilder().build());
    var report =
        completionBuilderOf(earlier)
            .sourceEndedEarly(Optional.of(new SourceEndedEarly(3, List.of(1))))
            .build();
    rig.streamingService().endStreamSession(earlier.getRegistration());
    var restarted =
        started(
            defaultSessionBuilder()
                .registration(StreamSessionRegistration.forStartOf(earlier.getStreamSessionId()))
                .build());
    storeSegments(restarted, 4);

    listener.onJobAttemptCompleted(report);

    assertThat(restarted.getLastSegmentWithSourceMedia()).isEmpty();
    assertThat(restarted.getShortCopy()).isEmpty();
    assertThat(events.getEventsOfType(CopiedVariantRanShortEvent.class)).isEmpty();
    assertThat(events.getEventsOfType(ShortCopyEndedNormallyEvent.class)).isEmpty();
  }

  // ADR 0052: a short copy that a source stream outlasts is a format failure of the copy.
  @Test
  @DisplayName(
      "Should publish the failed copy when a source stream still has media after the copy's end")
  void shouldPublishTheFailedCopyWhenASourceStreamStillHasMediaAfterTheCopysEnd() {
    var copy = started(defaultSessionBuilder().mediaProbe(probeWithMediaAfter24Seconds()).build());
    storeSegments(copy, 4);
    var completion = completionBuilderOf(copy).build();

    listener.onJobAttemptCompleted(completion);

    assertThat(copy.getShortCopy()).contains(new ShortCopy(3, Duration.ofSeconds(24), false));
    assertThat(copy.getNormalEnd()).isEmpty();
    assertThat(events.getEventsOfType(CopiedVariantRanShortEvent.class))
        .containsExactly(
            CopiedVariantRanShortEvent.builder()
                .registration(completion.registration())
                .jobAttemptId(completion.jobAttemptId())
                .variantLabel(completion.variantLabel())
                .build());
  }

  // A stream whose header states no end time counts as ended by the probe alone, but the worker
  // read the source past the copy's end (ADR 0037, early ends).
  @Test
  @DisplayName(
      "Should publish the failed copy when the copy's report names a stream with media after its"
          + " last segment, although the probe stored no end time")
  void shouldPublishTheFailedCopyWhenTheCopysReportNamesAStreamWithMediaAfterItsLastSegment() {
    var copy = started(defaultSessionBuilder().mediaProbe(probeWithoutStreamEndTimes()).build());
    storeSegments(copy, 4);

    listener.onJobAttemptCompleted(
        completionBuilderOf(copy)
            .sourceEndedEarly(Optional.of(new SourceEndedEarly(3, List.of(1))))
            .build());

    assertThat(copy.getShortCopy()).contains(new ShortCopy(3, Duration.ofSeconds(24), false));
    assertThat(copy.getNormalEnd()).isEmpty();
    assertThat(events.getEventsOfType(CopiedVariantRanShortEvent.class)).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should end playback normally when the copy's report names no stream with media after its"
          + " last segment and the probe stored no end time")
  void shouldEndPlaybackNormallyWhenTheCopysReportNamesNoStreamWithMediaAfterItsLastSegment() {
    var copy = started(defaultSessionBuilder().mediaProbe(probeWithoutStreamEndTimes()).build());
    storeSegments(copy, 4);

    listener.onJobAttemptCompleted(
        completionBuilderOf(copy)
            .sourceEndedEarly(Optional.of(new SourceEndedEarly(3, List.of())))
            .build());

    assertThat(copy.getNormalEnd()).contains(Duration.ofSeconds(24));
    assertThat(events.getEventsOfType(CopiedVariantRanShortEvent.class)).isEmpty();
  }

  @Test
  @DisplayName("Should show no short copy when the completed copy stored every advertised segment")
  void shouldShowNoShortCopyWhenTheCompletedCopyStoredEveryAdvertisedSegment() {
    var copy = started(sessionWithDurationBuilder(12).build());
    storeSegments(copy, 2);

    listener.onJobAttemptCompleted(completionBuilderOf(copy).build());

    assertThat(copy.getShortCopy()).isEmpty();
  }

  @Test
  @DisplayName("Should show no short copy when a job attempt that a replacement left completes")
  void shouldShowNoShortCopyWhenAJobAttemptThatAReplacementLeftCompletes() {
    var copy = started(defaultSessionBuilder().build());
    storeSegments(copy, 4);

    listener.onJobAttemptCompleted(
        completionBuilderOf(copy).jobAttemptId(UUID.randomUUID()).build());

    assertThat(copy.getShortCopy()).isEmpty();
  }

  @Test
  @DisplayName("Should show no short copy when a completed copy stored no media segment")
  void shouldShowNoShortCopyWhenACompletedCopyStoredNoMediaSegment() {
    var copy = started(defaultSessionBuilder().build());

    listener.onJobAttemptCompleted(completionBuilderOf(copy).build());

    assertThat(copy.getShortCopy()).isEmpty();
  }

  // Padding an encode past a source that ends early stays with streamarr/streamarr-server#511.
  @Test
  @DisplayName("Should show no short copy when an encode completes short")
  void shouldShowNoShortCopyWhenAnEncodeCompletesShort() {
    var encode = started(defaultLadderSessionBuilder().build());
    var variant = encode.getVariants().getFirst().label();
    segmentStore.addSegment(
        encode.getRegistration(), variant + "/" + SegmentNames.mediaSegmentName(0), new byte[] {1});

    listener.onJobAttemptCompleted(
        JobAttemptCompletedEvent.builder()
            .registration(encode.getRegistration())
            .jobAttemptId(encode.getVariantHandle(variant).orElseThrow().attemptId())
            .variantLabel(variant)
            .build());

    assertThat(encode.getShortCopy()).isEmpty();
  }

  // Every job attempt reads the same source, so a later completion moves neither the copy's end
  // nor starts a second fallback.
  @Test
  @DisplayName("Should keep the first short copy when a later job attempt of the copy completes")
  void shouldKeepTheFirstShortCopyWhenALaterJobAttemptOfTheCopyCompletes() {
    var copy = started(defaultSessionBuilder().mediaProbe(probeWithMediaAfter24Seconds()).build());
    storeSegments(copy, 2);
    listener.onJobAttemptCompleted(completionBuilderOf(copy).build());
    var later = new TranscodeHandle(2L, UUID.randomUUID(), TranscodeStatus.ACTIVE, 0);
    copy.setHandle(later);
    storeSegments(copy, 3);

    listener.onJobAttemptCompleted(
        completionBuilderOf(copy).jobAttemptId(later.attemptId()).build());

    assertThat(copy.getShortCopy()).contains(new ShortCopy(1, Duration.ofSeconds(12), false));
    assertThat(events.getEventsOfType(CopiedVariantRanShortEvent.class)).hasSize(1);
  }

  // ADR 0052 counts every source stream. The third stream outlasts the copy by just over
  // one segment even though the video and default audio both end with it.
  @Test
  @DisplayName(
      "Should fall back to an encode when only the non-default audio track has media after the copy's end")
  void shouldFallBackToAnEncodeWhenOnlyTheNonDefaultAudioTrackHasMediaAfterTheCopysEnd() {
    var started = startCopy(fileWithSecondAudioTrackEndingAt(Duration.ofMillis(30_001)));

    var recovered = completeAfterFourSegments(started);

    assertThat(started.copy().getNormalEnd()).isEmpty();
    assertThat(recovered.decisions())
        .extracting(decision -> decision.video().delivery())
        .containsExactly(PlaybackDelivery.COPY, PlaybackDelivery.ENCODE);
  }

  @Test
  @DisplayName(
      "Should fall back to an encode when the audio ends before the copy's last segment ends and"
          + " the video runs past it")
  void shouldFallBackToAnEncodeWhenTheAudioEndsBeforeTheCopysEndAndTheVideoRunsPastIt() {
    var started =
        startCopy(
            sessionWith(
                    english("aac", STEREO)
                        .isDefault(true)
                        .endTime(Optional.of(Duration.ofSeconds(18))))
                .probe(directPlayableProbeBuilder().duration(Duration.ofSeconds(36)))
                .videoEnd(Optional.of(Duration.ofSeconds(36))));
    assertThat(renditionsOf(started.copy()).defaultTrackDecision().mode())
        .isEqualTo(AudioMode.TRANSCODE);

    var recovered = completeAfterFourSegments(started);

    assertThat(recovered.decisions())
        .extracting(decision -> decision.video().delivery())
        .containsExactly(PlaybackDelivery.COPY, PlaybackDelivery.ENCODE);
  }

  @Test
  @DisplayName(
      "Should end playback normally when every audio track, the default track or not, has ended by"
          + " the copy's end")
  void shouldEndPlaybackNormallyWhenEveryAudioTrackTheDefaultTrackOrNotHasEndedByTheCopysEnd() {
    var started = startCopy(fileWithSecondAudioTrackEndingAt(Duration.ofSeconds(24)));

    var ended = completeAfterFourSegments(started);

    assertThat(started.copy().getNormalEnd()).contains(Duration.ofSeconds(24));
    assertThat(events.getEventsOfType(CopiedVariantRanShortEvent.class)).isEmpty();
    assertThat(ended.formatAttemptCount()).isOne();
    assertThat(ended.decisions())
        .extracting(decision -> decision.video().delivery())
        .containsExactly(PlaybackDelivery.COPY);
  }

  @Test
  @DisplayName("Should show no short copy when the stream session ended before the completion")
  void shouldShowNoShortCopyWhenTheStreamSessionEndedBeforeTheCompletion() {
    var copy = started(defaultSessionBuilder().build());
    storeSegments(copy, 4);
    var completion = completionBuilderOf(copy).build();
    runtimeRegistry.remove(copy.getRegistration());

    listener.onJobAttemptCompleted(completion);

    assertThat(copy.getShortCopy()).isEmpty();
  }

  // An audio stream that ends just over one target segment duration after the fourth segment.
  private static MediaProbe probeWithMediaAfter24Seconds() {
    return defaultProbeBuilder()
        .streams(
            List.of(
                audioStreamBuilder("aac").endTime(Optional.of(Duration.ofMillis(30_001))).build()))
        .build();
  }

  // The header advertises a fifth segment but exceeds the video by less than one segment,
  // so HLS can copy the video. Encoding AC-3 to AAC keeps that fifth segment on the playlist.
  private static AudioSessionRig.SessionRequest.SessionRequestBuilder
      fileWithSecondAudioTrackEndingAt(Duration end) {
    var copyEnd = Optional.of(Duration.ofSeconds(24));
    return sessionWith(
            english("ac3", STEREO).isDefault(true).endTime(copyEnd),
            english("ac3", STEREO).endTime(Optional.of(end)))
        .probe(directPlayableProbeBuilder().duration(Duration.ofSeconds(29)))
        .videoEnd(copyEnd);
  }

  private record StartedCopy(StreamSession copy, PlaybackSessionRequest request) {}

  private StartedCopy startCopy(AudioSessionRig.SessionRequest.SessionRequestBuilder file) {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
    var request = file.declaration(declaring()).build();
    var command =
        startPlaybackBuilder()
            .mediaFileId(rig.storeFile(request))
            .capabilityDeclaration(request.declaration())
            .build();
    var initial = acceptedPlayback(playback.start(command));
    var copy = ((PlaybackFormatAttempt.Ready) initial.currentFormatAttempt()).session();
    assertThat(copy.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(renditionsOf(copy).defaultTrackStreamIndex()).isEqualTo(1);
    var playlists =
        new HlsPlaylistService(
            StreamingProperties.builder()
                .targetSegmentDuration(AudioSessionRig.SEGMENT_DURATION)
                .build(),
            UploadBudgetFixture.OFF);
    assertThat(playlists.generateMediaPlaylist(copy, StreamSession.defaultVariant(), "t"))
        .contains("segment4.m4s");
    return new StartedCopy(copy, playbackRequest(initial, command));
  }

  private PlaybackSessionSnapshot completeAfterFourSegments(StartedCopy started) {
    storeSegments(started.copy(), 4);
    listener.onJobAttemptCompleted(completionBuilderOf(started.copy()).build());
    events
        .getEventsOfType(CopiedVariantRanShortEvent.class)
        .forEach(playback::onCopiedVariantRanShort);
    return playback.access(started.request()).orElseThrow();
  }

  private static MediaProbe probeWithoutStreamEndTimes() {
    return defaultProbeBuilder()
        .streams(List.of(audioStreamBuilder("aac").endTime(Optional.empty()).build()))
        .build();
  }

  private StreamSession started(StreamSession session) {
    runtimeRegistry.register(session);
    return lifecycle.startListedVariant(session, firstListedVariant(session));
  }

  private void storeSegments(StreamSession session, int count) {
    for (var index = 0; index < count; index++) {
      segmentStore.addSegment(
          session.getRegistration(), SegmentNames.mediaSegmentName(index), new byte[] {1});
    }
  }

  // The completion of the default variant's current job attempt.
  private static JobAttemptCompletedEvent.JobAttemptCompletedEventBuilder completionBuilderOf(
      StreamSession session) {
    return JobAttemptCompletedEvent.builder()
        .registration(session.getRegistration())
        .jobAttemptId(session.getHandle().orElseThrow().attemptId())
        .variantLabel(StreamSession.defaultVariant());
  }
}
