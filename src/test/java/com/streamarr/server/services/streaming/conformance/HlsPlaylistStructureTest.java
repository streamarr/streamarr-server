package com.streamarr.server.services.streaming.conformance;

import static com.streamarr.server.support.HlsPlaylistLines.attributesOf;
import static com.streamarr.server.support.HlsPlaylistLines.subtitleRenditionLines;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.FrameRateRule;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.support.HlsPlaylistLines;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Asserts RFC 8216 (and 8216bis) structure on playlists {@link HlsPlaylistService} produces, citing
 * each section; one case checks AVPlayer's frame-rate rule on hand-written lines, as no produced
 * playlist announces HDR yet. ADR 0019 records the advertise-ahead deviation.
 */
@Tag("UnitTest")
@Tag("HlsConformance")
@DisplayName("HLS RFC 8216 Playlist Structure")
class HlsPlaylistStructureTest {

  private static final String TOKEN = "conformance-token";
  private static final int TARGET_SEGMENT_SECONDS = 6;

  private HlsPlaylistService service;

  @BeforeEach
  void setUp() {
    var properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(TARGET_SEGMENT_SECONDS))
            .sessionTimeout(Duration.ofSeconds(60))
            .build();
    service = new HlsPlaylistService(properties);
  }

  private StreamSession mediaSession(int durationSeconds) {
    return StreamSessionFixture.sessionWithDurationBuilder(durationSeconds)
        .transcodeDecision(StreamSessionFixture.fullTranscodeDecision("h264"))
        .build();
  }

  private static StreamSession abrSession() {
    var variants =
        List.of(
            StreamSessionFixture.defaultVariantBuilder()
                .width(1920)
                .height(1080)
                .videoBitrate(5_000_000L)
                .label("1080p")
                .build(),
            StreamSessionFixture.defaultVariantBuilder()
                .width(1280)
                .height(720)
                .videoBitrate(3_000_000L)
                .label("720p")
                .build(),
            StreamSessionFixture.defaultVariantBuilder()
                .width(854)
                .height(480)
                .videoBitrate(1_500_000L)
                .label("480p")
                .build());

    return StreamSessionFixture.sessionWithDurationBuilder(120)
        .transcodeDecision(StreamSessionFixture.fullTranscodeDecision("h264"))
        .variants(variants)
        .build();
  }

  @Nested
  @DisplayName("Media playlist structure")
  class MediaPlaylistStructure {

    // RFC 8216 §4.3.1.1: the EXTM3U tag "MUST be the first line of every Media Playlist and every
    // Master Playlist" and indicates the file is an Extended M3U playlist.
    @Test
    @DisplayName("Should start with EXTM3U first line when generating media playlist (§4.3.1.1)")
    void shouldStartWithExtm3uFirstLineWhenGeneratingMediaPlaylist() {
      var playlist = MediaPlaylist.parse(generateMediaPlaylist());

      assertThat(playlist.firstLine()).isEqualTo("#EXTM3U");
    }

    // RFC 8216 §7 (Protocol Version Compatibility): a playlist MUST declare an EXT-X-VERSION no
    // lower than the highest version its tags require — floating-point EXTINF requires >= 3, and
    // EXT-X-MAP in a Media Playlist without EXT-X-I-FRAMES-ONLY requires >= 6.
    @Test
    @DisplayName(
        "Should declare version at least what its tags require when generating media playlist (§7)")
    void shouldDeclareVersionAtLeastWhatTagsRequireWhenGeneratingMediaPlaylist() {
      var playlist = MediaPlaylist.parse(generateMediaPlaylist());

      assertThat(playlist.version()).isPresent();
      assertThat(playlist.version().getAsInt())
          .as("declared EXT-X-VERSION must satisfy the tags used")
          .isGreaterThanOrEqualTo(playlist.requiredVersion());
    }

    // RFC 8216 §4.3.3.1: the EXTINF duration of each Media Segment, "rounded to the nearest
    // integer, MUST be less than or equal to the target duration."
    @Test
    @DisplayName("Should keep every EXTINF within TARGETDURATION when rounded (§4.3.3.1)")
    void shouldKeepEveryExtinfWithinTargetDurationWhenRounded() {
      // 16s / 6s target yields two full 6s segments and a short 4s tail — exercises both.
      var playlist = MediaPlaylist.parse(generateMediaPlaylist(16));

      assertThat(playlist.targetDuration()).isPresent();
      var targetDuration = playlist.targetDuration().getAsInt();
      assertThat(playlist.extinfDurations()).isNotEmpty();
      for (var extinf : playlist.extinfDurations()) {
        assertThat(Math.round(extinf))
            .as("EXTINF %s rounds within TARGETDURATION %s", extinf, targetDuration)
            .isLessThanOrEqualTo(targetDuration);
      }
    }

    // RFC 8216 §4.3.3.1 holds for a stream copy too, whose segments run between source keyframes
    // and can outlast the target segment duration.
    @Test
    @DisplayName(
        "Should keep every stream copy EXTINF within TARGETDURATION when rounded (§4.3.3.1)")
    void shouldKeepEveryStreamCopyExtinfWithinTargetDurationWhenRounded() {
      // Keyframes at 0, 8.5 and 12 s over 18 s give segments of 8.5, 3.5 and 6 s.
      var session =
          StreamSessionFixture.defaultSessionBuilder()
              .mediaProbe(
                  StreamSessionFixture.defaultProbeBuilder()
                      .duration(Duration.ofSeconds(18))
                      .keyframes(irregularKeyframes())
                      .build())
              .build();
      var playlist =
          MediaPlaylist.parse(
              service.generateMediaPlaylist(session, StreamSession.defaultVariant(), TOKEN));

      assertThat(playlist.extinfDurations()).containsExactly(8.5, 3.5, 6.0);
      assertThat(playlist.targetDuration()).hasValue(9);
    }

    // RFC 8216 §4.3.3.2: EXT-X-MEDIA-SEQUENCE indicates the Media Sequence Number of the first
    // segment; when absent it defaults to 0, but Streamarr declares it explicitly.
    @Test
    @DisplayName("Should declare EXT-X-MEDIA-SEQUENCE when generating media playlist (§4.3.3.2)")
    void shouldDeclareMediaSequenceWhenGeneratingMediaPlaylist() {
      var playlist = MediaPlaylist.parse(generateMediaPlaylist());

      assertThat(playlist.hasMediaSequence()).isTrue();
    }

    // RFC 8216 §4.3.3.5: EXT-X-PLAYLIST-TYPE:VOD means "the Playlist file MUST NOT change";
    // §4.3.3.4: EXT-X-ENDLIST indicates no more segments will be added. A VOD playlist is therefore
    // immutable — regenerating it from the same input MUST yield byte-identical output.
    @Test
    @DisplayName(
        "Should be an immutable VOD playlist ending in ENDLIST when generating media playlist (§4.3.3.5)")
    void shouldBeImmutableVodPlaylistEndingInEndListWhenGeneratingMediaPlaylist() {
      var session = mediaSession(30);

      var first = service.generateMediaPlaylist(session, StreamSession.defaultVariant(), TOKEN);
      var second = service.generateMediaPlaylist(session, StreamSession.defaultVariant(), TOKEN);
      var playlist = MediaPlaylist.parse(first);

      assertThat(playlist.hasPlaylistTypeVod()).isTrue();
      assertThat(playlist.endsWithEndList()).isTrue();
      assertThat(second)
          .as("regenerating a VOD playlist from the same input must be byte-identical")
          .isEqualTo(first);
    }

    // RFC 8216 §4.3.2.5: EXT-X-MAP specifies the Media Initialization Section required to parse the
    // fMP4 Media Segments that follow it; an fMP4 media playlist MUST declare one.
    @Test
    @DisplayName(
        "Should declare the EXT-X-MAP initialization segment when generating the media playlist (§4.3.2.5)")
    void shouldDeclareExtXMapInitializationSegmentWhenGeneratingMediaPlaylist() {
      var playlist = MediaPlaylist.parse(generateMediaPlaylist());

      assertThat(playlist.hasMap()).isTrue();
      assertThat(playlist.mapUri()).isPresent();
      assertThat(playlist.mapUri().get()).startsWith("init.mp4");
    }

    private String generateMediaPlaylist() {
      return generateMediaPlaylist(30);
    }

    private String generateMediaPlaylist(int durationSeconds) {
      return service.generateMediaPlaylist(
          mediaSession(durationSeconds), StreamSession.defaultVariant(), TOKEN);
    }
  }

  @Nested
  @DisplayName("Multivariant playlist structure")
  class MultivariantPlaylistStructure {

    // RFC 8216 §4.3.4.2: every EXT-X-STREAM-INF tag MUST include the BANDWIDTH attribute (the peak
    // segment bit rate); AVERAGE-BANDWIDTH, when present, is the average segment bit rate and can
    // never exceed the peak BANDWIDTH.
    @Test
    @DisplayName(
        "Should give every STREAM-INF a BANDWIDTH at least its AVERAGE-BANDWIDTH when generating a multivariant playlist (§4.3.4.2)")
    void shouldGiveEveryStreamInfValidBandwidthWhenGeneratingMultivariantPlaylist() {
      var playlist =
          MultivariantPlaylist.parse(service.generateMultivariantPlaylist(abrSession(), TOKEN));

      assertThat(playlist.streamInfs()).isNotEmpty();
      for (var streamInf : playlist.streamInfs()) {
        assertThat(streamInf.bandwidth())
            .as("BANDWIDTH is required on every EXT-X-STREAM-INF")
            .isPresent();
        assertThat(streamInf.bandwidth().getAsLong()).isPositive();
        streamInf
            .averageBandwidth()
            .ifPresent(
                average ->
                    assertThat(average)
                        .as("AVERAGE-BANDWIDTH must not exceed peak BANDWIDTH")
                        .isLessThanOrEqualTo(streamInf.bandwidth().getAsLong()));
      }
    }

    // A player can match the display to a variant's frame rate only when FRAME-RATE gives it.
    @ParameterizedTest(name = "{0}")
    @MethodSource("sessionsAtAKnownFrameRate")
    @DisplayName("Should give FRAME-RATE to every STREAM-INF when the video's frame rate is known")
    void shouldGiveFrameRateToEveryStreamInfWhenTheVideosFrameRateIsKnown(
        String videoShape, StreamSession session) {
      var playlist =
          MultivariantPlaylist.parse(service.generateMultivariantPlaylist(session, TOKEN));

      assertThat(playlist.streamInfs())
          .isNotEmpty()
          .allSatisfy(streamInf -> assertThat(streamInf.hasFrameRate()).isTrue());
    }

    // RFC 8216 §4.3.4.2 makes FRAME-RATE optional, but AVPlayer drops a PQ or HLG variant without
    // it, failing with NSURLErrorDomain -1002, and SUPPLEMENTAL-CODECS is held to the same rule.
    // ADR 0013 excepts an HDR copy of unknown frame rate, which no encode can replace (#446).
    @ParameterizedTest(name = "{0}")
    @MethodSource("sessionsAtAKnownFrameRate")
    @DisplayName(
        "Should give FRAME-RATE to every STREAM-INF that announces HDR or a supplemental codec when"
            + " the frame rate is known")
    void
        shouldGiveFrameRateToEveryStreamInfThatAnnouncesHdrOrASupplementalCodecWhenTheFrameRateIsKnown(
            String videoShape, StreamSession session) {
      var playlist = service.generateMultivariantPlaylist(session, TOKEN);

      assertFrameRateWhereAvPlayerRequiresIt(playlist);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("hdrCopiesWhoseFrameRateTheRuleRefused")
    @DisplayName(
        "Should announce the HDR range without FRAME-RATE when the copy's frame rate is unknown")
    void shouldAnnounceTheHdrRangeWithoutFrameRateWhenTheCopysFrameRateIsUnknown(
        String videoShape, StreamSession session) {
      var playlist =
          MultivariantPlaylist.parse(service.generateMultivariantPlaylist(session, TOKEN));

      assertThat(playlist.streamInfs())
          .singleElement()
          .satisfies(
              streamInf -> {
                assertThat(streamInf.announcesHdrOrSupplementalCodec()).isTrue();
                assertThat(streamInf.hasFrameRate()).isFalse();
              });
    }

    @ParameterizedTest
    @ValueSource(
        strings = {"VIDEO-RANGE=PQ", "VIDEO-RANGE=HLG", "SUPPLEMENTAL-CODECS=\"dvh1.08.06/db1p\""})
    @DisplayName(
        "Should reject a STREAM-INF that announces HDR or a supplemental codec only when it lacks"
            + " FRAME-RATE")
    void shouldRejectAStreamInfThatAnnouncesHdrOrASupplementalCodecOnlyWhenItLacksFrameRate(
        String announcement) {
      var streamInf = "#EXT-X-STREAM-INF:BANDWIDTH=1,CODECS=\"hvc1.2.4.L150.B0\"," + announcement;

      assertThatExceptionOfType(AssertionError.class)
          .isThrownBy(() -> assertFrameRateWhereAvPlayerRequiresIt(streamInf + "\nstream.m3u8\n"));
      assertFrameRateWhereAvPlayerRequiresIt(streamInf + ",FRAME-RATE=23.976\nstream.m3u8\n");
    }

    private static void assertFrameRateWhereAvPlayerRequiresIt(String rawPlaylist) {
      assertThat(MultivariantPlaylist.parse(rawPlaylist).streamInfs())
          .isNotEmpty()
          .filteredOn(StreamInf::announcesHdrOrSupplementalCodec)
          .allSatisfy(streamInf -> assertThat(streamInf.hasFrameRate()).isTrue());
    }

    static Stream<Arguments> sessionsAtAKnownFrameRate() {
      var copies =
          copiedRanges()
              .map(
                  copied ->
                      Arguments.of(
                          copied.name() + " copy at a known frame rate",
                          copySession(
                              copied.range(),
                              VideoPlaybackFactsFixture.declaredRateRule(
                                  VideoPlaybackFactsFixture.FILM_RATE))));
      return Stream.concat(Stream.of(Arguments.of("encoded ladder", abrSession())), copies);
    }

    static Stream<Arguments> hdrCopiesWhoseFrameRateTheRuleRefused() {
      return copiedRanges()
          .filter(copied -> copied.range().compatibleBase() != CompatibleBase.SDR)
          .map(
              copied ->
                  Arguments.of(
                      copied.name() + " copy whose frame rate the rule refused",
                      copySession(copied.range(), VideoPlaybackFactsFixture.refusedRule())));
    }

    private static Stream<CopiedRange> copiedRanges() {
      return Stream.of(
          new CopiedRange("SDR", VideoPlaybackFactsFixture.SDR),
          new CopiedRange(
              "PQ", VideoPlaybackFactsFixture.rangeWithoutEnhancement(CompatibleBase.PQ)),
          new CopiedRange(
              "HLG", VideoPlaybackFactsFixture.rangeWithoutEnhancement(CompatibleBase.HLG)),
          new CopiedRange("Dolby Vision 8.2", VideoPlaybackFactsFixture.dolbyVisionProfile82()),
          new CopiedRange("Dolby Vision 5", VideoPlaybackFactsFixture.dolbyVisionProfile5()));
    }

    private record CopiedRange(String name, VideoDynamicRange range) {}
  }

  @Nested
  @DisplayName("Subtitle rendition structure")
  class SubtitleRenditionStructure {

    // RFC 8216 §7: floating-point EXTINF requires version 3; a subtitle playlist carries no
    // EXT-X-MAP, so its version need not reach 6.
    @Test
    @DisplayName(
        "Should declare a version at least what its tags require when generating a subtitle playlist (§7)")
    void shouldDeclareAVersionAtLeastWhatItsTagsRequireWhenGeneratingASubtitlePlaylist() {
      var playlist =
          MediaPlaylist.parse(service.generateSubtitlePlaylist(sessionWithSubtitles(30), TOKEN));

      assertThat(playlist.version()).isPresent();
      assertThat(playlist.version().getAsInt()).isGreaterThanOrEqualTo(playlist.requiredVersion());
    }

    // RFC 8216 §4.3.3.1 holds for a subtitle playlist, whose segments follow the video's.
    @Test
    @DisplayName("Should keep every subtitle EXTINF within TARGETDURATION when rounded (§4.3.3.1)")
    void shouldKeepEverySubtitleExtinfWithinTargetDurationWhenRounded() {
      var playlist =
          MediaPlaylist.parse(service.generateSubtitlePlaylist(sessionWithSubtitles(16), TOKEN));

      assertThat(playlist.targetDuration()).isPresent();
      var targetDuration = playlist.targetDuration().getAsInt();
      assertThat(playlist.extinfDurations())
          .isNotEmpty()
          .allSatisfy(extinf -> assertThat(Math.round(extinf)).isLessThanOrEqualTo(targetDuration));
    }

    // RFC 8216 §4.3.1.1, §4.3.3.4 and §4.3.3.5: EXTM3U opens the playlist, and a VOD playlist
    // closes with EXT-X-ENDLIST.
    @Test
    @DisplayName(
        "Should be a VOD playlist from EXTM3U to ENDLIST when generating a subtitle playlist (§4.3.3.5)")
    void shouldBeAVodPlaylistFromExtm3uToEndListWhenGeneratingASubtitlePlaylist() {
      var playlist =
          MediaPlaylist.parse(service.generateSubtitlePlaylist(sessionWithSubtitles(30), TOKEN));

      assertThat(playlist.firstLine()).isEqualTo("#EXTM3U");
      assertThat(playlist.hasPlaylistTypeVod()).isTrue();
      assertThat(playlist.endsWithEndList()).isTrue();
    }

    // RFC 8216 §4.3.4.1: an EXT-X-MEDIA tag of TYPE SUBTITLES carries GROUP-ID, NAME and URI, and
    // the tags of one group have different NAMEs.
    @Test
    @DisplayName(
        "Should give every subtitle rendition a GROUP-ID, a URI and a NAME unique in its group when generating a multivariant playlist (§4.3.4.1)")
    void
        shouldGiveEverySubtitleRenditionAGroupIdAUriAndANameUniqueInItsGroupWhenGeneratingAMultivariantPlaylist() {
      var renditions =
          subtitleRenditionLines(
                  service.generateMultivariantPlaylist(sessionWithSubtitles(30), TOKEN))
              .stream()
              .map(HlsPlaylistLines::attributesOf)
              .toList();

      assertThat(renditions)
          .isNotEmpty()
          .allSatisfy(rendition -> assertThat(rendition).containsKeys("GROUP-ID", "NAME", "URI"));
      assertThat(
              renditions.stream()
                  .map(rendition -> rendition.get("GROUP-ID") + rendition.get("NAME")))
          .doesNotHaveDuplicates();
    }

    // RFC 8216 §4.3.4.2: a STREAM-INF's SUBTITLES value names the GROUP-ID of an EXT-X-MEDIA tag
    // whose TYPE is SUBTITLES.
    @Test
    @DisplayName(
        "Should name a subtitle rendition group on every STREAM-INF when the session has subtitle renditions (§4.3.4.2)")
    void shouldNameASubtitleRenditionGroupOnEveryStreamInfWhenTheSessionHasSubtitleRenditions() {
      var multivariant = service.generateMultivariantPlaylist(sessionWithSubtitles(30), TOKEN);
      var groups =
          subtitleRenditionLines(multivariant).stream()
              .map(line -> attributesOf(line).get("GROUP-ID"))
              .toList();

      assertThat(multivariant.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
          .isNotEmpty()
          .allSatisfy(line -> assertThat(groups).contains(attributesOf(line).get("SUBTITLES")));
    }

    // A full and a forced English track of one extraction attempt.
    private static StreamSession sessionWithSubtitles(int durationSeconds) {
      return StreamSessionFixture.sessionWithDurationBuilder(durationSeconds)
          .transcodeDecision(StreamSessionFixture.fullTranscodeDecision("h264"))
          .subtitles(
              StreamSessionSubtitles.of(
                  UUID.randomUUID(),
                  List.of(
                      englishRendition(0, "English").build(),
                      englishRendition(1, "English Forced").forced(true).build())))
          .build();
    }

    private static SubtitleRendition.SubtitleRenditionBuilder englishRendition(
        int trackNumber, String name) {
      return SubtitleRendition.builder()
          .trackNumber(trackNumber)
          .name(new RenditionName(name, Set.of()))
          .languageTag(Optional.of("en"));
    }
  }

  /** Minimal parser over the media playlist text Streamarr produces, for spec assertions. */
  private record MediaPlaylist(List<String> lines) {

    private static final Pattern EXTINF = Pattern.compile("^#EXTINF:([0-9.]+),.*$");
    private static final Pattern MAP_URI = Pattern.compile("^#EXT-X-MAP:URI=\"([^\"]*)\".*$");

    static MediaPlaylist parse(String raw) {
      return new MediaPlaylist(raw.lines().toList());
    }

    String firstLine() {
      return lines.getFirst();
    }

    OptionalInt version() {
      return intTag("#EXT-X-VERSION:");
    }

    OptionalInt targetDuration() {
      return intTag("#EXT-X-TARGETDURATION:");
    }

    boolean hasMediaSequence() {
      return lines.stream().anyMatch(line -> line.startsWith("#EXT-X-MEDIA-SEQUENCE:"));
    }

    boolean hasPlaylistTypeVod() {
      return lines.contains("#EXT-X-PLAYLIST-TYPE:VOD");
    }

    boolean endsWithEndList() {
      return lines.getLast().equals("#EXT-X-ENDLIST");
    }

    boolean hasMap() {
      return lines.stream().anyMatch(line -> line.startsWith("#EXT-X-MAP:"));
    }

    Optional<String> mapUri() {
      return lines.stream()
          .map(MAP_URI::matcher)
          .filter(Matcher::matches)
          .map(matcher -> matcher.group(1))
          .findFirst();
    }

    List<Double> extinfDurations() {
      return lines.stream()
          .map(EXTINF::matcher)
          .filter(Matcher::matches)
          .map(matcher -> Double.parseDouble(matcher.group(1)))
          .toList();
    }

    /** Lowest EXT-X-VERSION the tags actually present require, per RFC 8216 §7. */
    int requiredVersion() {
      var required = 1;
      if (lines.stream().anyMatch(line -> line.startsWith("#EXTINF:") && line.contains("."))) {
        required = Math.max(required, 3);
      }
      if (hasMap()) {
        required = Math.max(required, 6);
      }
      return required;
    }

    private OptionalInt intTag(String prefix) {
      return lines.stream()
          .filter(line -> line.startsWith(prefix))
          .mapToInt(line -> Integer.parseInt(line.substring(prefix.length()).trim()))
          .findFirst();
    }
  }

  /** Minimal parser over the multivariant playlist text Streamarr produces. */
  private record MultivariantPlaylist(List<StreamInf> streamInfs) {

    static MultivariantPlaylist parse(String raw) {
      var streamInfs =
          raw.lines()
              .filter(line -> line.startsWith("#EXT-X-STREAM-INF:"))
              .map(StreamInf::parse)
              .toList();
      return new MultivariantPlaylist(streamInfs);
    }
  }

  private record StreamInf(OptionalLong bandwidth, OptionalLong averageBandwidth, String line) {

    private static final Pattern BANDWIDTH = Pattern.compile("(?<![-A-Z])BANDWIDTH=(\\d+)");
    private static final Pattern AVERAGE_BANDWIDTH = Pattern.compile("AVERAGE-BANDWIDTH=(\\d+)");
    private static final Pattern HDR_VIDEO_RANGE = Pattern.compile("VIDEO-RANGE=(PQ|HLG)(,|$)");
    private static final Pattern FRAME_RATE = Pattern.compile("FRAME-RATE=\\d+\\.\\d{3}(,|$)");

    static StreamInf parse(String line) {
      return new StreamInf(match(BANDWIDTH, line), match(AVERAGE_BANDWIDTH, line), line);
    }

    boolean announcesHdrOrSupplementalCodec() {
      return HDR_VIDEO_RANGE.matcher(line).find() || line.contains("SUPPLEMENTAL-CODECS=");
    }

    boolean hasFrameRate() {
      return FRAME_RATE.matcher(line).find();
    }

    private static OptionalLong match(Pattern pattern, String line) {
      var matcher = pattern.matcher(line);
      if (!matcher.find()) {
        return OptionalLong.empty();
      }
      return OptionalLong.of(Long.parseLong(matcher.group(1)));
    }
  }

  private static StreamSession copySession(VideoDynamicRange range, FrameRateRule rule) {
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .codecFamily(Optional.of(ProbedCodecFamily.HEVC))
            .codecString(Optional.of("hvc1.2.4.L150.B0"))
            .bitDepth(OptionalInt.of(10))
            .dynamicRange(range)
            .frameRateRule(rule);
    return StreamSessionFixture.copySessionBuilder(
            StreamSessionFixture.defaultProbeBuilder()
                .videoCodec("hevc")
                .videoPlaybackFacts(Optional.of(facts.build()))
                .build())
        .build();
  }

  private static KeyframeKnowledge irregularKeyframes() {
    return new KeyframeKnowledge.Known(
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(1_000)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(
                List.of(
                    new KeyframePosition(0, 0),
                    new KeyframePosition(8_500, 8_500),
                    new KeyframePosition(12_000, 12_000)))
            .build());
  }
}
