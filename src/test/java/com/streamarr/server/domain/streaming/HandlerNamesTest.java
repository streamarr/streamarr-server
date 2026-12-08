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

  // The probe stores no handler type, so a name that equals any handler type counts as generic (the
  // user's decision of 2026-12-07).
  @ParameterizedTest
  @MethodSource("handlerTypes")
  @DisplayName(
      "Should treat a handler name as generic when it equals a four-character handler type")
  void shouldTreatAHandlerNameAsGenericWhenItEqualsAFourCharacterHandlerType(String handlerName) {
    assertThat(HandlerNames.isGeneric(handlerName)).isTrue();
  }

  static Stream<String> handlerTypes() {
    // Every code in the MP4 Registration Authority's handler registry
    // (https://mp4ra.org/registered-types/handlers).
    var registered =
        Stream.of(
            "3gsd", "auxv", "avmd", "clcp", "cpad", "crsm", "dmbd", "dtva", "dvmd", "fdsm", "gesm",
            "GRAP", "hint", "hpix", "ID32", "ipdc", "ipsm", "m7sm", "meta", "mjsm", "mp21", "mp7b",
            "mp7t", "mpd ", "mpdl", "MPEG", "musi", "nrtm", "null", "ocsm", "odsm", "pict", "qd3d",
            "sbtl", "sdsm", "skmm", "smhr", "soun", "sprt", "strm", "subt", "text", "tmcd", "twen",
            "uri ", "vide", "volv", "hapt", "nnet");
    // The QuickTime handler and media types that the registry leaves out. Apple's QuickTime File
    // Format documentation (https://developer.apple.com/documentation/quicktime-file-format) names
    // the handler component types, the alias data handler, the metadata handler and the QuickTime
    // VR
    // tracks. The QuickTime 7 headers of the Mac OS X 10.6 SDK list the legacy types: the handler
    // and media type enums of Movies.h and the track types of QuickTimeVR.h.
    var quickTime =
        Stream.of(
            "mhlr", "dhlr", "alis", "mdta", "qtvr", "pano", "obje", "gnrc", "flsh", "moov", "skin",
            "hndl", "ptr ", "rsrc", "url ", "wire", "qtz ", "tc64", "STpn", "stna");
    // The types FFmpeg's MP4 muxer writes that neither source lists.
    var ffmpeg = Stream.of("subp", "mdir");
    return Stream.of(registered, quickTime, ffmpeg).flatMap(types -> types);
  }

  // A track's written name is stripped before this rule sees it, so a handler type that ends in a
  // space arrives without it.
  @ParameterizedTest
  @ValueSource(strings = {"mpd", "uri", "url", "ptr", "qtz"})
  @DisplayName(
      "Should treat a handler name as generic when it equals a handler type without its end space")
  void shouldTreatAHandlerNameAsGenericWhenItEqualsAHandlerTypeWithoutItsEndSpace(
      String handlerName) {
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
