package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ProbeFixture.keyframesAtMillis;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.HlsPlaylistLines.extinfDurations;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.ExactSegmentStarts;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session Copy Segment Tests")
class StreamSessionCopySegmentTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();

  @Test
  @DisplayName(
      "Should copy the video on a merged segment list when the source's keyframes lie 10 s apart")
  void shouldCopyTheVideoOnAMergedSegmentListWhenTheSourcesKeyframesLieTenSecondsApart() {
    // At the 6 s period, the keyframes at 0, 10, 20 and 30 s leave the slots [12 s, 18 s) and
    // [24 s, 30 s) without one, so each joins the segment before it.
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(36))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(10), Duration.ofSeconds(36)))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist = mediaPlaylist(session);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(extinfDurations(playlist))
        .containsExactly("10.000000", "10.000000", "10.000000", "6.000000");
    assertThat(playlist).contains("#EXT-X-TARGETDURATION:10\n");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.exactSegmentStarts().orElseThrow().ticks())
              .containsExactly(0L, 10_000L, 20_000L, 30_000L);
          assertThat(request.mediaSegmentCount()).isEqualTo(4);
        });
  }

  @Test
  @DisplayName(
      "Should end the copy playlist at the last keyframe's segment when no keyframe opens the"
          + " final grid interval")
  void shouldEndTheCopyPlaylistAtTheLastKeyframesSegmentWhenNoKeyframeOpensTheFinalGridInterval() {
    // The 6 s grid divides 20 s into four intervals. No keyframe opens [18 s, 20 s), so that
    // interval joins the segment that the keyframe at 12 s opens.
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(20))
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(6), Duration.ofSeconds(12)))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist = mediaPlaylist(session);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(extinfDurations(playlist)).containsExactly("6.000000", "6.000000", "8.000000");
    // RFC 8216 §4.3.3.1: each EXTINF, rounded to the nearest integer, fits the target duration.
    assertThat(playlist).contains("#EXT-X-TARGETDURATION:8\n");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::mediaSegmentCount)
        .isEqualTo(3);
  }

  // No duration bound limits a merged segment (ADR 0093): the keyframe at 6 s opens a segment to
  // the end of the 2 h source, estimated unmeasured at twice the 64,000 bit/s container bitrate
  // over 7,194 s, 115,104,000 bytes, within the 128 MiB cap.
  @Test
  @DisplayName("Should copy the video when the source's keyframes stop long before the media end")
  void shouldCopyTheVideoWhenTheSourcesKeyframesStopLongBeforeTheMediaEnd() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMinutes(120))
            .keyframes(keyframesAtMillis(0, 6_000))
            .bitrate(64_000)
            .audioCodec(null)
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(extinfDurations(mediaPlaylist(session))).containsExactly("6.000000", "7194.000000");
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(request -> request.exactSegmentStarts().orElseThrow().ticks())
        .isEqualTo(List.of(0L, 6_000L));
  }

  // The 2 h source's probe lists one keyframe, so a copy would deliver the whole file as segment
  // 0. Without a measurement, that segment's estimate is twice the 5,000,000 bit/s container
  // bitrate over 7,200 s: 9,000,000,000 bytes, far over the 128 MiB segment cap (ADR 0037).
  @Test
  @DisplayName(
      "Should encode the video on the plain grid when an unmeasured copy would deliver the whole"
          + " file as one segment")
  void
      shouldEncodeTheVideoOnThePlainGridWhenAnUnmeasuredCopyWouldDeliverTheWholeFileAsOneSegment() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMinutes(120))
            .keyframes(keyframesAtMillis(0))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(session.getTranscodeDecision().reasons())
        .containsExactly(DecisionReason.SEGMENT_EXCEEDS_CAP);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> assertThat(request.exactSegmentStarts()).isEmpty());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("keyframeTimesTooLargeToPlace")
  @DisplayName("Should encode the video when a stored keyframe time is too large to place")
  void shouldEncodeTheVideoWhenAStoredKeyframeTimeIsTooLargeToPlace(
      String description, KeyframePosition keyframe) {
    var positions =
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1001)
            .timeBaseDenominator(24_000)
            .source(KeyframePositionSource.PACKET_SCAN)
            .keyframes(List.of(new KeyframePosition(0, 0), keyframe))
            .build();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(12))
            .keyframes(new KeyframeKnowledge.Known(positions))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
  }

  // In a 1001/24000 time base, 144 ticks present at 6.006 s, so that keyframe opens segment 1 of
  // the 12 s source.
  private static Stream<Arguments> keyframeTimesTooLargeToPlace() {
    return Stream.of(
        Arguments.of(
            "presentation time",
            new KeyframePosition(Long.MAX_VALUE / 1000, Long.MAX_VALUE / 1000)),
        Arguments.of(
            "decode time of an opening keyframe",
            new KeyframePosition(144, Long.MAX_VALUE / 1000)));
  }

  @ParameterizedTest
  @MethodSource("keyframesThatAreNotKnown")
  @DisplayName("Should encode the video when the source's keyframe positions are not known yet")
  void shouldEncodeTheVideoWhenTheSourcesKeyframePositionsAreNotKnownYet(
      KeyframeKnowledge keyframes) {
    probeResults.setDefaultProbe(defaultProbeBuilder().keyframes(keyframes).build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
  }

  private static Stream<KeyframeKnowledge> keyframesThatAreNotKnown() {
    return ProbeFixture.keyframesThatAreNotKnown();
  }

  @Test
  @DisplayName("Should copy the video when every segment interval holds a keyframe")
  void shouldCopyTheVideoWhenEverySegmentIntervalHoldsAKeyframe() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .keyframes(
                ProbeFixture.keyframesEvery(Duration.ofMillis(5_005), Duration.ofMinutes(120)))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
  }

  @Test
  @DisplayName(
      "Should advertise each segment's real duration when the video is copied from an"
          + " irregular-keyframe source")
  void shouldAdvertiseEachSegmentsRealDurationWhenTheVideoIsCopiedFromAnIrregularKeyframeSource() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(24))
            .keyframes(keyframesAtMillis(0, 6_500, 12_000, 18_000))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    var playlist = mediaPlaylist(session);

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(extinfDurations(playlist))
        .containsExactly("6.500000", "5.500000", "6.000000", "6.000000");
    // RFC 8216 §4.3.3.1: each EXTINF, rounded to the nearest integer, fits the target duration.
    assertThat(playlist).contains("#EXT-X-TARGETDURATION:7\n");
  }

  @Test
  @DisplayName(
      "Should send each segment's exact start in the source's keyframe ticks when the video is copied")
  void shouldSendEachSegmentsExactStartInTheSourcesKeyframeTicksWhenTheVideoIsCopied() {
    // Keyframes at 0.04, 6.5, 12.5 and 18.5 s on a 90 kHz time base. Segment 0 starts at zero,
    // because it also holds the media before its keyframe.
    var positions =
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(90_000)
            .source(KeyframePositionSource.PACKET_SCAN)
            .keyframes(
                LongStream.of(3_600, 585_000, 1_125_000, 1_665_000)
                    .mapToObj(ticks -> new KeyframePosition(ticks, ticks))
                    .toList())
            .build();
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(24))
            .keyframes(new KeyframeKnowledge.Known(positions))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::exactSegmentStarts)
        .isEqualTo(
            Optional.of(
                new ExactSegmentStarts(
                    List.of(0L, 585_000L, 1_125_000L, 1_665_000L), new Fraction(1, 90_000))));
  }

  // At the 6 s period, the keyframes at 0, 10, 20 and 30 s open segments. The keyframes at 3 and
  // 22 s lie in a slot that another keyframe already opens, and the slots [12 s, 18 s) and
  // [24 s, 30 s) hold none, so each merges into the segment before it.
  @Test
  @DisplayName(
      "Should send one exact start for each merged segment when the copy's keyframes lie unevenly")
  void shouldSendOneExactStartForEachMergedSegmentWhenTheCopysKeyframesLieUnevenly() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(36))
            .keyframes(keyframesAtMillis(0, 3_000, 10_000, 20_000, 22_000, 30_000))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode()).isEqualTo(TranscodeMode.REMUX);
    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::exactSegmentStarts)
        .isEqualTo(
            Optional.of(
                new ExactSegmentStarts(
                    List.of(0L, 10_000L, 20_000L, 30_000L), new Fraction(1, 1_000))));
  }

  @Test
  @DisplayName("Should send no exact segment starts when the video is encoded")
  void shouldSendNoExactSegmentStartsWhenTheVideoIsEncoded() {
    // The keyframes are known, but the client cannot play HEVC, so the video is encoded.
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(24))
            .videoCodec("hevc")
            .keyframes(keyframesAtMillis(0, 6_000, 12_000, 18_000))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(request -> assertThat(request.exactSegmentStarts()).isEmpty());
  }

  // At the 6 s period, the 24.5 s media ends 0.5 s into slot 4, so that slot merges into segment 3.
  // An encode has no stored keyframe time base for its starts, so they count whole seconds (ADR
  // 0037, segment list).
  @Test
  @DisplayName(
      "Should send each segment's whole-second start in time base 1/1 when an encode's plain grid"
          + " merges its final slot")
  void shouldSendEachSegmentsWholeSecondStartWhenAnEncodesPlainGridMergesItsFinalSlot() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMillis(24_500))
            .videoCodec("hevc")
            .keyframes(keyframesAtMillis(0, 6_000, 12_000, 18_000, 24_000))
            .build());
    var file = seedMediaFile();

    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(session.getTranscodeDecision().transcodeMode())
        .isEqualTo(TranscodeMode.VIDEO_TRANSCODE);
    assertThat(transcodeExecutor.getStartedRequests())
        .isNotEmpty()
        .allSatisfy(request ->
            assertThat(request.exactSegmentStarts())
                .hasValue(new ExactSegmentStarts(List.of(0L, 6L, 12L, 18L), new Fraction(1, 1))));
  }

  // At the 6 s period, the keyframe at 12 s opens slot 2 only 14 ms after the segment that the
  // keyframe at 11.986 s opens, so it stays in that segment. A 24 fps encode would have no frame
  // between the two starts (ADR 0037, segment list).
  @Test
  @DisplayName(
      "Should keep a keyframe that presents less than 2 s after a segment's start inside that"
          + " segment when the video is copied")
  void shouldKeepAKeyframeLessThanTwoSecondsAfterASegmentsStartInsideThatSegmentWhenCopied() {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofSeconds(30))
            .keyframes(keyframesAtMillis(0, 11_986, 12_000, 18_000))
            .build());
    var file = seedMediaFile();

    createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .extracting(TranscodeRequest::exactSegmentStarts)
        .isEqualTo(
            Optional.of(
                new ExactSegmentStarts(List.of(0L, 11_986L, 18_000L), new Fraction(1, 1_000))));
  }

  // The keyframe at 19 s opens slot 3 only when it presents at least 2 s before the media's end, so
  // that the last segment lasts at least 2 s too.
  @ParameterizedTest(name = "media ends at {0} ms")
  @CsvSource({"20000, 3", "21000, 4"})
  @DisplayName(
      "Should open a segment at a keyframe only when it presents at least 2 s before the media's"
          + " end when the video is copied")
  void shouldOpenASegmentAtAKeyframeOnlyWhenItPresentsTwoSecondsBeforeTheMediasEnd(
      long durationMillis, int segmentCount) {
    probeResults.setDefaultProbe(
        defaultProbeBuilder()
            .duration(Duration.ofMillis(durationMillis))
            .keyframes(keyframesAtMillis(0, 6_000, 12_000, 19_000))
            .build());
    var file = seedMediaFile();

    createSession(file.getId(), UUID.randomUUID(), defaultOptions());

    assertThat(transcodeExecutor.getStartedRequests())
        .singleElement()
        .satisfies(request -> {
          assertThat(request.mediaSegmentCount()).isEqualTo(segmentCount);
          assertThat(request.exactSegmentStarts().orElseThrow().ticks())
              .containsExactlyElementsOf(
                  List.of(0L, 6_000L, 12_000L, 19_000L).subList(0, segmentCount));
        });
  }

  private static String mediaPlaylist(StreamSession session) {
    return new HlsPlaylistService(streamingProperties(), UploadBudgetFixture.OFF)
        .generateMediaPlaylist(session, StreamSession.defaultVariant(), "token");
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }
}
