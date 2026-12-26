package com.streamarr.server.services.streaming.signed;

import static com.streamarr.server.fixtures.StreamSessionFixture.copyLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static com.streamarr.server.fixtures.VideoPlaybackFactsFixture.rangeWithoutEnhancement;
import static com.streamarr.server.fixtures.VideoPlaybackFactsFixture.sdrH264FactsBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.BurnedInSubtitle;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.EncodeCodecProfile;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.LowerVariantEncode;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.streaming.WrittenSamples;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.playbacksession.SignedChoice;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream session replay")
class StreamSessionReplayTest {

  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder().targetSegmentDuration(Duration.ofSeconds(6)).build();
  private static final UUID EXTRACTION_ATTEMPT_ID = UUID.randomUUID();
  private static final SourceFileSnapshot SOURCE_FILE =
      new SourceFileSnapshot(1000, Instant.parse("2026-01-01T00:00:00Z"));
  private static final SubtitleRendition ENGLISH =
      SubtitleRendition.builder()
          .trackNumber(1)
          .position(1)
          .name(new RenditionName("English", Set.of()))
          .languageTag(Optional.of("en"))
          .build();

  // A Matroska source with H.264 video, stereo AAC at stream 1 and 5.1 AAC at stream 2.
  private static final MediaProbe STORED_PROBE = storedProbe();

  @Test
  @DisplayName(
      "Should rebuild the audio renditions, burned-in track and lossless audio when the record"
          + " encodes them")
  void shouldRebuildTheAudioRenditionsBurnedInTrackAndLosslessAudioWhenTheRecordEncodesThem() {
    var session = encodedSession().build();

    var decision = replay(session, StreamSessionSubtitles.none()).getTranscodeDecision();

    var recorded = session.getTranscodeDecision();
    assertThat(decision.audioDecision()).isEqualTo(recorded.audioDecision());
    assertThat(decision.audioDelivery()).isEqualTo(recorded.audioDelivery());
    assertThat(decision.audioStreamIndex()).isEqualTo(recorded.audioStreamIndex());
    assertThat(decision.burnedInSubtitle()).isEqualTo(recorded.burnedInSubtitle());
  }

  @ParameterizedTest
  @MethodSource("copiesBesideLowerVariants")
  @DisplayName(
      "Should rebuild the encode of the lower variants when the record lists them beside a copy")
  void shouldRebuildTheEncodeOfTheLowerVariantsWhenTheRecordListsThemBesideACopy(
      MediaProbe stored, LowerVariantEncode lowerVariants) {
    var session =
        copyLadderSessionBuilder()
            .mediaProbe(stored.withSessionAudioTrackAt(0))
            .transcodeDecision(
                remuxDecisionBuilder()
                    .videoCodecFamily(stored.videoCodec())
                    .videoSource(stored.videoPlaybackFacts())
                    .audioStreamIndex(OptionalInt.of(1))
                    .lowerVariantEncode(Optional.of(lowerVariants))
                    .build())
            .build();

    var rebuilt = replayed(session, storedSource(session).probe(stored)).orElseThrow();

    assertThat(rebuilt.getTranscodeDecision().lowerVariantEncode()).contains(lowerVariants);
    assertThat(rebuilt.decisionOf("720p")).isEqualTo(session.decisionOf("720p"));
  }

  static Stream<Arguments> copiesBesideLowerVariants() {
    var anyH264 = new LowerVariantEncode(EncodeCodecProfile.H264_HIGH, EncodeFormat.SDR_8_BIT);
    var softwareH264 =
        new LowerVariantEncode(EncodeCodecProfile.H264_HIGH, EncodeFormat.SDR_8_BIT, true);
    var pqH265 =
        new LowerVariantEncode(EncodeCodecProfile.HEVC_MAIN_10, EncodeFormat.hdr(VideoRange.PQ));
    return Stream.of(
        Arguments.of(STORED_PROBE, anyH264),
        Arguments.of(STORED_PROBE, softwareH264),
        Arguments.of(storedHdr10Probe(), pqH265));
  }

  @Test
  @DisplayName("Should keep the signed playback session ID when the record is replayed")
  void shouldKeepTheSignedPlaybackSessionIdWhenTheRecordIsReplayed() {
    var session = encodedSession().build();

    var rebuilt = replay(session, StreamSessionSubtitles.none());

    assertThat(rebuilt.getPlaybackSessionId()).isEqualTo(session.getPlaybackSessionId());
  }

  @Test
  @DisplayName("Should play the recorded audio track when the record plays the file directly")
  void shouldPlayTheRecordedAudioTrackWhenTheRecordPlaysTheFileDirectly() {
    var session =
        directPlaySessionBuilder()
            .mediaProbe(STORED_PROBE.withSessionAudioTrackAt(1))
            .sourceContainer(SourceContainer.MATROSKA)
            .directPlayAudioTrackPosition(OptionalInt.of(1))
            .build();

    var rebuilt = replay(session, StreamSessionSubtitles.none());

    assertThat(rebuilt.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(rebuilt.getSourceContainer()).contains(SourceContainer.MATROSKA);
    assertThat(rebuilt.getDirectPlayAudioTrackPosition()).hasValue(1);
    assertThat(rebuilt.getMediaProbe()).isEqualTo(session.getMediaProbe());
  }

  @Test
  @DisplayName(
      "Should serve the signed attempt's subtitles and start on the signed track when the stored"
          + " subtitles come from that attempt")
  void shouldServeTheSignedAttemptsSubtitlesWhenTheStoredSubtitlesComeFromThatAttempt() {
    var subtitles = StreamSessionSubtitles.of(EXTRACTION_ATTEMPT_ID, List.of(ENGLISH));
    var session =
        encodedSession()
            .subtitles(subtitles)
            .startingSubtitleRendition(Optional.of(ENGLISH))
            .build();

    var rebuilt = replay(session, subtitles);

    assertThat(rebuilt.getSubtitles()).isEqualTo(subtitles);
    assertThat(rebuilt.getStartingSubtitleRendition()).contains(ENGLISH);
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName("Should serve no subtitles when the stored subtitles come from another attempt")
  void shouldServeNoSubtitlesWhenTheStoredSubtitlesComeFromAnotherAttempt(StreamDelivery delivery) {
    var session =
        sessionThatDelivers(delivery)
            .subtitles(StreamSessionSubtitles.of(EXTRACTION_ATTEMPT_ID, List.of(ENGLISH)))
            .startingSubtitleRendition(Optional.of(ENGLISH))
            .build();

    var rebuilt = replay(session, StreamSessionSubtitles.of(UUID.randomUUID(), List.of(ENGLISH)));

    assertThat(rebuilt.getSubtitles()).isEqualTo(StreamSessionSubtitles.none());
    assertThat(rebuilt.getStartingSubtitleRendition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should rebuild nothing when the source file no longer holds the signed size and"
          + " modification time")
  void shouldRebuildNothingWhenTheSourceFileNoLongerHoldsTheSignedSnapshot() {
    var session = encodedSession().build();
    var replaced = new SourceFileSnapshot(1001, SOURCE_FILE.modifiedAt());

    var rebuilt = replayed(session, storedSource(session).sourceFile(Optional.of(replaced)));

    assertThat(rebuilt).isEmpty();
  }

  @Test
  @DisplayName(
      "Should rebuild nothing when the target segment duration changed after the stream session"
          + " started")
  void shouldRebuildNothingWhenTheTargetSegmentDurationChanged() {
    var session = encodedSession().build();

    var rebuilt =
        replayed(session, storedSource(session).targetSegmentDuration(Duration.ofSeconds(4)));

    assertThat(rebuilt).isEmpty();
  }

  @Test
  @DisplayName("Should end at the signed media end when the stored probe ends elsewhere")
  void shouldEndAtTheSignedMediaEndWhenTheStoredProbeEndsElsewhere() {
    var signedEnd = STORED_PROBE.mediaEnd().minusMinutes(10);
    var session = encodedSession().fixedMediaEnd(Optional.of(signedEnd)).build();

    var rebuilt = replay(session, StreamSessionSubtitles.none());

    assertThat(rebuilt.getMediaEnd()).isEqualTo(signedEnd);
  }

  @Test
  @DisplayName("Should start at the signed start position when the record resumes playback")
  void shouldStartAtTheSignedStartPositionWhenTheRecordResumesPlayback() {
    var session = encodedSession().startPosition(Duration.ofMinutes(5)).build();

    var rebuilt = replay(session, StreamSessionSubtitles.none());

    assertThat(rebuilt.getStartPosition()).contains(Duration.ofMinutes(5));
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName("Should keep the signed network route when the record is replayed")
  void shouldKeepTheSignedNetworkRouteWhenTheRecordIsReplayed(StreamDelivery delivery) {
    var session = sessionThatDelivers(delivery).networkRoute(NetworkRoute.LOCAL_NETWORK).build();

    var rebuilt = replay(session, StreamSessionSubtitles.none());

    assertThat(rebuilt.getNetworkRoute()).isEqualTo(NetworkRoute.LOCAL_NETWORK);
  }

  private static StreamSession replay(StreamSession session, StreamSessionSubtitles stored) {
    return replayed(session, storedSource(session).subtitles(_ -> stored)).orElseThrow();
  }

  private static Optional<StreamSession> replayed(
      StreamSession session, StreamSessionReplay.StoredSource.StoredSourceBuilder source) {
    var decisions =
        StreamSessionDecisions.of(session, SignedChoice.of(VideoQuality.AUTO), PROPERTIES);
    return StreamSessionReplay.of(decisions, source.build());
  }

  // The file and its stored probe still hold the snapshot that the record signed.
  private static StreamSessionReplay.StoredSource.StoredSourceBuilder storedSource(
      StreamSession session) {
    return StreamSessionReplay.StoredSource.builder()
        .authority(session.getAuthority())
        .sourcePath(session.getSourcePath())
        .sourceFile(Optional.of(SOURCE_FILE))
        .probe(STORED_PROBE)
        .subtitles(_ -> StreamSessionSubtitles.none())
        .verifiedEncoders(_ -> new EncoderInventory(List.of(), List.of()))
        .targetSegmentDuration(PROPERTIES.targetSegmentDuration())
        .now(Instant.now());
  }

  private static StreamSession.StreamSessionBuilder sessionThatDelivers(StreamDelivery delivery) {
    return switch (delivery) {
      case HLS -> encodedSession();
      case DIRECT_PLAY ->
          directPlaySessionBuilder()
              .mediaProbe(STORED_PROBE)
              .sourceContainer(SourceContainer.MATROSKA);
    };
  }

  // An encode of the stereo track that lists both tracks as FLAC renditions and burns in a PGS
  // track.
  private static StreamSession.StreamSessionBuilder encodedSession() {
    var stereo = flac(ChannelLayout.STEREO);
    return defaultLadderSessionBuilder()
        .mediaProbe(STORED_PROBE.withSessionAudioTrackAt(0))
        .transcodeDecision(
            fullTranscodeDecision("h264").toBuilder()
                .audioDecision(stereo)
                .audioStreamIndex(OptionalInt.of(1))
                .audioDelivery(
                    SessionAudioDelivery.Renditions.builder()
                        .defaultTrackStreamIndex(1)
                        .renditions(
                            List.of(
                                new AudioRendition(1, stereo),
                                new AudioRendition(2, flac(ChannelLayout.FIVE_POINT_ONE))))
                        .replacementAudioTrackStreamIndexes(List.of())
                        .build())
                .burnedInSubtitle(Optional.of(new BurnedInSubtitle(3, ImageSubtitleFormat.PGS)))
                .build());
  }

  private static AudioDecision flac(ChannelLayout layout) {
    var samples = new WrittenSamples(48_000, 16);
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("flac")
        .channels(layout.getChannels())
        .bitrate(samples.averageBitrate(layout.getChannels()))
        .channelLayout(Optional.of(layout))
        .writtenSamples(Optional.of(samples))
        .build();
  }

  private static MediaProbe storedHdr10Probe() {
    return STORED_PROBE.toBuilder()
        .videoCodec("hevc")
        .videoPlaybackFacts(
            Optional.of(
                sdrH264FactsBuilder()
                    .codecString(Optional.of("hvc1.2.4.L120.90"))
                    .bitDepth(OptionalInt.of(10))
                    .dynamicRange(rangeWithoutEnhancement(CompatibleBase.PQ))
                    .build()))
        .build();
  }

  private static MediaProbe storedProbe() {
    var probe =
        defaultProbeBuilder()
            .containerFormat(Optional.of("matroska,webm"))
            .sourceSnapshot(Optional.of(SOURCE_FILE))
            .build();
    return probe.toBuilder()
        .streams(
            List.of(
                ProbeFixture.videoStreamBuilder(probe).build(),
                ProbeFixture.audioStreamBuilder("aac").index(1).channels(OptionalInt.of(2)).build(),
                ProbeFixture.audioStreamBuilder("aac")
                    .index(2)
                    .channels(OptionalInt.of(6))
                    .build()))
        .build();
  }
}
