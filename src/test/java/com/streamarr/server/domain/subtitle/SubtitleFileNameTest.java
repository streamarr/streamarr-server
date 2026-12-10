package com.streamarr.server.domain.subtitle;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Subtitle file name")
class SubtitleFileNameTest {

  private static final String MEDIA_FILE = "Movie.mkv";
  private static final Optional<String> ENGLISH = Optional.of("en");

  @ParameterizedTest(name = "{0}")
  @MethodSource("namesAndWhatTheySay")
  @DisplayName(
      "Should read the language, title and flags when the subtitle file's name carries the media"
          + " file's base name")
  void shouldReadTheLanguageTitleAndFlagsWhenTheSubtitleFilesNameCarriesTheMediaFilesBaseName(
      NameCase nameCase) {
    assertThat(SubtitleFileName.belongingTo(nameCase.mediaFile(), nameCase.subtitleFile()))
        .contains(nameCase.says().build());
  }

  static Stream<Arguments> namesAndWhatTheySay() {
    return Stream.of(
        nameCase("the base name alone", "Movie.srt", SubtitleFileName.builder()),
        nameCase(
            "a two-letter language code",
            "Movie.en.srt",
            SubtitleFileName.builder().language(ENGLISH)),
        nameCase(
            "a three-letter language code and the forced token",
            "Movie.eng.forced.srt",
            SubtitleFileName.builder().language(Optional.of("eng")).isForced(true)),
        nameCase(
            "an English language name",
            "Movie.French.ass",
            SubtitleFileName.builder().language(Optional.of("fr"))),
        nameCase(
            "the code of a language outside the table that Java has locale data for",
            "Movie.ckb.srt",
            SubtitleFileName.builder().language(Optional.of("ckb"))),
        nameCase(
            "the English name of a language outside the table that Java has locale data for",
            "Movie.Central Kurdish.srt",
            SubtitleFileName.builder().language(Optional.of("ckb"))),
        nameCase(
            "the code of a language that Java has no locale data for, which is an English word",
            "Movie.alt.srt",
            SubtitleFileName.builder().title(Optional.of("alt"))),
        nameCase(
            "a language tag with a region",
            "Movie.pt-BR.vtt",
            SubtitleFileName.builder().language(Optional.of("pt-BR"))),
        nameCase(
            "a language tag with a script",
            "Movie.sr-Latn.srt",
            SubtitleFileName.builder().language(Optional.of("sr-Latn"))),
        nameCase(
            "a hyphenated title word that begins with a language code",
            "Movie.in-depth.Commentary.en.srt",
            SubtitleFileName.builder().language(ENGLISH).title(Optional.of("in-depth Commentary"))),
        nameCase(
            "a language tag with a script that is a variant of the table",
            "Movie.zh-Hant.srt",
            SubtitleFileName.builder().language(Optional.of("zh-Hant"))),
        nameCase(
            "a language tag with a script and a region",
            "Movie.zh-Hant-TW.srt",
            SubtitleFileName.builder().language(Optional.of("zh-Hant-TW"))),
        nameCase(
            "a language tag with a script that is no Unicode script",
            "Movie.ja-Jpan.srt",
            SubtitleFileName.builder().language(Optional.of("ja-Jpan"))),
        nameCase(
            "a language tag with a Unicode script that Java's locale data writes no language in",
            "Movie.mn-Mong.srt",
            SubtitleFileName.builder().language(Optional.of("mn-Mong"))),
        nameCase(
            "a language tag with a three-digit area",
            "Movie.es-419.srt",
            SubtitleFileName.builder().language(Optional.of("es-419"))),
        nameCase(
            "a hyphenated title word whose second part has the length of a script",
            "Movie.in-full.Commentary.en.srt",
            SubtitleFileName.builder().language(ENGLISH).title(Optional.of("in-full Commentary"))),
        nameCase(
            "a hyphenated title word whose second part has the length of a region",
            "Movie.no-go.Scenes.en.srt",
            SubtitleFileName.builder().language(ENGLISH).title(Optional.of("no-go Scenes"))),
        nameCase(
            "a second language token, which sets nothing and joins no title",
            "Movie.en.French.forced.srt",
            SubtitleFileName.builder().language(ENGLISH).isForced(true)),
        nameCase(
            "the default token",
            "Movie.default.de.ssa",
            SubtitleFileName.builder().language(Optional.of("de")).isDefault(true)),
        nameCase(
            "the sdh token",
            "Movie.en.sdh.srt",
            SubtitleFileName.builder().language(ENGLISH).hearingImpaired(true)),
        nameCase(
            "the cc token",
            "Movie.en.cc.srt",
            SubtitleFileName.builder().language(ENGLISH).hearingImpaired(true)),
        nameCase(
            "the hi token, which is a flag and not the code of Hindi",
            "Movie.hi.srt",
            SubtitleFileName.builder().hearingImpaired(true)),
        nameCase(
            "tokens and an extension in another letter case",
            "movie.ENG.Forced.SRT",
            SubtitleFileName.builder().language(Optional.of("ENG")).isForced(true)),
        nameCase(
            "tokens that name neither a language nor a flag",
            "Movie.Signs.and.Songs.en.ass",
            SubtitleFileName.builder().language(ENGLISH).title(Optional.of("Signs and Songs"))),
        Arguments.of(
            Named.of(
                "a media file whose base name holds dots",
                NameCase.builder()
                    .mediaFile("Movie.2026.1080p.mkv")
                    .subtitleFile("Movie.2026.1080p.fr.srt")
                    .says(SubtitleFileName.builder().language(Optional.of("fr")))
                    .build())));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "Movie Extended.en.srt",
        "Moviegoer.srt",
        "Other.en.srt",
        "Movie.en.txt",
        "Movie.en.sub",
        "Movie.mkv",
        "Movie.en.srt.part"
      })
  @DisplayName(
      "Should read nothing when the subtitle file's name does not carry the media file's base name"
          + " and a text subtitle extension")
  void shouldReadNothingWhenTheNameDoesNotCarryTheBaseNameAndATextSubtitleExtension(
      String subtitleFile) {
    assertThat(SubtitleFileName.belongingTo(MEDIA_FILE, subtitleFile)).isEmpty();
  }

  @ParameterizedTest(name = "{0} is a subtitle file: {1}")
  @CsvSource({
    "Movie.srt, true",
    "Movie.en.ASS, true",
    "Movie.ssa, true",
    "Movie.fr.vtt, true",
    "Movie.sub, false",
    "Movie.idx, false",
    "Movie.mkv, false",
    "srt, false"
  })
  @DisplayName("Should tell a text subtitle file by its extension")
  void shouldTellATextSubtitleFileByItsExtension(String fileName, boolean subtitleFile) {
    assertThat(SubtitleFileName.isSubtitleFileName(fileName)).isEqualTo(subtitleFile);
  }

  private static Arguments nameCase(
      String name, String subtitleFile, SubtitleFileName.SubtitleFileNameBuilder says) {
    return Arguments.of(
        Named.of(
            name,
            NameCase.builder()
                .mediaFile(MEDIA_FILE)
                .subtitleFile(subtitleFile)
                .says(says)
                .build()));
  }

  /** A media file's name, the name of a subtitle file beside it, and what that name says. */
  @Builder
  private record NameCase(
      String mediaFile, String subtitleFile, SubtitleFileName.SubtitleFileNameBuilder says) {}
}
