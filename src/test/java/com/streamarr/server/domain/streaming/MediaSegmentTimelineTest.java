package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("Media segment timeline")
class MediaSegmentTimelineTest {

  private static final Duration SIX_SECONDS = Duration.ofSeconds(6);

  @ParameterizedTest
  @CsvSource({
    "PT2H, 1200",
    "PT2M5.5S, 21",
    "PT12S, 2",
    "PT12.0004S, 2",
    "PT3S, 1",
    "PT0.001S, 1",
    "PT0.000999999S, 0",
    "PT0S, 0"
  })
  @DisplayName(
      "Should count media segments over the whole milliseconds of the media when sizing the"
          + " timeline")
  void shouldCountMediaSegmentsOverTheWholeMillisecondsOfTheMediaWhenSizingTheTimeline(
      Duration mediaDuration, int expectedCount) {
    var timeline = new MediaSegmentTimeline.PlainGrid(mediaDuration, SIX_SECONDS);

    assertThat(timeline.mediaSegmentCount()).isEqualTo(expectedCount);
  }

  @Test
  @DisplayName("Should end the last media segment at the media duration when it runs short")
  void shouldEndTheLastMediaSegmentAtTheMediaDurationWhenItRunsShort() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.parse("PT2M5.5S"), SIX_SECONDS);

    assertThat(timeline.mediaSegmentDuration(0)).isEqualTo(SIX_SECONDS);
    assertThat(timeline.mediaSegmentDuration(19)).isEqualTo(SIX_SECONDS);
    assertThat(timeline.mediaSegmentDuration(20)).isEqualTo(Duration.ofMillis(5_500));
  }

  // The grid counts whole milliseconds, so a position in the media's last fraction of a millisecond
  // still lies in the last segment.
  @ParameterizedTest
  @CsvSource({"PT0S, 0", "PT5.999S, 0", "PT6S, 1", "PT2M0.0004S, 20", "PT2M5.5004S, 20"})
  @DisplayName("Should find the media segment that holds a position on the timeline")
  void shouldFindTheMediaSegmentThatHoldsAPositionOnTheTimeline(
      Duration position, int expectedIndex) {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.parse("PT2M5.5009S"), SIX_SECONDS);

    assertThat(timeline.mediaSegmentIndexAt(position)).isEqualTo(expectedIndex);
  }

  @Test
  @DisplayName("Should start each media segment on the zero-based grid when locating it")
  void shouldStartEachMediaSegmentOnTheZeroBasedGridWhenLocatingIt() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.ofHours(2), SIX_SECONDS);

    assertThat(timeline.mediaSegmentStartSeconds(0)).isZero();
    assertThat(timeline.mediaSegmentStartSeconds(900)).isEqualTo(5_400);
  }

  @ParameterizedTest
  @CsvSource({"PT24S, 46", "PT25S, 46", "PT6S, 49", "PT5S, 49", "PT0S, 49"})
  @DisplayName(
      "Should count whole target segment durations back, and at least one segment, when finding a"
          + " media segment before another")
  void shouldCountWholeTargetSegmentDurationsBackWhenFindingAMediaSegmentBeforeAnother(
      Duration distance, int expectedIndex) {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.ofHours(2), SIX_SECONDS);

    assertThat(timeline.mediaSegmentIndexBefore(50, distance)).isEqualTo(expectedIndex);
  }

  @Test
  @DisplayName(
      "Should find a media segment before the first one when the distance reaches past the start")
  void shouldFindAMediaSegmentBeforeTheFirstOneWhenTheDistanceReachesPastTheStart() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.ofHours(2), SIX_SECONDS);

    assertThat(timeline.mediaSegmentIndexBefore(2, Duration.ofSeconds(24))).isEqualTo(-2);
  }

  // The last segment of 2 m 5.5 s, segment 20, lasts 5.5 s but opens in a whole 6 s slot.
  @ParameterizedTest
  @CsvSource({"0, 1, PT6S", "19, 2, PT12S", "20, 1, PT6S"})
  @DisplayName(
      "Should span one whole target segment duration for each segment when measuring their grid"
          + " slots")
  void shouldSpanOneWholeTargetSegmentDurationForEachSegmentWhenMeasuringTheirGridSlots(
      int firstIndex, int segmentCount, Duration expectedSpan) {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.parse("PT2M5.5S"), SIX_SECONDS);

    assertThat(timeline.slotSpan(firstIndex, segmentCount)).isEqualTo(expectedSpan);
  }

  @Test
  @DisplayName("Should reject finding a media segment before another without a distance")
  void shouldRejectFindingAMediaSegmentBeforeAnotherWithoutADistance() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.ofHours(2), SIX_SECONDS);

    assertThatNullPointerException()
        .isThrownBy(() -> timeline.mediaSegmentIndexBefore(2, null))
        .withMessageContaining("distance");
  }

  @Test
  @DisplayName("Should advertise only the indices inside the timeline when asked about an index")
  void shouldAdvertiseOnlyTheIndicesInsideTheTimelineWhenAskedAboutAnIndex() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(60), SIX_SECONDS);

    assertThat(timeline.advertises(0)).isTrue();
    assertThat(timeline.advertises(9)).isTrue();
    assertThat(timeline.advertises(10)).isFalse();
    assertThat(timeline.advertises(-1)).isFalse();
  }

  @Test
  @DisplayName("Should keep whole seconds of the target when it carries a fraction")
  void shouldKeepWholeSecondsOfTheTargetWhenItCarriesAFraction() {
    var timeline =
        new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(14), Duration.ofMillis(6_500));

    assertThat(timeline.targetSegmentDurationSeconds()).isEqualTo(6);
    assertThat(timeline.mediaSegmentCount()).isEqualTo(3);
    assertThat(timeline.mediaSegmentDuration(2)).isEqualTo(Duration.ofSeconds(2));
  }

  @Test
  @DisplayName("Should run each stream copy segment from its keyframe to the next one")
  void shouldRunEachStreamCopySegmentFromItsKeyframeToTheNextOne() {
    var timeline = streamCopyOver(Duration.ofSeconds(24), 0, 6_500, 12_000, 18_000);

    assertThat(timeline.mediaSegmentCount()).isEqualTo(4);
    assertThat(durations(timeline))
        .containsExactly(
            Duration.ofMillis(6_500),
            Duration.ofMillis(5_500),
            Duration.ofSeconds(6),
            Duration.ofSeconds(6));
    assertThat(timeline.targetSegmentDurationSeconds()).isEqualTo(6);
  }

  // At 6 s slots, keyframes at 0, 10, 20 and 30 s open segments in slots 0, 1, 3 and 5. The slots
  // [12 s, 18 s) and [24 s, 30 s) hold no keyframe and merge into the segment before each.
  @Test
  @DisplayName("Should start each merged stream copy segment at its listed slot")
  void shouldStartEachMergedStreamCopySegmentAtItsListedSlot() {
    var timeline = streamCopyOver(Duration.ofSeconds(36), 0, 10_000, 20_000, 30_000);

    assertThat(IntStream.range(0, 4).map(timeline::mediaSegmentStartSlot))
        .containsExactly(0, 1, 3, 5);
    assertThat(IntStream.range(0, 4).map(timeline::mediaSegmentStartSeconds))
        .containsExactly(0, 6, 18, 30);
    assertThat(durations(timeline))
        .containsExactly(
            Duration.ofSeconds(10),
            Duration.ofSeconds(10),
            Duration.ofSeconds(10),
            Duration.ofSeconds(6));
  }

  @Test
  @DisplayName("Should start the first stream copy segment at slot 0 when its keyframe lies later")
  void shouldStartTheFirstStreamCopySegmentAtSlotZeroWhenItsKeyframeLiesLater() {
    var timeline = streamCopyOver(Duration.ofSeconds(24), 13_000, 19_000);

    assertThat(IntStream.range(0, 2).map(timeline::mediaSegmentStartSlot)).containsExactly(0, 3);
    assertThat(durations(timeline)).containsExactly(Duration.ofSeconds(19), Duration.ofSeconds(5));
  }

  // The 37 s media holds seven 6 s slots. The last segment opens in slot 5 and spans slots 5 and 6.
  @ParameterizedTest
  @CsvSource({"0, 1, PT6S", "1, 1, PT12S", "0, 2, PT18S", "2, 2, PT24S", "3, 1, PT12S"})
  @DisplayName("Should span every slot of each merged segment when measuring their grid slots")
  void shouldSpanEverySlotOfEachMergedSegmentWhenMeasuringTheirGridSlots(
      int firstIndex, int segmentCount, Duration expectedSpan) {
    var timeline = streamCopyOver(Duration.ofSeconds(37), 0, 10_000, 20_000, 30_000);

    assertThat(timeline.slotSpan(firstIndex, segmentCount)).isEqualTo(expectedSpan);
  }

  // Keyframes every 10 s open segments in slots 0, 1, 3, 5, 6, 8, 10 and 11 of 6 s. From segment
  // 6's slot 10, 24 s reach back to slot 6: segment 3 ends in slot 6, and segment 4, which opens
  // there, ends in slot 8. On the plain grid the segment found starts at that slot.
  @ParameterizedTest
  @CsvSource({"6, PT24S, 3", "6, PT12S, 4", "6, PT0S, 5", "7, PT6S, 6", "1, PT12S, -1"})
  @DisplayName(
      "Should find the latest merged segment that ends by one slot past the distance back when"
          + " finding a merged segment before another")
  void shouldFindTheLatestMergedSegmentThatEndsByOneSlotPastTheDistanceBack(
      int index, Duration distance, int expectedIndex) {
    var timeline =
        streamCopyOver(
            Duration.ofSeconds(72), 0, 10_000, 20_000, 30_000, 40_000, 50_000, 60_000, 70_000);

    assertThat(timeline.mediaSegmentIndexBefore(index, distance)).isEqualTo(expectedIndex);
  }

  // Keyframes every 10 s open the copy's segments in slots 0, 1, 3, 5, 6, 8, 10 and 11 of 6 s.
  @Test
  @DisplayName(
      "Should place each segment in the copy's merged slots when an encoded lower variant lists the"
          + " copy's segments")
  void shouldPlaceEachSegmentInTheCopysMergedSlotsWhenALowerVariantListsTheCopysSegments() {
    var positions = millisecondPositions(0, 10_000, 20_000, 30_000, 40_000, 50_000, 60_000, 70_000);
    var grid = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(72), SIX_SECONDS);
    var lowerVariant =
        new MediaSegmentTimeline.EncodeOnCopyList(
            grid.openedAt(positions, everyKeyframeOf(positions)),
            new MediaSegmentTimeline.KeyframeSeekingGrid(
                grid, positions, DemuxerSeekTime.DECODE_TIME));

    assertThat(IntStream.range(0, 8).map(lowerVariant::mediaSegmentStartSlot))
        .containsExactly(0, 1, 3, 5, 6, 8, 10, 11);
    assertThat(lowerVariant.mediaSegmentIndexBefore(6, Duration.ofSeconds(24))).isEqualTo(3);
    assertThat(lowerVariant.slotSpan(4, 2)).isEqualTo(Duration.ofSeconds(24));
  }

  // Keyframes 30 s apart open segments in slots 0, 5 and 10. Segment 0 runs 30 s, so no segment
  // ends 24 s before segment 1 opens, and a request for segment 1 never waits on segment 0.
  @ParameterizedTest
  @CsvSource({"1, -1", "2, 0"})
  @DisplayName(
      "Should find no segment before the next one when the merged segment before it is long")
  void shouldFindNoSegmentBeforeTheNextOneWhenTheMergedSegmentBeforeItIsLong(
      int index, int expectedIndex) {
    var timeline = streamCopyOver(Duration.ofSeconds(72), 0, 30_000, 60_000);

    assertThat(timeline.mediaSegmentIndexBefore(index, Duration.ofSeconds(24)))
        .isEqualTo(expectedIndex);
  }

  @Test
  @DisplayName("Should start each plain grid segment at the slot of its own number")
  void shouldStartEachPlainGridSegmentAtTheSlotOfItsOwnNumber() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(60), SIX_SECONDS);

    assertThat(IntStream.range(0, 10).map(timeline::mediaSegmentStartSlot))
        .containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
  }

  // A 23.976 fps video of 288 frames ends at 12.012 s, and no frame starts in its last 12 ms.
  @ParameterizedTest
  @CsvSource({
    "PT12.012S, 2, PT6.012S",
    "PT13.999S, 2, PT7.999S",
    "PT14S, 3, PT2S",
    "PT1.5S, 1, PT1.5S",
    "PT6.5S, 1, PT6.5S"
  })
  @DisplayName(
      "Should merge the final slot into the segment before it when the media ends less than 2 s"
          + " into that slot")
  void shouldMergeTheFinalSlotIntoTheSegmentBeforeItWhenTheMediaEndsLessThan2sIntoThatSlot(
      Duration mediaDuration, int expectedCount, Duration expectedLastDuration) {
    var timeline = new MediaSegmentTimeline.PlainGrid(mediaDuration, SIX_SECONDS);

    assertThat(timeline.mediaSegmentCount()).isEqualTo(expectedCount);
    assertThat(timeline.mediaSegmentDuration(expectedCount - 1)).isEqualTo(expectedLastDuration);
    assertThat(timeline.mediaSegmentEnd(expectedCount - 1)).isEqualTo(mediaDuration);
  }

  @Test
  @DisplayName(
      "Should place a position in the merged final slot in the last segment when the plain grid"
          + " merges its final slot")
  void shouldPlaceAPositionInTheMergedFinalSlotInTheLastSegmentWhenThePlainGridMergesIt() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.parse("PT18.012S"), SIX_SECONDS);

    assertThat(timeline.mediaSegmentIndexAt(Duration.parse("PT18.005S"))).isEqualTo(2);
  }

  // The plain grid has no stored keyframe time base, so its starts count whole seconds.
  @Test
  @DisplayName(
      "Should start each segment at its slot's whole second in time base 1/1 when the plain grid"
          + " merges its final slot")
  void shouldStartEachSegmentAtItsWholeSecondWhenThePlainGridMergesItsFinalSlot() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.parse("PT18.012S"), SIX_SECONDS);

    assertThat(timeline.exactStarts())
        .hasValue(new ExactSegmentStarts(List.of(0L, 6L, 12L), new Fraction(1, 1)));
  }

  // A 6.5 s media ends 0.5 s into slot 1, which merges into segment 0.
  @Test
  @DisplayName(
      "Should list only segment 0's start when the plain grid merges its second slot into the first")
  void shouldListOnlySegmentZerosStartWhenThePlainGridMergesItsSecondSlotIntoTheFirst() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.parse("PT6.5S"), SIX_SECONDS);

    assertThat(timeline.exactStarts())
        .hasValue(new ExactSegmentStarts(List.of(0L), new Fraction(1, 1)));
  }

  // A 14 s media ends exactly 2 s into its final slot, and a 1.5 s media is shorter than one slot.
  @ParameterizedTest
  @CsvSource({"PT60S", "PT14S", "PT1.5S"})
  @DisplayName("Should list no exact start when the plain grid keeps its final slot as a segment")
  void shouldListNoExactStartWhenThePlainGridKeepsItsFinalSlotAsASegment(Duration mediaDuration) {
    var timeline = new MediaSegmentTimeline.PlainGrid(mediaDuration, SIX_SECONDS);

    assertThat(timeline.exactStarts()).isEmpty();
  }

  // The 37.5 s media ends 1.5 s into slot 6. The copy's last segment opens in slot 5.
  @Test
  @DisplayName(
      "Should span every slot up to the one that holds the media end when a stream copy's last"
          + " segment opens before a final slot shorter than 2 s")
  void shouldSpanEverySlotUpToTheMediaEndWhenACopysLastSegmentPrecedesAShortFinalSlot() {
    var timeline = streamCopyOver(Duration.parse("PT37.5S"), 0, 10_000, 20_000, 30_000);

    assertThat(timeline.slotSpan(3, 1)).isEqualTo(Duration.ofSeconds(12));
  }

  @Test
  @DisplayName("Should open no stream copy segment at a keyframe at or after the media end")
  void shouldOpenNoStreamCopySegmentAtAKeyframeAtOrAfterTheMediaEnd() {
    var timeline = streamCopyOver(Duration.parse("PT18.0004S"), 0, 6_000, 12_000, 18_000);

    assertThat(timeline.mediaSegmentCount()).isEqualTo(3);
    assertThat(timeline.mediaSegmentDuration(2)).isEqualTo(Duration.ofSeconds(6));
  }

  @Test
  @DisplayName(
      "Should keep each opening keyframe's index in the positions when a grid opens at keyframes")
  void shouldKeepEachOpeningKeyframesIndexInThePositionsWhenAGridOpensAtKeyframes() {
    var positions = millisecondPositions(0, 2_000, 6_000, 8_000, 12_000);
    var grid = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(12), SIX_SECONDS);

    var timeline = grid.openedAt(positions, new StreamCopySegments.Starts(List.of(0, 2, 4)));

    assertThat(timeline.openingKeyframes())
        .extracting(MediaSegmentTimeline.OpeningKeyframe::keyframeIndex)
        .containsExactly(0, 2);
  }

  @Test
  @DisplayName("Should advertise no stream copy segment when the first keyframe follows the end")
  void shouldAdvertiseNoStreamCopySegmentWhenTheFirstKeyframeFollowsTheEnd() {
    var timeline = streamCopyOver(Duration.ofMillis(400), 500);

    assertThat(timeline.mediaSegmentCount()).isZero();
  }

  @Test
  @DisplayName("Should open the first stream copy segment at zero when its keyframe presents later")
  void shouldOpenTheFirstStreamCopySegmentAtZeroWhenItsKeyframePresentsLater() {
    var timeline = streamCopyOver(Duration.ofSeconds(12), 500, 6_000);

    assertThat(durations(timeline)).containsExactly(Duration.ofSeconds(6), Duration.ofSeconds(6));
  }

  @Test
  @DisplayName("Should open a stream copy segment at its keyframe's time in the source time base")
  void shouldOpenAStreamCopySegmentAtItsKeyframesTimeInTheSourceTimeBase() {
    // In a 1001/24000 time base, 144 ticks are 6.006 s.
    var positions =
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1001)
            .timeBaseDenominator(24_000)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(List.of(new KeyframePosition(0, 0), new KeyframePosition(144, 144)))
            .build();
    var grid = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(12), SIX_SECONDS);

    var timeline = grid.openedAt(positions, everyKeyframeOf(positions));

    assertThat(durations(timeline))
        .containsExactly(Duration.ofMillis(6_006), Duration.ofMillis(5_994));
  }

  @Test
  @DisplayName("Should seek a later stream copy attempt to its keyframe's decode time, rounded up")
  void shouldSeekALaterStreamCopyAttemptToItsKeyframesDecodeTimeRoundedUp() {
    // In a 1001/24000 time base, 143 ticks decode at 5.96429166... s.
    var positions =
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1001)
            .timeBaseDenominator(24_000)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(List.of(new KeyframePosition(0, -2), new KeyframePosition(146, 143)))
            .build();
    var grid = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(12), SIX_SECONDS);

    var timeline = grid.openedAt(positions, everyKeyframeOf(positions));

    assertThat(timeline.keyframeSeekPosition(0)).isEmpty();
    assertThat(timeline.keyframeSeekPosition(1)).hasValue(Duration.ofNanos(5_964_291_667L));
  }

  @Test
  @DisplayName("Should seek a stream copy attempt no earlier than zero")
  void shouldSeekAStreamCopyAttemptNoEarlierThanZero() {
    var timeline =
        new MediaSegmentTimeline.StreamCopy(
            Duration.ofSeconds(12),
            SIX_SECONDS,
            List.of(
                new MediaSegmentTimeline.OpeningKeyframe(0, Duration.ZERO, Duration.ZERO),
                new MediaSegmentTimeline.OpeningKeyframe(
                    1, Duration.ofSeconds(6), Duration.ofMillis(-1))));

    assertThat(timeline.keyframeSeekPosition(1)).hasValue(Duration.ZERO);
  }

  @Test
  @DisplayName("Should seek no plain grid attempt to a keyframe")
  void shouldSeekNoPlainGridAttemptToAKeyframe() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(60), SIX_SECONDS);

    assertThat(timeline.keyframeSeekPosition(5)).isEmpty();
  }

  @ParameterizedTest(name = "segment {0}")
  @CsvSource({"1, PT5.5S", "5, PT29.5S", "9, PT53.5S"})
  @DisplayName(
      "Should have a plain grid attempt after segment 0 read from the last keyframe that presents"
          + " 0.5 s before its first segment")
  void shouldHaveAPlainGridAttemptReadFromTheLastKeyframePresentingHalfASecondBeforeItsStart(
      int index, Duration expectedTime) {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(60), SIX_SECONDS);

    assertThat(timeline.lastKeyframeReadTime(index)).hasValue(expectedTime);
  }

  @Test
  @DisplayName("Should have a plain grid attempt at segment 0 read from the source's start")
  void shouldHaveAPlainGridAttemptAtSegment0ReadFromTheSourcesStart() {
    var timeline = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(60), SIX_SECONDS);

    assertThat(timeline.lastKeyframeReadTime(0)).isEmpty();
  }

  // The worker checks that the read from the stored keyframe's seek position shows a picture by
  // the time, which lies on the attempt's timeline, where the stored position does not.
  @Test
  @DisplayName(
      "Should have an encoded attempt after segment 0 carry the time that its read must show a"
          + " picture by beside the stored keyframe's seek position when the timeline seeks to"
          + " stored keyframes")
  void shouldCarryTheReadTimeBesideTheStoredKeyframesSeekPositionWhenTheTimelineSeeksToKeyframes() {
    var seeking =
        new MediaSegmentTimeline.KeyframeSeekingGrid(
            new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(12), SIX_SECONDS),
            keyframesAtZeroAndSixSeconds(),
            DemuxerSeekTime.DECODE_TIME);

    assertThat(seeking.keyframeSeekPosition(1)).hasValue(Duration.ZERO);
    assertThat(seeking.lastKeyframeReadTime(1)).hasValue(Duration.ofMillis(5_500));
    assertThat(seeking.lastKeyframeReadTime(0)).isEmpty();
  }

  @Test
  @DisplayName("Should leave the keyframe read time to no attempt of a stream copy")
  void shouldLeaveTheKeyframeReadTimeToNoAttemptOfAStreamCopy() {
    var positions = keyframesAtZeroAndSixSeconds();
    var copy =
        new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(12), SIX_SECONDS)
            .openedAt(positions, everyKeyframeOf(positions));

    assertThat(copy.lastKeyframeReadTime(1)).isEmpty();
  }

  private static KeyframePositions keyframesAtZeroAndSixSeconds() {
    return KeyframePositions.builder()
        .streamIndex(0)
        .timeBaseNumerator(1)
        .timeBaseDenominator(1000)
        .source(KeyframePositionSource.CONTAINER_INDEX)
        .keyframes(List.of(new KeyframePosition(0, 0), new KeyframePosition(6000, 6000)))
        .build();
  }

  @Test
  @DisplayName("Should keep the opening keyframes it was given when the caller's list changes")
  void shouldKeepTheOpeningKeyframesItWasGivenWhenTheCallersListChanges() {
    var first = new MediaSegmentTimeline.OpeningKeyframe(0, Duration.ZERO, Duration.ZERO);
    var openingKeyframes = new ArrayList<>(List.of(first));
    var timeline =
        new MediaSegmentTimeline.StreamCopy(Duration.ofSeconds(6), SIX_SECONDS, openingKeyframes);

    openingKeyframes.add(
        new MediaSegmentTimeline.OpeningKeyframe(1, Duration.ofSeconds(3), Duration.ofSeconds(3)));

    assertThat(timeline.openingKeyframes()).containsExactly(first);
  }

  @Test
  @DisplayName("Should reject a stream copy timeline without a media duration")
  void shouldRejectAStreamCopyTimelineWithoutAMediaDuration() {
    var openingKeyframes = openingKeyframeAtZero();

    assertThatNullPointerException()
        .isThrownBy(() -> new MediaSegmentTimeline.StreamCopy(null, SIX_SECONDS, openingKeyframes));
  }

  @Test
  @DisplayName("Should reject a stream copy timeline without a target segment duration")
  void shouldRejectAStreamCopyTimelineWithoutATargetSegmentDuration() {
    var openingKeyframes = openingKeyframeAtZero();

    assertThatNullPointerException()
        .isThrownBy(() -> new MediaSegmentTimeline.StreamCopy(SIX_SECONDS, null, openingKeyframes));
  }

  @Test
  @DisplayName("Should reject an opening keyframe without a presentation time")
  void shouldRejectAnOpeningKeyframeWithoutAPresentationTime() {
    assertThatNullPointerException()
        .isThrownBy(() -> new MediaSegmentTimeline.OpeningKeyframe(0, null, Duration.ZERO));
  }

  @Test
  @DisplayName("Should reject an opening keyframe without a decode time")
  void shouldRejectAnOpeningKeyframeWithoutADecodeTime() {
    assertThatNullPointerException()
        .isThrownBy(() -> new MediaSegmentTimeline.OpeningKeyframe(0, Duration.ZERO, null));
  }

  @Test
  @DisplayName("Should reject a stream copy timeline without opening keyframes")
  void shouldRejectAStreamCopyTimelineWithoutOpeningKeyframes() {
    assertThatNullPointerException()
        .isThrownBy(() -> new MediaSegmentTimeline.StreamCopy(SIX_SECONDS, SIX_SECONDS, null));
  }

  @Test
  @DisplayName("Should reject opening a grid without keyframe positions")
  void shouldRejectOpeningAGridWithoutKeyframePositions() {
    var grid = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(12), SIX_SECONDS);
    var starts = new StreamCopySegments.Starts(List.of(0));

    assertThatNullPointerException().isThrownBy(() -> grid.openedAt(null, starts));
  }

  @Test
  @DisplayName("Should reject opening a grid without segment starts")
  void shouldRejectOpeningAGridWithoutSegmentStarts() {
    var grid = new MediaSegmentTimeline.PlainGrid(Duration.ofSeconds(12), SIX_SECONDS);
    var positions = millisecondPositions(0);

    assertThatNullPointerException().isThrownBy(() -> grid.openedAt(positions, null));
  }

  private static List<MediaSegmentTimeline.OpeningKeyframe> openingKeyframeAtZero() {
    return List.of(new MediaSegmentTimeline.OpeningKeyframe(0, Duration.ZERO, Duration.ZERO));
  }

  private static MediaSegmentTimeline.StreamCopy streamCopyOver(
      Duration mediaDuration, long... keyframeMillis) {
    var positions = millisecondPositions(keyframeMillis);
    return new MediaSegmentTimeline.PlainGrid(mediaDuration, SIX_SECONDS)
        .openedAt(positions, everyKeyframeOf(positions));
  }

  private static StreamCopySegments.Starts everyKeyframeOf(KeyframePositions positions) {
    return new StreamCopySegments.Starts(
        IntStream.range(0, positions.keyframes().size()).boxed().toList());
  }

  private static KeyframePositions millisecondPositions(long... keyframeMillis) {
    return KeyframePositions.builder()
        .streamIndex(0)
        .timeBaseNumerator(1)
        .timeBaseDenominator(1_000)
        .source(KeyframePositionSource.CONTAINER_INDEX)
        .keyframes(
            Arrays.stream(keyframeMillis)
                .mapToObj(time -> new KeyframePosition(time, time))
                .toList())
        .build();
  }

  private static List<Duration> durations(MediaSegmentTimeline timeline) {
    var durations = new ArrayList<Duration>();
    for (var index = 0; index < timeline.mediaSegmentCount(); index++) {
      durations.add(timeline.mediaSegmentDuration(index));
    }

    return durations;
  }
}
