package com.streamarr.server.services.streaming.playlist;

import static com.streamarr.server.fixtures.StreamSessionFixture.copySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.support.HlsPlaylistLines.subtitleRenditionLines;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.RenditionCharacteristic;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.support.HlsPlaylistLines;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The HLS playlists of a stream session's subtitle renditions (ADR 0097): one {@code EXT-X-MEDIA}
 * line for each rendition in the {@code subs} group, and a WebVTT media playlist whose segments
 * follow the video's media segments.
 */
@Tag("UnitTest")
@DisplayName("HLS Subtitle Playlist Tests")
class HlsSubtitlePlaylistTest {

  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private static final String TOKEN = "test-token";
  private static final UUID PLAYBACK_SESSION_ID =
      UUID.fromString("5e474efa-df47-407a-9716-b97fb2f04e12");
  private static final String QUERY = "ps=" + PLAYBACK_SESSION_ID + "&t=" + TOKEN;
  private static final String SDH_CHARACTERISTICS =
      "\"public.accessibility.transcribes-spoken-dialog,"
          + "public.accessibility.describes-music-and-sound\"";

  private final HlsPlaylistService service =
      new HlsPlaylistService(PROPERTIES, UploadBudgetFixture.OFF);

  @ParameterizedTest(name = "{0}")
  @MethodSource("renditionsAndTheirAttributes")
  @DisplayName("Should write each attribute of a subtitle rendition when the group lists it")
  void shouldWriteEachAttributeOfASubtitleRenditionWhenTheGroupListsIt(RenditionCase rendition) {
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(rendition.rendition())))
            .build();

    var multivariant = service.generateMultivariantPlaylist(session, TOKEN);

    assertThat(subtitleRenditionLines(multivariant))
        .singleElement()
        .extracting(HlsPlaylistLines::attributesOf)
        .isEqualTo(rendition.attributes());
  }

  static Stream<Arguments> renditionsAndTheirAttributes() {
    return Stream.of(
        renditionCase(
            "a track with a language",
            rendition(0, "English").languageTag(Optional.of("en")),
            attributes(
                entry("NAME", "\"English\""),
                entry("LANGUAGE", "\"en\""),
                entry("AUTOSELECT", "NO"),
                entry("URI", "\"subtitles/0/stream.m3u8?" + QUERY + "\""))),
        renditionCase(
            "a forced track",
            rendition(3, "English Forced").languageTag(Optional.of("en")).forced(true),
            attributes(
                entry("NAME", "\"English Forced\""),
                entry("LANGUAGE", "\"en\""),
                entry("FORCED", "YES"),
                entry("AUTOSELECT", "YES"),
                entry("URI", "\"subtitles/3/stream.m3u8?" + QUERY + "\""))),
        renditionCase(
            "an SDH track",
            rendition(1, "English SDH")
                .name(
                    new RenditionName(
                        "English SDH",
                        Set.of(
                            RenditionCharacteristic.DESCRIBES_MUSIC_AND_SOUND,
                            RenditionCharacteristic.TRANSCRIBES_SPOKEN_DIALOG)))
                .languageTag(Optional.of("en")),
            attributes(
                entry("NAME", "\"English SDH\""),
                entry("LANGUAGE", "\"en\""),
                entry("AUTOSELECT", "NO"),
                entry("CHARACTERISTICS", SDH_CHARACTERISTICS),
                entry("URI", "\"subtitles/1/stream.m3u8?" + QUERY + "\""))),
        renditionCase(
            "a track without a language",
            rendition(2, "Signs and Songs"),
            attributes(
                entry("NAME", "\"Signs and Songs\""),
                entry("AUTOSELECT", "NO"),
                entry("URI", "\"subtitles/2/stream.m3u8?" + QUERY + "\""))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionsWithSubtitleRenditions")
  @DisplayName("Should name the subtitle group on every variant when the session has renditions")
  void shouldNameTheSubtitleGroupOnEveryVariantWhenTheSessionHasRenditions(
      StreamSession.StreamSessionBuilder session) {
    var multivariant =
        service.generateMultivariantPlaylist(
            session
                .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), twoRenditions()))
                .build(),
            TOKEN);

    assertThat(multivariant.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains(",SUBTITLES=\"subs\""));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionsWithSubtitleRenditions")
  @DisplayName(
      "Should declare no closed captions on every variant when a rendition serves a video stream's"
          + " captions")
  void shouldDeclareNoClosedCaptionsOnEveryVariantWhenARenditionServesAVideoStreamsCaptions(
      StreamSession.StreamSessionBuilder session) {
    var renditions =
        List.of(
            rendition(0, "English").build(),
            rendition(1, "English SDH").videoStreamCaptions(true).build());

    var multivariant =
        service.generateMultivariantPlaylist(
            session.subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), renditions)).build(),
            TOKEN);

    assertThat(multivariant.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")))
        .isNotEmpty()
        .allSatisfy(line -> assertThat(line).contains(",CLOSED-CAPTIONS=NONE"));
  }

  static Stream<Arguments> sessionsWithSubtitleRenditions() {
    return Stream.of(
        Arguments.of(Named.of("a copy", copyOfUnevenKeyframes())),
        Arguments.of(Named.of("an encoded ladder", defaultLadderSessionBuilder())));
  }

  @Test
  @DisplayName("Should write no subtitle group when the session has no subtitle rendition")
  void shouldWriteNoSubtitleGroupWhenTheSessionHasNoSubtitleRendition() {
    var session = copyOfUnevenKeyframes().build();

    var multivariant = service.generateMultivariantPlaylist(session, TOKEN);

    assertThat(multivariant).doesNotContain("TYPE=SUBTITLES", "SUBTITLES=");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionsAndTheirVideoVariants")
  @DisplayName(
      "Should list the video's segment durations and target duration when a subtitle playlist"
          + " follows the session")
  void shouldListTheVideosSegmentDurationsAndTargetDurationWhenASubtitlePlaylistFollowsTheSession(
      PlaylistCase playlistCase) {
    var session =
        playlistCase
            .session()
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), twoRenditions()))
            .build();
    var video = service.generateMediaPlaylist(session, playlistCase.videoVariant(), TOKEN);

    var subtitles = service.generateSubtitlePlaylist(session, TOKEN);

    assertThat(extinfSeconds(video))
        .usingElementComparator(BigDecimal::compareTo)
        .containsExactlyElementsOf(playlistCase.videoExtinfSeconds());
    assertThat(extinfSeconds(subtitles)).containsExactlyElementsOf(extinfSeconds(video));
    assertThat(tagLine(subtitles, "#EXT-X-TARGETDURATION:"))
        .isEqualTo(tagLine(video, "#EXT-X-TARGETDURATION:"));
  }

  // Keyframes at 0, 7 and 13 s open a copy's segments of 7, 6 and 7 s. An encode keeps the grid.
  static Stream<Arguments> sessionsAndTheirVideoVariants() {
    return Stream.of(
        playlistCase(
            "a copy whose keyframes stray from the grid",
            PlaylistCase.builder()
                .session(copyOfUnevenKeyframes())
                .videoVariant(StreamSession.defaultVariant())
                .videoExtinfSeconds(seconds(7, 6, 7))),
        playlistCase(
            "an encoded ladder",
            PlaylistCase.builder()
                .session(
                    defaultLadderSessionBuilder()
                        .mediaProbe(defaultProbeBuilder().duration(Duration.ofSeconds(20)).build()))
                .videoVariant("480p")
                .videoExtinfSeconds(seconds(6, 6, 6, 2))));
  }

  @Test
  @DisplayName(
      "Should list each WebVTT segment without an initialization segment when the session has"
          + " renditions")
  void shouldListEachWebVttSegmentWithoutAnInitializationSegmentWhenTheSessionHasRenditions() {
    var session =
        copyOfUnevenKeyframes()
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), twoRenditions()))
            .build();

    var subtitles = service.generateSubtitlePlaylist(session, TOKEN);

    assertThat(subtitles.lines().filter(line -> !line.isBlank() && !line.startsWith("#")))
        .containsExactly("segment0.vtt?" + QUERY, "segment1.vtt?" + QUERY, "segment2.vtt?" + QUERY);
    assertThat(subtitles)
        .startsWith("#EXTM3U\n")
        .contains("#EXT-X-PLAYLIST-TYPE:VOD\n", "#EXT-X-MEDIA-SEQUENCE:0\n")
        .doesNotContain("#EXT-X-MAP")
        .endsWith("#EXT-X-ENDLIST\n");
  }

  // A copy of 20 s of video whose keyframes sit at 0, 7 and 13 s.
  private static StreamSession.StreamSessionBuilder copyOfUnevenKeyframes() {
    return copySessionBuilder(
            defaultProbeBuilder()
                .duration(Duration.ofSeconds(20))
                .keyframes(
                    ProbeFixture.keyframesAt(
                        Duration.ZERO, Duration.ofSeconds(7), Duration.ofSeconds(13)))
                .build())
        .playbackSessionId(PLAYBACK_SESSION_ID);
  }

  private static List<SubtitleRendition> twoRenditions() {
    return List.of(
        rendition(0, "English").languageTag(Optional.of("en")).build(),
        rendition(1, "French").languageTag(Optional.of("fr")).build());
  }

  private static SubtitleRendition.SubtitleRenditionBuilder rendition(
      int trackNumber, String name) {
    return SubtitleRendition.builder()
        .trackNumber(trackNumber)
        .name(new RenditionName(name, Set.of()))
        .languageTag(Optional.empty());
  }

  // The attributes that every subtitle rendition carries, then these.
  @SafeVarargs
  private static Map<String, String> attributes(Map.Entry<String, String>... these) {
    var attributes = new LinkedHashMap<String, String>();
    attributes.put("TYPE", "SUBTITLES");
    attributes.put("GROUP-ID", "\"subs\"");
    Stream.of(these).forEach(attribute -> attributes.put(attribute.getKey(), attribute.getValue()));
    return attributes;
  }

  private static Arguments renditionCase(
      String name, SubtitleRendition.SubtitleRenditionBuilder rendition, Map<String, String> want) {
    return Arguments.of(
        Named.of(
            name, RenditionCase.builder().rendition(rendition.build()).attributes(want).build()));
  }

  private static Arguments playlistCase(String name, PlaylistCase.PlaylistCaseBuilder playlist) {
    return Arguments.of(Named.of(name, playlist.build()));
  }

  private static List<BigDecimal> seconds(int... values) {
    return Arrays.stream(values).mapToObj(BigDecimal::valueOf).toList();
  }

  private static List<BigDecimal> extinfSeconds(String playlist) {
    return playlist
        .lines()
        .filter(line -> line.startsWith("#EXTINF:"))
        .map(line -> new BigDecimal(line.substring("#EXTINF:".length(), line.indexOf(','))))
        .toList();
  }

  private static String tagLine(String playlist, String tag) {
    return playlist.lines().filter(line -> line.startsWith(tag)).findFirst().orElseThrow();
  }

  /** A subtitle rendition and the attributes of its {@code EXT-X-MEDIA} line. */
  @Builder
  private record RenditionCase(SubtitleRendition rendition, Map<String, String> attributes) {}

  /** A session, the video variant whose media playlist it follows, and that playlist's EXTINFs. */
  @Builder
  private record PlaylistCase(
      StreamSession.StreamSessionBuilder session,
      String videoVariant,
      List<BigDecimal> videoExtinfSeconds) {}
}
