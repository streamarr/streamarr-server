package com.streamarr.server.domain.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Handler Names Tests")
class HandlerNamesTest {

  // Issues #60 and #503 and ADR 0043 (handler names): FFmpeg 8.1's MP4 muxer (libavformat/movenc.c)
  // writes these names when a stream has no handler name of its own.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "SoundHandler",
        "VideoHandler",
        "SubtitleHandler",
        "ClosedCaptionHandler",
        "PictureHandler",
        "DataHandler",
        "HintHandler",
        "TimeCodeHandler"
      })
  @DisplayName("Should treat a handler name as generic when FFmpeg's MP4 muxer writes it")
  void shouldTreatAHandlerNameAsGenericWhenFfmpegsMp4MuxerWritesIt(String handlerName) {
    assertThat(HandlerNames.isGeneric(handlerName)).isTrue();
  }

  // MediaInfo's rule treats a name as generic when it contains "Handler" or " handler", or starts
  // with one of its localized prefixes. One name for each.
  @ParameterizedTest
  @MethodSource("namesThatMediaInfosRuleLeavesOut")
  @DisplayName("Should treat a handler name as generic when MediaInfo's rule leaves it out")
  void shouldTreatAHandlerNameAsGenericWhenMediaInfosRuleLeavesItOut(String handlerName) {
    assertThat(HandlerNames.isGeneric(handlerName)).isTrue();
  }

  static Stream<Named<String>> namesThatMediaInfosRuleLeavesOut() {
    return Stream.of(
        Named.of("contains Handler", "L-SMASH Audio Handler"),
        Named.of("contains a lower-case handler", "Apple Sound Media handler"),
        Named.of("French prefix", "Gestionnaire de média son Apple"),
        Named.of("Module prefix", "Module de média son Apple"),
        Named.of("Spanish prefix", "Gestor de medios de sonido de Apple"),
        Named.of("Italian prefix", "Procedura di gestione media audio Apple"));
  }

  // MediaInfo's rule misses these two: Apple's capture and export write the first, and YouTube's
  // MP4 files carry the second.
  @ParameterizedTest
  @ValueSource(strings = {"Core Media Audio", "ISO Media file produced by Google Inc."})
  @DisplayName("Should treat a handler name as generic when MediaInfo's rule misses it")
  void shouldTreatAHandlerNameAsGenericWhenMediaInfosRuleMissesIt(String handlerName) {
    assertThat(HandlerNames.isGeneric(handlerName)).isTrue();
  }

  // The probe stores no handler type, so a name that equals any ISO base media or QuickTime handler
  // type counts as generic (the user's decision of 2026-12-07).
  @ParameterizedTest
  @ValueSource(
      strings = {
        "soun", "vide", "sbtl", "text", "subt", "subp", "clcp", "hint", "tmcd", "meta", "data",
        "pict", "auxv", "mdir", "mdta", "odsm", "sdsm"
      })
  @DisplayName(
      "Should treat a handler name as generic when it equals a four-character handler type")
  void shouldTreatAHandlerNameAsGenericWhenItEqualsAFourCharacterHandlerType(String handlerName) {
    assertThat(HandlerNames.isGeneric(handlerName)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "English",
        "Commentary",
        "Descriptive audio",
        "English SDH",
        "Director's Commentary",
        "main"
      })
  @DisplayName("Should keep a handler name when someone wrote it for the track")
  void shouldKeepAHandlerNameWhenSomeoneWroteItForTheTrack(String handlerName) {
    assertThat(HandlerNames.isGeneric(handlerName)).isFalse();
  }
}
