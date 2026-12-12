package com.streamarr.server.services.streaming.subtitle;

import static com.streamarr.server.fixtures.StreamSessionFixture.copySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.sun.management.ThreadMXBean;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The WebVTT segments of a stream session's subtitle renditions: each cut from the stored WebVTT
 * document over the interval of one media segment of the session (ADR 0097).
 */
@Tag("UnitTest")
@DisplayName("Subtitle Segments Tests")
class SubtitleSegmentsTest {

  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private static final Duration MEDIA_DURATION = Duration.ofSeconds(20);
  private static final int TRACK = 2;

  // Cues inside a segment, across each copy boundary, across the grid's last boundary at 18 s, and
  // after the media's end at 20 s.
  private static final String DOCUMENT =
      """
      WEBVTT

      00:00:01.000 --> 00:00:02.000
      Inside the first segment

      00:00:06.500 --> 00:00:07.500
      Across 7 s

      00:00:12.500 --> 00:00:13.500
      Across 13 s

      00:00:17.500 --> 00:00:18.500
      Across 18 s

      00:00:21.000 --> 00:00:22.000
      After the end
      """;

  // The one cue in the copy's second segment, [7 s, 13 s), and the segment that holds only it.
  private static final String SECOND_SEGMENTS_CUE =
      "00:00:08.000 --> 00:00:09.000\nInside the second segment\n";
  private static final String SECOND_SEGMENT =
      "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n\n" + SECOND_SEGMENTS_CUE;

  @TempDir private Path storagePath;

  private SubtitleDocumentStore documents;
  private SubtitleSegments segments;

  @BeforeEach
  void setUp() {
    documents =
        new SubtitleDocumentStore(
            new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)),
            new FakeServerSettingsRepository());
    segments = new SubtitleSegments(documents, PROPERTIES);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionsAndTheirMediaSegments")
  @DisplayName(
      "Should cut each WebVTT segment over its media segment's interval when the player reads it")
  void shouldCutEachWebVttSegmentOverItsMediaSegmentsIntervalWhenThePlayerReadsIt(
      SegmentCase segmentCase) {
    var attemptId = UUID.randomUUID();
    var session =
        segmentCase
            .session()
            .subtitles(StreamSessionSubtitles.of(attemptId, List.of(rendition())))
            .build();
    writeDocument(session, attemptId, DOCUMENT);
    var cueTexts = segmentCase.cueTexts();

    assertThat(extinfSeconds(session))
        .usingElementComparator(BigDecimal::compareTo)
        .containsExactlyElementsOf(segmentCase.lengths());
    assertThat(
            IntStream.range(0, cueTexts.size())
                .mapToObj(i -> cueTextsOf(segments.segment(session, TRACK, i).orElseThrow())))
        .containsExactlyElementsOf(cueTexts);
  }

  // A copy's segments open at its keyframes at 0, 7 and 13 s; an encode cuts the 6 s grid, and
  // each last segment ends at the media's end.
  static Stream<Arguments> sessionsAndTheirMediaSegments() {
    return Stream.of(
        segmentCase(
            "a copy whose keyframes stray from the grid",
            SegmentCase.builder()
                .session(copyOfUnevenKeyframes())
                .lengths(seconds(7, 6, 7))
                .cueTexts(
                    List.of(
                        List.of("Inside the first segment", "Across 7 s"),
                        List.of("Across 7 s", "Across 13 s"),
                        List.of("Across 13 s", "Across 18 s")))),
        segmentCase(
            "an encoded ladder",
            SegmentCase.builder()
                .session(
                    defaultLadderSessionBuilder()
                        .mediaProbe(defaultProbeBuilder().duration(MEDIA_DURATION).build()))
                .lengths(seconds(6, 6, 6, 2))
                .cueTexts(
                    List.of(
                        List.of("Inside the first segment"),
                        List.of("Across 7 s"),
                        List.of("Across 13 s", "Across 18 s"),
                        List.of("Across 18 s")))));
  }

  @Test
  @DisplayName(
      "Should keep each cue's media time when a WebVTT segment maps its timestamps to the video")
  void shouldKeepEachCuesMediaTimeWhenAWebVttSegmentMapsItsTimestampsToTheVideo() {
    var attemptId = UUID.randomUUID();
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(attemptId, List.of(rendition())))
            .build();
    writeDocument(session, attemptId, DOCUMENT);

    var segment = segments.segment(session, TRACK, 1);

    assertThat(segment)
        .hasValueSatisfying(
            text ->
                assertThat(text)
                    .startsWith("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n")
                    .contains("00:00:06.500 --> 00:00:07.500\nAcross 7 s\n"));
  }

  @Test
  @DisplayName(
      "Should read the WebVTT document only up to the segment's end when the player reads an"
          + " early segment")
  void shouldReadTheWebVttDocumentOnlyUpToTheSegmentsEndWhenThePlayerReadsAnEarlySegment() {
    var attemptId = UUID.randomUUID();
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(attemptId, List.of(rendition())))
            .build();
    var document = documentWithCuesEverySecondFrom10Seconds(100_000);
    writeDocument(session, attemptId, document);
    // The first read loads the classes that cutting needs, which allocates too.
    segments.segment(session, TRACK, 0);

    var allocated = bytesAllocatedBy(() -> segments.segment(session, TRACK, 0));

    assertThat(allocated).isLessThan(document.length() / 10L);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("documentsWithALargeBlockOrALongLineLeftOut")
  @DisplayName(
      "Should keep no line that the segment leaves out when the player reads past a large block or"
          + " a long line")
  void shouldKeepNoLineThatTheSegmentLeavesOutWhenThePlayerReadsPastALargeBlockOrALongLine(
      String document) {
    var attemptId = UUID.randomUUID();
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(attemptId, List.of(rendition())))
            .build();
    writeDocument(session, attemptId, document);
    // The first read loads the classes that cutting needs, which allocates too.
    segments.segment(session, TRACK, 1);
    var segment = new AtomicReference<Optional<String>>();

    var allocated = bytesAllocatedBy(() -> segment.set(segments.segment(session, TRACK, 1)));

    assertThat(segment.get()).contains(SECOND_SEGMENT);
    assertThat(allocated).isLessThan(document.length() / 10L);
  }

  // Each leaves out a block of many lines or a line of a million characters, before or after the
  // second segment's one cue.
  static Stream<Arguments> documentsWithALargeBlockOrALongLineLeftOut() {
    var longText = "A".repeat(1_000_000);
    return Stream.of(
        Arguments.of(
            Named.of(
                "a note and a cue of many lines",
                documentWithALargeNoteAndCueBeforeTheSecondSegment(200_000))),
        Arguments.of(
            Named.of(
                "a note's long first line",
                "WEBVTT\n\nNOTE " + longText + "\n\n" + SECOND_SEGMENTS_CUE)),
        Arguments.of(
            Named.of(
                "a note's long second line",
                "WEBVTT\n\nNOTE\n" + longText + "\n\n" + SECOND_SEGMENTS_CUE)),
        Arguments.of(
            Named.of(
                "an earlier cue's long identifier",
                "WEBVTT\n\n"
                    + longText
                    + "\n00:00:01.000 --> 00:00:02.000\nEarlier\n\n"
                    + SECOND_SEGMENTS_CUE)),
        Arguments.of(
            Named.of(
                "a later cue's long identifier",
                "WEBVTT\n\n"
                    + SECOND_SEGMENTS_CUE
                    + "\n"
                    + longText
                    + "\n00:00:14.000 --> 00:00:15.000\nLater\n")),
        Arguments.of(
            Named.of(
                "a later cue's long timing line",
                "WEBVTT\n\n"
                    + SECOND_SEGMENTS_CUE
                    + "\n00:00:14.000"
                    + " ".repeat(1_000_000)
                    + "--> 00:00:15.000\nLater\n")),
        Arguments.of(
            Named.of(
                "the signature line's long description",
                "WEBVTT " + longText + "\n\n" + SECOND_SEGMENTS_CUE)),
        Arguments.of(
            Named.of(
                "a long header line",
                "WEBVTT\nX-Note: " + longText + "\n\n" + SECOND_SEGMENTS_CUE)));
  }

  @Test
  @DisplayName("Should cut no segment when the session has no rendition of the track")
  void shouldCutNoSegmentWhenTheSessionHasNoRenditionOfTheTrack() {
    var attemptId = UUID.randomUUID();
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(attemptId, List.of(rendition())))
            .build();
    writeDocument(session, attemptId, DOCUMENT);

    assertThat(segments.segment(session, TRACK + 1, 0)).isEmpty();
  }

  @Test
  @DisplayName("Should cut no segment when the index lies past the session's last media segment")
  void shouldCutNoSegmentWhenTheIndexLiesPastTheSessionsLastMediaSegment() {
    var attemptId = UUID.randomUUID();
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(attemptId, List.of(rendition())))
            .build();
    writeDocument(session, attemptId, DOCUMENT);

    assertThat(segments.segment(session, TRACK, 2)).isPresent();
    assertThat(segments.segment(session, TRACK, 3)).isEmpty();
  }

  @Test
  @DisplayName("Should cut no segment when the rendition's WebVTT document is missing")
  void shouldCutNoSegmentWhenTheRenditionsWebVttDocumentIsMissing() {
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(rendition())))
            .build();

    assertThat(segments.segment(session, TRACK, 0)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should cut the segment from the session's attempt when a later attempt stored another"
          + " document")
  void shouldCutTheSegmentFromTheSessionsAttemptWhenALaterAttemptStoredAnotherDocument() {
    var sessionAttempt = UUID.randomUUID();
    var laterAttempt = UUID.randomUUID();
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(sessionAttempt, List.of(rendition())))
            .build();
    writeDocument(session, sessionAttempt, cueSaying("Read by the session's attempt"));
    writeDocument(session, laterAttempt, cueSaying("Read by a later attempt"));

    assertThat(segments.segment(session, TRACK, 0))
        .hasValueSatisfying(
            segment ->
                assertThat(segment)
                    .contains("Read by the session's attempt")
                    .doesNotContain("Read by a later attempt"));
  }

  @Test
  @DisplayName("Should fail rather than cut no segment when the WebVTT document cannot be read")
  void shouldFailRatherThanCutNoSegmentWhenTheWebVttDocumentCannotBeRead() {
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(rendition())))
            .build();
    var unreadable = new SubtitleSegments(new UnreadableDocuments(storagePath), PROPERTIES);

    assertThatThrownBy(() -> unreadable.segment(session, TRACK, 0))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(IOException.class);
  }

  // A copy of 20 s of video whose keyframes sit at 0, 7 and 13 s.
  private static StreamSession.StreamSessionBuilder copyOfUnevenKeyframes() {
    return copySessionBuilder(
        defaultProbeBuilder()
            .duration(MEDIA_DURATION)
            .keyframes(
                ProbeFixture.keyframesAt(
                    Duration.ZERO, Duration.ofSeconds(7), Duration.ofSeconds(13)))
            .build());
  }

  private static SubtitleRendition rendition() {
    return SubtitleRendition.builder()
        .trackNumber(TRACK)
        .name(new RenditionName("English", Set.of()))
        .languageTag(Optional.of("en"))
        .build();
  }

  private static String cueSaying(String text) {
    return "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n" + text + "\n";
  }

  private void writeDocument(StreamSession session, UUID attemptId, String document) {
    var folder = new SubtitleAttemptFolder(session.getMediaFileId(), attemptId);
    try (var output = documents.create(folder, new SubtitleAttemptFile.WebVttDocument(TRACK))) {
      output.write(document.getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private List<BigDecimal> extinfSeconds(StreamSession session) {
    var variant =
        session.getVariants().isEmpty()
            ? StreamSession.defaultVariant()
            : session.getVariants().getFirst().label();
    return new HlsPlaylistService(PROPERTIES)
        .generateMediaPlaylist(session, variant, "test-token")
        .lines()
        .filter(line -> line.startsWith("#EXTINF:"))
        .map(line -> new BigDecimal(line.substring("#EXTINF:".length(), line.indexOf(','))))
        .toList();
  }

  // A cue inside the copy's first segment, then this many cues of a second each from 10 s on.
  private static String documentWithCuesEverySecondFrom10Seconds(int count) {
    var document = new StringBuilder(cueSaying("Inside the first segment"));
    IntStream.range(0, count)
        .forEach(
            i ->
                document
                    .append('\n')
                    .append(timestamp(10 + i))
                    .append(" --> ")
                    .append(timestamp(11 + i))
                    .append("\nCue ")
                    .append(i)
                    .append('\n'));
    return document.toString();
  }

  // A note and a cue at 1 s, each of the given number of lines, then the second segment's cue.
  private static String documentWithALargeNoteAndCueBeforeTheSecondSegment(int lines) {
    var payload = "A line\n".repeat(lines);
    return "WEBVTT\n\nNOTE\n"
        + payload
        + "\n00:00:01.000 --> 00:00:02.000\n"
        + payload
        + "\n"
        + SECOND_SEGMENTS_CUE;
  }

  private static String timestamp(int seconds) {
    return "%02d:%02d:%02d.000".formatted(seconds / 3600, seconds / 60 % 60, seconds % 60);
  }

  // The bytes that the current thread allocates while it runs the action.
  private static long bytesAllocatedBy(Runnable action) {
    var threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    var before = threads.getCurrentThreadAllocatedBytes();
    action.run();
    return threads.getCurrentThreadAllocatedBytes() - before;
  }

  private static List<BigDecimal> seconds(int... values) {
    return IntStream.of(values).mapToObj(BigDecimal::valueOf).toList();
  }

  // The text of each cue in a WebVTT segment, whose cues here hold one line each.
  private static List<String> cueTextsOf(String segment) {
    var lines = segment.lines().toList();
    return IntStream.range(1, lines.size())
        .filter(i -> lines.get(i - 1).contains("-->"))
        .mapToObj(lines::get)
        .toList();
  }

  private static Arguments segmentCase(String name, SegmentCase.SegmentCaseBuilder segmentCase) {
    return Arguments.of(Named.of(name, segmentCase.build()));
  }

  /** A session, the lengths of its media segments, and the cue texts of each WebVTT segment. */
  @Builder
  private record SegmentCase(
      StreamSession.StreamSessionBuilder session,
      List<BigDecimal> lengths,
      List<List<String>> cueTexts) {}

  /** Opens each document as a stream whose every read fails, as on a failing disk. */
  private static final class UnreadableDocuments extends SubtitleDocumentStore {

    private UnreadableDocuments(Path storagePath) {
      super(
          new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)),
          new FakeServerSettingsRepository());
    }

    @Override
    public Optional<InputStream> open(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
      return Optional.of(
          new InputStream() {
            @Override
            public int read() throws IOException {
              throw new IOException("The read of " + file + " failed");
            }
          });
    }
  }
}
