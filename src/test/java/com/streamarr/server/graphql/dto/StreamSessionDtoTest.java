package com.streamarr.server.graphql.dto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.graphql.dto.StreamSessionDto.DirectPlayStreamSession;
import com.streamarr.server.graphql.dto.StreamSessionDto.Font;
import com.streamarr.server.graphql.dto.StreamSessionDto.HlsStreamSession;
import com.streamarr.server.graphql.dto.StreamSessionDto.OriginalDocument;
import com.streamarr.server.graphql.dto.StreamSessionDto.PgsTrack;
import com.streamarr.server.graphql.dto.StreamSessionDto.SubtitleTrack;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Stream Session DTO Tests")
class StreamSessionDtoTest {

  private static final String SIGNED_DECISIONS = "signed-decisions-sentinel";
  private static final String TOKEN = "playback-token-sentinel";
  private static final String SESSION_ID = "0b0f6f0e-5c1e-4a53-9a39-3f1f3f5e7a11";
  private static final String STREAM_ROOT =
      "/api/stream/" + SESSION_ID + "/" + SIGNED_DECISIONS + "/";
  private static final String STREAM_URL = STREAM_ROOT + "multivariant.m3u8?t=" + TOKEN;
  private static final String ORIGINAL_URL = STREAM_ROOT + "subtitles/0/original?t=" + TOKEN;
  private static final String FONT_URL = STREAM_ROOT + "fonts/7?t=" + TOKEN;

  @ParameterizedTest(name = "{0}")
  @MethodSource("renderingsOfValuesThatCarryAUrl")
  @DisplayName(
      "Should omit the signed decisions and the playback token when a value that carries a URL is"
          + " rendered as text")
  void shouldOmitTheSignedDecisionsAndThePlaybackTokenWhenAValueThatCarriesAUrlIsRenderedAsText(
      String rendered) {
    assertThat(rendered)
        .contains("REDACTED")
        .doesNotContain(SIGNED_DECISIONS)
        .doesNotContain(TOKEN);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("renderingsWithTheirPlainFields")
  @DisplayName("Should keep the plain fields readable when a value that carries a URL is rendered")
  void shouldKeepThePlainFieldsReadableWhenAValueThatCarriesAUrlIsRendered(
      String rendered, List<String> plainFields) {
    assertThat(rendered).contains(plainFields).doesNotContain("%s");
  }

  private static Stream<Named<String>> renderingsOfValuesThatCarryAUrl() {
    return Stream.of(
        named("an original document", originalDocument().toString()),
        named("a font", fontBuilder().build().toString()),
        named("a font's builder", fontBuilder().toString()),
        named("a subtitle track", trackBuilder().build().toString()),
        named("a subtitle track's builder", trackBuilder().toString()),
        named("a PGS track", pgsTrack().toString()),
        named("an HLS stream session", hlsSessionBuilder().build().toString()),
        named("an HLS stream session's builder", hlsSessionBuilder().toString()),
        named("a direct-play stream session", directPlaySessionBuilder().build().toString()),
        named("a direct-play stream session's builder", directPlaySessionBuilder().toString()));
  }

  private static Stream<Arguments> renderingsWithTheirPlainFields() {
    return Stream.of(
        arguments(named("an original document", originalDocument().toString()), List.of("ASS")),
        arguments(named("a PGS track", pgsTrack().toString()), List.of("position=2", "PGS")),
        arguments(
            named("a font", fontBuilder().build().toString()),
            List.of("Example Serif Bold.otf", "font/otf")),
        arguments(
            named("a font's builder", fontBuilder().toString()),
            List.of("Example Serif Bold.otf", "font/otf")),
        arguments(
            named("an HLS stream session", hlsSessionBuilder().build().toString()),
            List.of(SESSION_ID)),
        arguments(
            named("an HLS stream session's builder", hlsSessionBuilder().toString()),
            List.of(SESSION_ID)),
        arguments(
            named("a direct-play stream session", directPlaySessionBuilder().build().toString()),
            List.of(SESSION_ID)),
        arguments(
            named("a direct-play stream session's builder", directPlaySessionBuilder().toString()),
            List.of(SESSION_ID)));
  }

  private static OriginalDocument originalDocument() {
    return new OriginalDocument("ASS", ORIGINAL_URL);
  }

  private static Font.FontBuilder fontBuilder() {
    return Font.builder().fileName("Example Serif Bold.otf").mediaType("font/otf").url(FONT_URL);
  }

  private static SubtitleTrack.SubtitleTrackBuilder trackBuilder() {
    return SubtitleTrack.builder().number(0).name("English").originalDocument(originalDocument());
  }

  private static PgsTrack pgsTrack() {
    return new PgsTrack(2, new OriginalDocument("PGS", ORIGINAL_URL));
  }

  private static HlsStreamSession.HlsStreamSessionBuilder hlsSessionBuilder() {
    return HlsStreamSession.builder()
        .id(SESSION_ID)
        .streamUrl(STREAM_URL)
        .subtitleTracks(List.of(trackBuilder().build()))
        .pgsTracks(List.of(pgsTrack()))
        .fonts(List.of(fontBuilder().build()));
  }

  private static DirectPlayStreamSession.DirectPlayStreamSessionBuilder directPlaySessionBuilder() {
    return DirectPlayStreamSession.builder()
        .id(SESSION_ID)
        .streamUrl(STREAM_URL)
        .subtitleTracks(List.of(trackBuilder().build()))
        .pgsTracks(List.of(pgsTrack()))
        .fonts(List.of(fontBuilder().build()));
  }
}
