package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("WebVTT Document Tests")
class WebVttDocumentTest {

  private static final String SEGMENT_HEADER =
      """
      WEBVTT
      X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000
      """;

  private static final char BYTE_ORDER_MARK = 0xFEFF;

  // The longest first or second line of a block that the cut reads, so its memory stays bounded.
  private static final int HEAD_LINE_LIMIT = 4_096;

  @ParameterizedTest
  @ValueSource(strings = {"WEBVTT", "WEBVTT\n", "WEBVTT title\n", "WEBVTT\ttitle\n\n"})
  @DisplayName(
      "Should write only the signature and the identity timestamp map when the document holds no"
          + " cue")
  void shouldWriteOnlyTheSignatureAndTheIdentityTimestampMapWhenTheDocumentHoldsNoCue(String text) {
    var document = documentOf(text);

    assertThat(document.segment(interval(0, 3_000))).isEqualTo(SEGMENT_HEADER);
  }

  @Test
  @DisplayName(
      "Should hold only the cue that overlaps the interval when others lie before and after it")
  void shouldHoldOnlyTheCueThatOverlapsTheIntervalWhenOthersLieBeforeAndAfterIt() {
    var document =
        documentOf(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            Before

            00:04.000 --> 00:05.000
            Inside

            00:07.000 --> 00:08.000
            After
            """);

    assertThat(document.segment(interval(3_000, 6_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:04.000 --> 00:05.000
            Inside
            """);
  }

  @Test
  @DisplayName("Should repeat a cue in both segments when it spans their boundary")
  void shouldRepeatACueInBothSegmentsWhenItSpansTheirBoundary() {
    var document =
        documentOf(
            """
            WEBVTT

            00:02.500 --> 00:03.500
            Across
            """);
    var expected =
        """
        WEBVTT
        X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

        00:02.500 --> 00:03.500
        Across
        """;

    assertThat(document.segment(interval(0, 3_000))).isEqualTo(expected);
    assertThat(document.segment(interval(3_000, 6_000))).isEqualTo(expected);
  }

  @Test
  @DisplayName("Should repeat a cue in every segment when it spans two boundaries")
  void shouldRepeatACueInEverySegmentWhenItSpansTwoBoundaries() {
    var document =
        documentOf(
            """
            WEBVTT

            00:02.000 --> 00:07.000
            Long
            """);
    var expected =
        """
        WEBVTT
        X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

        00:02.000 --> 00:07.000
        Long
        """;

    var segments =
        List.of(
            document.segment(interval(0, 3_000)),
            document.segment(interval(3_000, 6_000)),
            document.segment(interval(6_000, 9_000)));

    assertThat(segments).containsExactly(expected, expected, expected);
  }

  @Test
  @DisplayName("Should leave a cue out of the later segment when it ends at the boundary")
  void shouldLeaveACueOutOfTheLaterSegmentWhenItEndsAtTheBoundary() {
    var document =
        documentOf(
            """
            WEBVTT

            00:02.000 --> 00:03.000
            Ends at the boundary
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:02.000 --> 00:03.000
            Ends at the boundary
            """);
    assertThat(document.segment(interval(3_000, 6_000))).isEqualTo(SEGMENT_HEADER);
  }

  @Test
  @DisplayName("Should leave a cue out of the earlier segment when it starts at the boundary")
  void shouldLeaveACueOutOfTheEarlierSegmentWhenItStartsAtTheBoundary() {
    var document =
        documentOf(
            """
            WEBVTT

            00:03.000 --> 00:04.000
            Starts at the boundary
            """);

    assertThat(document.segment(interval(0, 3_000))).isEqualTo(SEGMENT_HEADER);
    assertThat(document.segment(interval(3_000, 6_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:03.000 --> 00:04.000
            Starts at the boundary
            """);
  }

  @Test
  @DisplayName("Should keep a zero-length cue when it lies strictly inside the interval")
  void shouldKeepAZeroLengthCueWhenItLiesStrictlyInsideTheInterval() {
    var document =
        documentOf(
            """
            WEBVTT

            00:01.000 --> 00:01.000
            Instant
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:01.000
            Instant
            """);
  }

  @ParameterizedTest
  @CsvSource({"0, 1000", "1000, 2000"})
  @DisplayName("Should leave a zero-length cue out when it lies at an end of the interval")
  void shouldLeaveAZeroLengthCueOutWhenItLiesAtAnEndOfTheInterval(
      long startMillis, long endMillis) {
    var document =
        documentOf(
            """
            WEBVTT

            00:01.000 --> 00:01.000
            Instant
            """);

    assertThat(document.segment(interval(startMillis, endMillis))).isEqualTo(SEGMENT_HEADER);
  }

  @Test
  @DisplayName("Should keep a cue unchanged when the segment holds it")
  void shouldKeepACueUnchangedWhenTheSegmentHoldsIt() {
    var document =
        documentOf(
            """
            WEBVTT

            intro
            00:01.000 --> 00:02.000 align:start position:10% line:0
            <v Tom>Hello &amp; welcome</v>
            <i>second line</i>
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            intro
            00:01.000 --> 00:02.000 align:start position:10% line:0
            <v Tom>Hello &amp; welcome</v>
            <i>second line</i>
            """);
  }

  @Test
  @DisplayName(
      "Should keep a cue's payload byte for byte when its lines hold edge spaces or a timing arrow")
  void shouldKeepACuesPayloadByteForByteWhenItsLinesHoldEdgeSpacesOrATimingArrow() {
    var document = documentOf("WEBVTT\n\n00:01.000 --> 00:02.000\n  left --> right  \nend \n");

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(SEGMENT_HEADER + "\n00:01.000 --> 00:02.000\n  left --> right  \nend \n");
  }

  @Test
  @DisplayName("Should keep a cue's own times when the interval starts far from zero")
  void shouldKeepACuesOwnTimesWhenTheIntervalStartsFarFromZero() {
    var document =
        documentOf(
            """
            WEBVTT

            10:01.000 --> 10:02.400
            Ten minutes in
            """);

    assertThat(document.segment(interval(0, 3_000))).isEqualTo(SEGMENT_HEADER);
    assertThat(document.segment(interval(600_000, 603_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            10:01.000 --> 10:02.400
            Ten minutes in
            """);
  }

  @ParameterizedTest
  @CsvSource({
    "'01:00:01.000 --> 01:00:02.000', 3600000, 3603000",
    "'59:59.000 --> 01:00:00.500', 3597000, 3600000",
    "'100:00:01.000 --> 100:00:02.000', 360000000, 360003000"
  })
  @DisplayName("Should read a cue time with hours when the cue lies past an hour")
  void shouldReadACueTimeWithHoursWhenTheCueLiesPastAnHour(
      String timing, long startMillis, long endMillis) {
    var document = documentOf("WEBVTT\n\n" + timing + "\nText\n");

    assertThat(document.segment(interval(0, 3_000))).isEqualTo(SEGMENT_HEADER);
    assertThat(document.segment(interval(startMillis, endMillis)))
        .isEqualTo(SEGMENT_HEADER + "\n" + timing + "\nText\n");
  }

  @Test
  @DisplayName(
      "Should compare cue times exactly with the interval when it starts between two milliseconds")
  void shouldCompareCueTimesExactlyWithTheIntervalWhenItStartsBetweenTwoMilliseconds() {
    var document =
        documentOf(
            """
            WEBVTT

            00:02.000 --> 00:03.003
            Ends before

            00:02.500 --> 00:03.004
            Ends after

            00:03.003 --> 00:04.000
            Starts before
            """);
    var keyframeStart = new MediaTimeRange(Duration.ofNanos(3_003_336_000L), Duration.ofSeconds(6));

    assertThat(document.segment(keyframeStart))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:02.500 --> 00:03.004
            Ends after

            00:03.003 --> 00:04.000
            Starts before
            """);
  }

  @Test
  @DisplayName(
      "Should compare cue times exactly with the interval when it ends between two milliseconds")
  void shouldCompareCueTimesExactlyWithTheIntervalWhenItEndsBetweenTwoMilliseconds() {
    var document =
        documentOf(
            """
            WEBVTT

            00:06.006 --> 00:07.000
            Starts before

            00:06.007 --> 00:07.000
            Starts after
            """);
    var keyframeEnd = new MediaTimeRange(Duration.ofSeconds(3), Duration.ofNanos(6_006_672_000L));

    assertThat(document.segment(keyframeEnd))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:06.006 --> 00:07.000
            Starts before
            """);
  }

  @Test
  @DisplayName("Should keep cues in document order when they start together")
  void shouldKeepCuesInDocumentOrderWhenTheyStartTogether() {
    var document =
        documentOf(
            """
            WEBVTT

            00:01.000 --> 00:02.500
            Top

            00:01.000 --> 00:02.000
            Bottom
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.500
            Top

            00:01.000 --> 00:02.000
            Bottom
            """);
  }

  @Test
  @DisplayName("Should keep a cue without text when its block holds only the timing line")
  void shouldKeepACueWithoutTextWhenItsBlockHoldsOnlyTheTimingLine() {
    var document =
        documentOf(
            """
            WEBVTT

            00:01.000 --> 00:02.000

            00:02.500 --> 00:03.000
            Next
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000

            00:02.500 --> 00:03.000
            Next
            """);
  }

  @Test
  @DisplayName(
      "Should repeat each region and style block in every segment when they come before the first"
          + " cue")
  void shouldRepeatEachRegionAndStyleBlockInEverySegmentWhenTheyComeBeforeTheFirstCue() {
    var document =
        documentOf(
            """
            WEBVTT

            REGION
            id:bottom
            width:40%

            STYLE
            ::cue(v[voice="Tom"]) { color: yellow }

            00:01.000 --> 00:02.000 region:bottom
            Hello

            00:04.000 --> 00:05.000
            World
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            REGION
            id:bottom
            width:40%

            STYLE
            ::cue(v[voice="Tom"]) { color: yellow }

            00:01.000 --> 00:02.000 region:bottom
            Hello
            """);
    assertThat(document.segment(interval(3_000, 6_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            REGION
            id:bottom
            width:40%

            STYLE
            ::cue(v[voice="Tom"]) { color: yellow }

            00:04.000 --> 00:05.000
            World
            """);
  }

  @Test
  @DisplayName("Should leave a style block out when it follows the first cue")
  void shouldLeaveAStyleBlockOutWhenItFollowsTheFirstCue() {
    // A WebVTT parser reads a region or style block only in the header, before the first cue.
    var document =
        documentOf(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            Hello

            STYLE
            ::cue { color: red }

            00:02.000 --> 00:02.500
            Again
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000
            Hello

            00:02.000 --> 00:02.500
            Again
            """);
  }

  @Test
  @DisplayName("Should leave a note out when the document holds one")
  void shouldLeaveANoteOutWhenTheDocumentHoldsOne() {
    var document =
        documentOf(
            """
            WEBVTT

            NOTE written by hand

            NOTE
            a note
            across lines

            00:01.000 --> 00:02.000
            Hello

            NOTE between cues

            00:02.000 --> 00:02.500
            Again
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000
            Hello

            00:02.000 --> 00:02.500
            Again
            """);
  }

  @Test
  @DisplayName("Should leave a block out when it holds no timing line of two WebVTT timestamps")
  void shouldLeaveABlockOutWhenItHoldsNoTimingLineOfTwoWebVttTimestamps() {
    var document =
        documentOf(
            """
            WEBVTT

            an identifier without a timing

            00:00.500 --> 00:01
            No milliseconds

            00:01.000 --> 00:02.000
            Hello

            0:02.000 --> 0:02.500
            One-digit minutes

            00:02.500 --> soon
            No end time
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000
            Hello
            """);
  }

  @Test
  @DisplayName("Should leave a block out when its timing line follows two other lines")
  void shouldLeaveABlockOutWhenItsTimingLineFollowsTwoOtherLines() {
    var document =
        documentOf(
            """
            WEBVTT

            intro
            part one
            00:00.500 --> 00:01.000
            Too far down

            00:01.000 --> 00:02.000
            Hello
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000
            Hello
            """);
  }

  @Test
  @DisplayName(
      "Should write only the identity timestamp map when the document's header holds more than the"
          + " signature")
  void shouldWriteOnlyTheIdentityTimestampMapWhenTheDocumentsHeaderHoldsMoreThanTheSignature() {
    var document =
        documentOf(
            BYTE_ORDER_MARK
                + """
                WEBVTT - Movie
                X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000

                00:01.000 --> 00:02.000
                Hello
                """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000
            Hello
            """);
  }

  @ParameterizedTest
  @ValueSource(strings = {"\r\n", "\r"})
  @DisplayName("Should read the document when its lines end in carriage returns")
  void shouldReadTheDocumentWhenItsLinesEndInCarriageReturns(String lineEnd) {
    var text =
        """
        WEBVTT

        STYLE
        ::cue { color: yellow }

        intro
        00:01.000 --> 00:02.000
        Line one
        Line two
        """;

    var document = documentOf(text.replace("\n", lineEnd));

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            STYLE
            ::cue { color: yellow }

            intro
            00:01.000 --> 00:02.000
            Line one
            Line two
            """);
  }

  @ParameterizedTest
  @ValueSource(strings = {"\r\n", "\r"})
  @DisplayName(
      "Should leave a note and a cue out when the document's lines end in carriage returns")
  void shouldLeaveANoteAndACueOutWhenTheDocumentsLinesEndInCarriageReturns(String lineEnd) {
    var text =
        """
        WEBVTT

        NOTE
        A note

        00:00.000 --> 00:00.500
        Early
        Line two

        00:01.000 --> 00:02.000
        Inside
        """;

    var document = documentOf(text.replace("\n", lineEnd));

    assertThat(document.segment(interval(1_000, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000
            Inside
            """);
  }

  @Test
  @DisplayName("Should repeat a style block when it holds only its first line")
  void shouldRepeatAStyleBlockWhenItHoldsOnlyItsFirstLine() {
    var document =
        documentOf(
            """
            WEBVTT

            STYLE

            00:01.000 --> 00:02.000
            Hello
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            STYLE

            00:01.000 --> 00:02.000
            Hello
            """);
  }

  @Test
  @DisplayName("Should leave a note out when it is the document's last line")
  void shouldLeaveANoteOutWhenItIsTheDocumentsLastLine() {
    var document =
        documentOf(
            """
            WEBVTT

            00:01.000 --> 00:02.000
            Hello

            NOTE The end
            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000
            Hello
            """);
  }

  @Test
  @DisplayName("Should keep a cue when its identifier is as long as the head line limit")
  void shouldKeepACueWhenItsIdentifierIsAsLongAsTheHeadLineLimit() {
    var identifier = "A".repeat(HEAD_LINE_LIMIT);
    var document = documentOf("WEBVTT\n\n" + identifier + "\n00:01.000 --> 00:02.000\nHello\n");

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(SEGMENT_HEADER + "\n" + identifier + "\n00:01.000 --> 00:02.000\nHello\n");
  }

  @Test
  @DisplayName("Should leave a cue out when its identifier runs past the head line limit")
  void shouldLeaveACueOutWhenItsIdentifierRunsPastTheHeadLineLimit() {
    var document =
        documentOf(
            "WEBVTT\n\n"
                + "A".repeat(HEAD_LINE_LIMIT + 1)
                + "\n00:01.000 --> 00:02.000\nLeft out\n\n00:02.000 --> 00:03.000\nKept\n");

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(SEGMENT_HEADER + "\n00:02.000 --> 00:03.000\nKept\n");
  }

  @Test
  @DisplayName("Should leave a style block out when its second line runs past the head line limit")
  void shouldLeaveAStyleBlockOutWhenItsSecondLineRunsPastTheHeadLineLimit() {
    var document =
        documentOf(
            "WEBVTT\n\nSTYLE\n::cue { color: "
                + "a".repeat(HEAD_LINE_LIMIT)
                + " }\n\n00:01.000 --> 00:02.000\nHello\n");

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(SEGMENT_HEADER + "\n00:01.000 --> 00:02.000\nHello\n");
  }

  @Test
  @DisplayName("Should read every block when more than one blank line separates them")
  void shouldReadEveryBlockWhenMoreThanOneBlankLineSeparatesThem() {
    var document =
        documentOf(
            """
            WEBVTT


            00:01.000 --> 00:02.000
            Hello



            00:02.000 --> 00:02.500
            Again


            """);

    assertThat(document.segment(interval(0, 3_000)))
        .isEqualTo(
            """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

            00:01.000 --> 00:02.000
            Hello

            00:02.000 --> 00:02.500
            Again
            """);
  }

  @Test
  @DisplayName(
      "Should stop at the first cue that starts at the interval's end when a later cue breaks"
          + " start-time order")
  void shouldStopAtTheFirstCueThatStartsAtTheIntervalsEndWhenALaterCueBreaksStartTimeOrder() {
    var document =
        documentOf(
            """
            WEBVTT

            00:04.000 --> 00:05.000
            After the interval

            00:01.000 --> 00:02.000
            Out of order
            """);

    assertThat(document.segment(interval(0, 3_000))).isEqualTo(SEGMENT_HEADER);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "WEBVTTX\n",
        "webvtt\n",
        " WEBVTT\n",
        "1\n00:00:01,000 --> 00:00:02,000\nHello\n"
      })
  @DisplayName("Should reject a text when it does not open with the WebVTT signature")
  void shouldRejectATextWhenItDoesNotOpenWithTheWebVttSignature(String text) {
    var document = documentOf(text);
    var firstSegment = interval(0, 3_000);

    assertThatThrownBy(() -> document.segment(firstSegment))
        .isInstanceOf(NotAWebVttDocumentException.class);
  }

  private static MediaTimeRange interval(long startMillis, long endMillis) {
    return new MediaTimeRange(Duration.ofMillis(startMillis), Duration.ofMillis(endMillis));
  }

  private static StoredDocument documentOf(String text) {
    return new StoredDocument(text);
  }

  /** A WebVTT document's text, which each segment reads from the start as a stored one is read. */
  private record StoredDocument(String text) {

    String segment(MediaTimeRange interval) {
      try {
        return WebVttDocument.segment(new BufferedReader(new StringReader(text)), interval);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }
}
