package com.streamarr.server.services.streaming.playlist;

import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecision;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playlist Stream URL Tests")
class PlaylistStreamUrlTest {

  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private static final String TOKEN = "playback-token";
  private static final Pattern URI_ATTRIBUTE = Pattern.compile("URI=\"([^\"]+)\"");

  private final HlsPlaylistService service =
      new HlsPlaylistService(PROPERTIES, UploadBudgetFixture.OFF);

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessions")
  @DisplayName(
      "Should carry the playback session ID and the playback token on every URI when the server"
          + " writes the multivariant playlist")
  void
      shouldCarryThePlaybackSessionIdAndThePlaybackTokenOnEveryUriWhenTheServerWritesTheMultivariant(
          StreamSession.StreamSessionBuilder builder) {
    var session = builder.build();

    var multivariant = service.generateMultivariantPlaylist(session, TOKEN);

    assertThat(urisOf(multivariant))
        .anyMatch(uri -> uri.startsWith("audio/"))
        .anyMatch(uri -> uri.startsWith("subtitles/"))
        .anyMatch(uri -> !uri.startsWith("audio/") && !uri.startsWith("subtitles/"))
        .allSatisfy(uri -> assertThat(queryOf(uri)).isEqualTo(queryOf(session)));
  }

  static Stream<Arguments> sessions() {
    return Stream.of(
        Arguments.of(Named.of("an encoded ladder", encodedLadder())),
        Arguments.of(
            Named.of(
                "a copy", withRenditions(defaultSessionBuilder(), remuxDecision().toBuilder()))));
  }

  @Test
  @DisplayName(
      "Should carry the playback session ID and the playback token on every URI when the server"
          + " writes a media, audio rendition or subtitle playlist")
  void
      shouldCarryThePlaybackSessionIdAndThePlaybackTokenOnEveryUriWhenTheServerWritesAMediaPlaylist() {
    var session = encodedLadder().build();

    var playlists =
        List.of(
            service.generateMediaPlaylist(session, "480p", TOKEN),
            service.generateAudioRenditionPlaylist(session, TOKEN),
            service.generateSubtitlePlaylist(session, TOKEN));

    assertThat(playlists)
        .hasSize(3)
        .allSatisfy(playlist ->
            assertThat(urisOf(playlist))
                .hasSizeGreaterThan(1)
                .allSatisfy(uri -> assertThat(queryOf(uri)).isEqualTo(queryOf(session))));
  }

  private static StreamSession.StreamSessionBuilder encodedLadder() {
    return withRenditions(defaultLadderSessionBuilder(), fullTranscodeDecision("h264").toBuilder());
  }

  // Two audio renditions on streams 1 and 2, and one subtitle rendition.
  private static StreamSession.StreamSessionBuilder withRenditions(
      StreamSession.StreamSessionBuilder builder,
      TranscodeDecision.TranscodeDecisionBuilder decision) {
    var probe =
        defaultProbeBuilder()
            .streams(
                List.of(
                    audioStreamBuilder("aac").index(1).language(Optional.of("eng")).build(),
                    audioStreamBuilder("aac").index(2).language(Optional.of("fre")).build()))
            .build();
    var audio =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(1)
            .renditions(
                List.of(
                    new AudioRendition(1, AudioDecision.stereoAac()),
                    new AudioRendition(2, AudioDecision.stereoAac())))
            .replacementAudioTrackStreamIndexes(List.of())
            .build();
    var subtitle =
        SubtitleRendition.builder()
            .trackNumber(0)
            .name(new RenditionName("English", Set.of()))
            .languageTag(Optional.of("en"))
            .build();
    return builder
        .mediaProbe(probe)
        .transcodeDecision(decision.audioDelivery(audio).build())
        .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(subtitle)));
  }

  private static List<String> urisOf(String playlist) {
    var lines = playlist.lines().filter(line -> !line.isBlank()).toList();
    var plain = lines.stream().filter(line -> !line.startsWith("#"));
    var attributes =
        lines.stream().flatMap(line -> URI_ATTRIBUTE.matcher(line).results().map(m -> m.group(1)));
    return Stream.concat(plain, attributes).toList();
  }

  private static String queryOf(String uri) {
    return uri.substring(uri.indexOf('?') + 1);
  }

  private static String queryOf(StreamSession session) {
    return "ps=" + session.getPlaybackSessionId() + "&t=" + TOKEN;
  }
}
