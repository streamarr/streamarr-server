package com.streamarr.server.domain.streaming;

import static com.streamarr.server.domain.streaming.RenditionCharacteristic.DESCRIBES_MUSIC_AND_SOUND;
import static com.streamarr.server.domain.streaming.RenditionCharacteristic.DESCRIBES_VIDEO;
import static com.streamarr.server.domain.streaming.RenditionCharacteristic.TRANSCRIBES_SPOKEN_DIALOG;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

// ADR 0114 is the specification, with issues #60 ("Names") and #503 (audio names).
@Tag("UnitTest")
@DisplayName("Rendition Names Tests")
class RenditionNamesTest {

  @Nested
  @DisplayName("Subtitle Rendition Names")
  class SubtitleRenditionNames {

    @Test
    @DisplayName("Should name a subtitle by its title when the title is unique in the group")
    void shouldNameASubtitleByItsTitleWhenTheTitleIsUniqueInTheGroup() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Signs and Songs")).build(),
              subtitle("eng").build());

      assertThat(names).containsExactly("Signs and Songs · SRT", "English · SRT");
    }

    @Test
    @DisplayName("Should name subtitles by language when two tracks share a title")
    void shouldNameSubtitlesByLanguageWhenTwoTracksShareATitle() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Full")).build(),
              subtitle("fre").title(Optional.of("Full")).build());

      assertThat(names).containsExactly("English · SRT", "French · SRT");
    }

    @Test
    @DisplayName("Should name a subtitle by its handler name when it has no title")
    void shouldNameASubtitleByItsHandlerNameWhenItHasNoTitle() {
      var names =
          subtitleNames(
              subtitle("eng").handlerName(Optional.of("Signs and Songs")).build(),
              subtitle("eng").build());

      assertThat(names).containsExactly("Signs and Songs · SRT", "English · SRT");
    }

    @Test
    @DisplayName("Should name a subtitle by its language when its only handler name is generic")
    void shouldNameASubtitleByItsLanguageWhenItsOnlyHandlerNameIsGeneric() {
      var names =
          subtitleNames(subtitle("eng").handlerName(Optional.of("SubtitleHandler")).build());

      assertThat(names).containsExactly("English · SRT");
    }

    @Test
    @DisplayName("Should name a subtitle by its handler name when its title is blank")
    void shouldNameASubtitleByItsHandlerNameWhenItsTitleIsBlank() {
      var names =
          subtitleNames(
              subtitle("eng")
                  .title(Optional.of("  "))
                  .handlerName(Optional.of("Signs and Songs"))
                  .build());

      assertThat(names).containsExactly("Signs and Songs · SRT");
    }

    @Test
    @DisplayName("Should trim the spaces around a title when the title names the subtitle")
    void shouldTrimTheSpacesAroundATitleWhenTheTitleNamesTheSubtitle() {
      var names = subtitleNames(subtitle("eng").title(Optional.of("  Signs and Songs ")).build());

      assertThat(names).containsExactly("Signs and Songs · SRT");
    }

    @Test
    @DisplayName("Should add Forced to the language when an untitled track is forced")
    void shouldAddForcedToTheLanguageWhenAnUntitledTrackIsForced() {
      var names =
          subtitleNames(subtitle("eng").build(), subtitle("eng").forcedDisposition(true).build());

      assertThat(names).containsExactly("English · SRT", "English Forced · SRT");
    }

    @Test
    @DisplayName("Should add Commentary to the language when the comment disposition is set")
    void shouldAddCommentaryToTheLanguageWhenTheCommentDispositionIsSet() {
      var names =
          subtitleNames(
              subtitle("eng").build(), subtitle("eng").comment(Optional.of(true)).build());

      assertThat(names).containsExactly("English · SRT", "English Commentary · SRT");
    }

    @Test
    @DisplayName(
        "Should add Commentary to the language when a shared title holds a commentary word")
    void shouldAddCommentaryToTheLanguageWhenASharedTitleHoldsACommentaryWord() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Director's Commentary")).build(),
              subtitle("fre").title(Optional.of("Director's Commentary")).build());

      assertThat(names).containsExactly("English Commentary · SRT", "French Commentary · SRT");
    }

    @Test
    @DisplayName("Should add Forced to the language when a shared title says forced")
    void shouldAddForcedToTheLanguageWhenASharedTitleSaysForced() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Forced")).build(),
              subtitle("fre").title(Optional.of("Forced")).build());

      assertThat(names).containsExactly("English Forced · SRT", "French Forced · SRT");
    }

    @Test
    @DisplayName("Should add Forced to the language when an untitled track's handler says forced")
    void shouldAddForcedToTheLanguageWhenAnUntitledTracksHandlerSaysForced() {
      var names =
          subtitleNames(
              subtitle("eng").handlerName(Optional.of("Forced")).build(),
              subtitle("fre").handlerName(Optional.of("Forced")).build());

      assertThat(names).containsExactly("English Forced · SRT", "French Forced · SRT");
    }

    @Test
    @DisplayName("Should add no Forced to the language when a shared title negates forced")
    void shouldAddNoForcedToTheLanguageWhenASharedTitleNegatesForced() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Non-Forced")).build(),
              subtitle("fre").title(Optional.of("Non-Forced")).build());

      assertThat(names).containsExactly("English · SRT", "French · SRT");
    }

    @ParameterizedTest
    @MethodSource("formatWords")
    @DisplayName("Should end the name with the format's word when the track's format has a word")
    void shouldEndTheNameWithTheFormatsWordWhenTheTracksFormatHasAWord(String codec, String name) {
      var names = subtitleNames(subtitle("eng").codec(Optional.of(codec)).build());

      assertThat(names).containsExactly(name);
    }

    static Stream<Arguments> formatWords() {
      return Stream.of(
          Arguments.of("subrip", "English · SRT"),
          Arguments.of("ass", "English · ASS"),
          Arguments.of("ssa", "English · SSA"),
          Arguments.of("webvtt", "English · WebVTT"),
          Arguments.of("mov_text", "English · MP4 Text"),
          Arguments.of("hdmv_pgs_subtitle", "English · PGS"),
          Arguments.of("dvd_subtitle", "English · VobSub"),
          Arguments.of("dvb_subtitle", "English · DVB"),
          Arguments.of("eia_608", "English · CEA-608"));
    }

    @ParameterizedTest
    @MethodSource("formatsWithoutAWord")
    @DisplayName("Should end the name without a format when the track's format has no word")
    void shouldEndTheNameWithoutAFormatWhenTheTracksFormatHasNoWord(Optional<String> codec) {
      var names = subtitleNames(subtitle("eng").codec(codec).build());

      assertThat(names).containsExactly("English");
    }

    static Stream<Named<Optional<String>>> formatsWithoutAWord() {
      return Stream.of(
          Named.of("HDMV text", Optional.of("hdmv_text_subtitle")),
          Named.of("teletext", Optional.of("dvb_teletext")),
          Named.of("no format", Optional.empty()));
    }

    @Test
    @DisplayName("Should put the format after a unique title when the title names the subtitle")
    void shouldPutTheFormatAfterAUniqueTitleWhenTheTitleNamesTheSubtitle() {
      var names =
          subtitleNames(
              subtitle("eng").codec(Optional.of("ass")).title(Optional.of("Signs")).build(),
              subtitle("eng")
                  .forcedDisposition(true)
                  .codec(Optional.of("hdmv_pgs_subtitle"))
                  .build());

      assertThat(names).containsExactly("Signs · ASS", "English Forced · PGS");
    }

    @Test
    @DisplayName("Should number no name when tracks in one language differ in format")
    void shouldNumberNoNameWhenTracksInOneLanguageDifferInFormat() {
      var names =
          subtitleNames(
              subtitle("eng").build(), subtitle("eng").codec(Optional.of("dvd_subtitle")).build());

      assertThat(names).containsExactly("English · SRT", "English · VobSub");
    }

    @Test
    @DisplayName("Should number the names after the format when tracks share a language and format")
    void shouldNumberTheNamesAfterTheFormatWhenTracksShareALanguageAndFormat() {
      var names =
          subtitleNames(
              subtitle("eng").codec(Optional.of("hdmv_pgs_subtitle")).build(),
              subtitle("eng").codec(Optional.of("hdmv_pgs_subtitle")).build());

      assertThat(names).containsExactly("English · PGS", "English · PGS 2");
    }

    @Test
    @DisplayName("Should add Forced to the language when a shared title says forced")
    void shouldAddForcedToTheLanguageWhenASharedTitleSaysForced() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Forced")).build(),
              subtitle("fre").title(Optional.of("Forced")).build());

      assertThat(names).containsExactly("English Forced", "French Forced");
    }

    @Test
    @DisplayName("Should add Forced to the language when an untitled track's handler says forced")
    void shouldAddForcedToTheLanguageWhenAnUntitledTracksHandlerSaysForced() {
      var names =
          subtitleNames(
              subtitle("eng").handlerName(Optional.of("Forced")).build(),
              subtitle("fre").handlerName(Optional.of("Forced")).build());

      assertThat(names).containsExactly("English Forced", "French Forced");
    }

    @Test
    @DisplayName("Should add no Forced to the language when a shared title negates forced")
    void shouldAddNoForcedToTheLanguageWhenASharedTitleNegatesForced() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Non-Forced")).build(),
              subtitle("fre").title(Optional.of("Non-Forced")).build());

      assertThat(names).containsExactly("English", "French");
    }

    @Test
    @DisplayName("Should give the SDH characteristics when the hearing-impaired flag is set")
    void shouldGiveTheSdhCharacteristicsWhenTheHearingImpairedFlagIsSet() {
      var names =
          RenditionNames.forSubtitleTracks(
              List.of(subtitle("eng").hearingImpaired(Optional.of(true)).build()));

      assertThat(names)
          .containsExactly(
              new RenditionName(
                  "English · SRT", Set.of(TRANSCRIBES_SPOKEN_DIALOG, DESCRIBES_MUSIC_AND_SOUND)));
    }

    @ParameterizedTest
    @MethodSource("subtitlesThatNothingMarksAsSdh")
    @DisplayName("Should give no characteristics when nothing marks a subtitle as SDH")
    void shouldGiveNoCharacteristicsWhenNothingMarksASubtitleAsSdh(StreamInfo track) {
      var names = RenditionNames.forSubtitleTracks(List.of(track));

      assertThat(names).extracting(RenditionName::characteristics).containsExactly(Set.of());
    }

    static Stream<Named<StreamInfo>> subtitlesThatNothingMarksAsSdh() {
      return Stream.of(
          Named.of(
              "hearing-impaired flag unset",
              subtitle("eng").hearingImpaired(Optional.of(false)).build()),
          Named.of("forced", subtitle("eng").forcedDisposition(true).build()),
          Named.of("comment disposition", subtitle("eng").comment(Optional.of(true)).build()));
    }

    @Test
    @DisplayName("Should drop the SDH token when an SDH title has no hearing-impaired flag")
    void shouldDropTheSdhTokenWhenAnSdhTitleHasNoHearingImpairedFlag() {
      var names =
          RenditionNames.forSubtitleTracks(
              List.of(subtitle("eng").title(Optional.of("English SDH")).build()));

      assertThat(names)
          .containsExactly(
              new RenditionName(
                  "English · SRT", Set.of(TRANSCRIBES_SPOKEN_DIALOG, DESCRIBES_MUSIC_AND_SOUND)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"English CC", "English HoH", "English cc", "Signs SDH"})
    @DisplayName("Should give the SDH characteristics when a title says SDH, CC or HoH")
    void shouldGiveTheSdhCharacteristicsWhenATitleSaysSdhCcOrHoh(String title) {
      var names =
          RenditionNames.forSubtitleTracks(
              List.of(subtitle("eng").title(Optional.of(title)).build()));

      assertThat(names.getFirst().characteristics())
          .containsExactlyInAnyOrder(TRANSCRIBES_SPOKEN_DIALOG, DESCRIBES_MUSIC_AND_SOUND);
    }

    @Test
    @DisplayName("Should give the SDH characteristics when a handler name says SDH")
    void shouldGiveTheSdhCharacteristicsWhenAHandlerNameSaysSdh() {
      var names =
          RenditionNames.forSubtitleTracks(
              List.of(subtitle("eng").handlerName(Optional.of("English SDH")).build()));

      assertThat(names)
          .containsExactly(
              new RenditionName(
                  "English · SRT", Set.of(TRANSCRIBES_SPOKEN_DIALOG, DESCRIBES_MUSIC_AND_SOUND)));
    }

    @Test
    @DisplayName(
        "Should give the SDH characteristics when a titled subtitle's handler name says SDH")
    void shouldGiveTheSdhCharacteristicsWhenATitledSubtitlesHandlerNameSaysSdh() {
      var names =
          RenditionNames.forSubtitleTracks(
              List.of(
                  subtitle("eng")
                      .title(Optional.of("Signs"))
                      .handlerName(Optional.of("English SDH"))
                      .hearingImpaired(Optional.of(false))
                      .build()));

      assertThat(names)
          .containsExactly(
              new RenditionName(
                  "Signs · SRT", Set.of(TRANSCRIBES_SPOKEN_DIALOG, DESCRIBES_MUSIC_AND_SOUND)));
    }

    @Test
    @DisplayName(
        "Should give no characteristics when only a titled subtitle's generic handler says SDH")
    void shouldGiveNoCharacteristicsWhenOnlyATitledSubtitlesGenericHandlerSaysSdh() {
      var names =
          RenditionNames.forSubtitleTracks(
              List.of(
                  subtitle("eng")
                      .title(Optional.of("Signs"))
                      .handlerName(Optional.of("Gestionnaire de sous-titres SDH"))
                      .build()));

      assertThat(names).containsExactly(new RenditionName("Signs · SRT", Set.of()));
    }

    // Commentary words mark a subtitle the same way as audio (the user's decision of 2026-12-07):
    // by the written name alone, so a title hides the handler name's words.
    @Test
    @DisplayName(
        "Should mark no commentary when only a titled subtitle's handler name holds the word")
    void shouldMarkNoCommentaryWhenOnlyATitledSubtitlesHandlerNameHoldsTheWord() {
      var names =
          subtitleNames(
              subtitle("eng")
                  .title(Optional.of("Full"))
                  .handlerName(Optional.of("Commentary"))
                  .build(),
              subtitle("fre").title(Optional.of("Full")).build());

      assertThat(names).containsExactly("English · SRT", "French · SRT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Success", "Hohner", "SDHC card"})
    @DisplayName("Should give no characteristics when SDH, CC or HoH is only part of a word")
    void shouldGiveNoCharacteristicsWhenSdhCcOrHohIsOnlyPartOfAWord(String title) {
      var names =
          RenditionNames.forSubtitleTracks(
              List.of(subtitle("eng").title(Optional.of(title)).build()));

      assertThat(names.getFirst().characteristics()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
          "English SDH",
          "English sdh",
          "English (SDH)",
          "English [SDH]",
          "English - SDH",
          "SDH English",
          "English  SDH "
        })
    @DisplayName("Should drop the SDH token with its brackets and separator when a title holds it")
    void shouldDropTheSdhTokenWithItsBracketsAndSeparatorWhenATitleHoldsIt(String title) {
      var names = subtitleNames(subtitle("eng").title(Optional.of(title)).build());

      assertThat(names).containsExactly("English · SRT");
    }

    @Test
    @DisplayName("Should keep an SDH subtitle's title as written when the title holds no SDH token")
    void shouldKeepAnSdhSubtitlesTitleAsWrittenWhenTheTitleHoldsNoSdhToken() {
      var names =
          subtitleNames(
              subtitle("eng")
                  .title(Optional.of("Part  1 -"))
                  .hearingImpaired(Optional.of(true))
                  .build());

      assertThat(names).containsExactly("Part  1 - · SRT");
    }

    @Test
    @DisplayName("Should keep the SDH token when dropping it would duplicate another name")
    void shouldKeepTheSdhTokenWhenDroppingItWouldDuplicateAnotherName() {
      var names =
          subtitleNames(
              subtitle("eng").build(), subtitle("eng").hearingImpaired(Optional.of(true)).build());

      assertThat(names).containsExactly("English · SRT", "English SDH · SRT");
    }

    @Test
    @DisplayName("Should drop the SDH token when the track that is not SDH has another format")
    void shouldDropTheSdhTokenWhenTheTrackThatIsNotSdhHasAnotherFormat() {
      var names =
          subtitleNames(
              subtitle("eng").codec(Optional.of("ass")).build(),
              subtitle("eng").hearingImpaired(Optional.of(true)).build());

      assertThat(names).containsExactly("English · ASS", "English · SRT");
    }

    @Test
    @DisplayName("Should keep the SDH token of a title when dropping it would duplicate a title")
    void shouldKeepTheSdhTokenOfATitleWhenDroppingItWouldDuplicateATitle() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Signs")).build(),
              subtitle("eng").title(Optional.of("Signs SDH")).build());

      assertThat(names).containsExactly("Signs · SRT", "Signs SDH · SRT");
    }

    @Test
    @DisplayName("Should put SDH after Forced when a forced SDH track keeps its token")
    void shouldPutSdhAfterForcedWhenAForcedSdhTrackKeepsItsToken() {
      var names =
          subtitleNames(
              subtitle("eng").forcedDisposition(true).build(),
              subtitle("eng").forcedDisposition(true).hearingImpaired(Optional.of(true)).build());

      assertThat(names).containsExactly("English Forced · SRT", "English Forced SDH · SRT");
    }

    @Test
    @DisplayName("Should put Commentary before Forced and SDH when a track has every flag")
    void shouldPutCommentaryBeforeForcedAndSdhWhenATrackHasEveryFlag() {
      var names =
          subtitleNames(
              subtitle("eng").forcedDisposition(true).comment(Optional.of(true)).build(),
              subtitle("eng")
                  .forcedDisposition(true)
                  .comment(Optional.of(true))
                  .hearingImpaired(Optional.of(true))
                  .build());

      assertThat(names)
          .containsExactly(
              "English Commentary Forced · SRT", "English Commentary Forced SDH · SRT");
    }

    @Test
    @DisplayName("Should number SDH tracks when they collide only with each other")
    void shouldNumberSdhTracksWhenTheyCollideOnlyWithEachOther() {
      var names =
          subtitleNames(
              subtitle("eng").hearingImpaired(Optional.of(true)).build(),
              subtitle("eng").title(Optional.of("English SDH")).build());

      assertThat(names).containsExactly("English · SRT", "English · SRT 2");
    }

    @Test
    @DisplayName("Should number SDH tracks when only an SDH token tells their titles apart")
    void shouldNumberSdhTracksWhenOnlyAnSdhTokenTellsTheirTitlesApart() {
      var names =
          subtitleNames(
              subtitle("eng")
                  .title(Optional.of("English"))
                  .hearingImpaired(Optional.of(true))
                  .build(),
              subtitle("eng")
                  .title(Optional.of("English SDH"))
                  .hearingImpaired(Optional.of(true))
                  .build());

      assertThat(names).containsExactly("English · SRT", "English · SRT 2");
    }

    @Test
    @DisplayName(
        "Should name a subtitle by language and flags when its title is only the SDH token")
    void shouldNameASubtitleByLanguageAndFlagsWhenItsTitleIsOnlyTheSdhToken() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("SDH")).build(),
              subtitle("fre").title(Optional.of("(SDH)")).forcedDisposition(true).build());

      assertThat(names).containsExactly("English · SRT", "French Forced · SRT");
    }

    @Test
    @DisplayName("Should number a name in file order when a title and a built name collide")
    void shouldNumberANameInFileOrderWhenATitleAndABuiltNameCollide() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("English")).build(), subtitle("eng").build());

      assertThat(names).containsExactly("English · SRT", "English · SRT 2");
    }

    @Test
    @DisplayName("Should number colliding names in file order when other names sit between them")
    void shouldNumberCollidingNamesInFileOrderWhenOtherNamesSitBetweenThem() {
      var names =
          subtitleNames(
              subtitle("eng").build(),
              subtitle("fre").build(),
              subtitle("eng").build(),
              subtitle("eng").build());

      assertThat(names)
          .containsExactly("English · SRT", "French · SRT", "English · SRT 2", "English · SRT 3");
    }

    @Test
    @DisplayName("Should skip a number when another track's title already holds it")
    void shouldSkipANumberWhenAnotherTracksTitleAlreadyHoldsIt() {
      var names =
          subtitleNames(
              subtitle("eng").build(),
              subtitle("eng").build(),
              subtitle("eng")
                  .codec(Optional.empty())
                  .title(Optional.of("English · SRT 2"))
                  .build());

      assertThat(names).containsExactly("English · SRT", "English · SRT 3", "English · SRT 2");
    }

    @Test
    @DisplayName("Should name no rendition when the group has no tracks")
    void shouldNameNoRenditionWhenTheGroupHasNoTracks() {
      assertThat(RenditionNames.forSubtitleTracks(List.of())).isEmpty();
    }

    @Test
    @DisplayName("Should reject the group when it is missing")
    void shouldRejectTheGroupWhenItIsMissing() {
      assertThatNullPointerException()
          .isThrownBy(() -> RenditionNames.forSubtitleTracks(null))
          .withMessageContaining("tracks");
    }
  }

  @Nested
  @DisplayName("Audio Rendition Names")
  class AudioRenditionNames {

    @Test
    @DisplayName("Should name an audio track by its title when the title is unique in the group")
    void shouldNameAnAudioTrackByItsTitleWhenTheTitleIsUniqueInTheGroup() {
      var names =
          audioNames(
              copied(audio("ac3", "eng").title(Optional.of("Main Mix")).build()),
              copied(audio("ac3", "eng").title(Optional.of("Director's Cut")).build()));

      assertThat(names).containsExactly("Main Mix", "Director's Cut");
    }

    @Test
    @DisplayName("Should name audio tracks by language when two tracks share a title")
    void shouldNameAudioTracksByLanguageWhenTwoTracksShareATitle() {
      var names =
          audioNames(
              copied(audio("ac3", "eng").title(Optional.of("Original")).build()),
              copied(audio("ac3", "jpn").title(Optional.of("Original")).build()));

      assertThat(names).containsExactly("English", "Japanese");
    }

    @Test
    @DisplayName("Should name an audio track by its handler name when it has no title")
    void shouldNameAnAudioTrackByItsHandlerNameWhenItHasNoTitle() {
      var names =
          audioNames(copied(audio("aac", "eng").handlerName(Optional.of("Stereo Mix")).build()));

      assertThat(names).containsExactly("Stereo Mix");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SoundHandler", "musi", "uri ", "qtvr"})
    @DisplayName("Should name an audio track by its language when its only handler name is generic")
    void shouldNameAnAudioTrackByItsLanguageWhenItsOnlyHandlerNameIsGeneric(String handlerName) {
      var names =
          audioNames(copied(audio("aac", "eng").handlerName(Optional.of(handlerName)).build()));

      assertThat(names).containsExactly("English");
    }

    @Test
    @DisplayName("Should name an audio track by its language when its only handler name is blank")
    void shouldNameAnAudioTrackByItsLanguageWhenItsOnlyHandlerNameIsBlank() {
      var names = audioNames(copied(audio("aac", "eng").handlerName(Optional.of("  ")).build()));

      assertThat(names).containsExactly("English");
    }

    @Test
    @DisplayName("Should name audio tracks by language when the probe omitted every title")
    void shouldNameAudioTracksByLanguageWhenTheProbeOmittedEveryTitle() {
      var names =
          audioNames(copied(audio("ac3", "eng").build()), copied(audio("ac3", "jpn").build()));

      assertThat(names).containsExactly("English", "Japanese");
    }

    @Test
    @DisplayName("Should add Commentary to the language when the comment disposition is set")
    void shouldAddCommentaryToTheLanguageWhenTheCommentDispositionIsSet() {
      var names =
          RenditionNames.forAudioTracks(
              List.of(
                  copied(audio("ac3", "eng").build()),
                  copied(audio("ac3", "eng").comment(Optional.of(true)).build())));

      assertThat(names)
          .containsExactly(
              new RenditionName("English", Set.of()),
              new RenditionName("English Commentary", Set.of()));
    }

    @ParameterizedTest
    @MethodSource("audioDescriptionDispositions")
    @DisplayName("Should name and mark an audio description when its disposition is set")
    void shouldNameAndMarkAnAudioDescriptionWhenItsDispositionIsSet(
        AudioStreamProperties dispositions) {
      var names =
          RenditionNames.forAudioTracks(
              List.of(
                  copied(audio("ac3", "eng").build()),
                  copied(audio("ac3", "eng").audioProperties(Optional.of(dispositions)).build())));

      assertThat(names)
          .containsExactly(
              new RenditionName("English", Set.of()),
              new RenditionName("English Audio description", Set.of(DESCRIBES_VIDEO)));
    }

    static Stream<Named<AudioStreamProperties>> audioDescriptionDispositions() {
      return Stream.of(
          Named.of("visual_impaired", AudioStreamProperties.builder().visualImpaired(true).build()),
          Named.of("descriptions", AudioStreamProperties.builder().descriptions(true).build()));
    }

    @Test
    @DisplayName(
        "Should add Music and effects to the language when the clean_effects disposition is set")
    void shouldAddMusicAndEffectsToTheLanguageWhenTheCleanEffectsDispositionIsSet() {
      var names =
          RenditionNames.forAudioTracks(
              List.of(
                  copied(audio("ac3", "eng").build()),
                  copied(
                      audio("ac3", "eng")
                          .audioProperties(
                              Optional.of(
                                  AudioStreamProperties.builder().cleanEffects(true).build()))
                          .build())));

      assertThat(names)
          .containsExactly(
              new RenditionName("English", Set.of()),
              new RenditionName("English Music and effects", Set.of()));
    }

    @Test
    @DisplayName("Should put the flags in order when a track has several")
    void shouldPutTheFlagsInOrderWhenATrackHasSeveral() {
      var names =
          audioNames(
              copied(
                  audio("ac3", "eng")
                      .comment(Optional.of(true))
                      .audioProperties(
                          Optional.of(
                              AudioStreamProperties.builder()
                                  .visualImpaired(true)
                                  .cleanEffects(true)
                                  .build()))
                      .build()));

      assertThat(names).containsExactly("English Commentary Audio description Music and effects");
    }

    @Test
    @DisplayName("Should mark a commentary when a shared title holds a commentary word")
    void shouldMarkACommentaryWhenASharedTitleHoldsACommentaryWord() {
      var names =
          audioNames(
              copied(audio("ac3", "eng").title(Optional.of("Director's Commentary")).build()),
              copied(audio("ac3", "fre").title(Optional.of("Director's Commentary")).build()));

      assertThat(names).containsExactly("English Commentary", "French Commentary");
    }

    @Test
    @DisplayName("Should mark no commentary when a shared title says Director's Cut")
    void shouldMarkNoCommentaryWhenASharedTitleSaysDirectorsCut() {
      var names =
          audioNames(
              copied(audio("ac3", "eng").title(Optional.of("Director's Cut")).build()),
              copied(audio("ac3", "fre").title(Optional.of("Director's Cut")).build()));

      assertThat(names).containsExactly("English", "French");
    }

    @Test
    @DisplayName("Should mark an audio description when its title says DVS")
    void shouldMarkAnAudioDescriptionWhenItsTitleSaysDvs() {
      var names =
          RenditionNames.forAudioTracks(
              List.of(copied(audio("ac3", "eng").title(Optional.of("English (DVS)")).build())));

      assertThat(names)
          .containsExactly(new RenditionName("English (DVS)", Set.of(DESCRIBES_VIDEO)));
    }

    @Test
    @DisplayName(
        "Should mark an audio description when a handler name holds an audio description word")
    void shouldMarkAnAudioDescriptionWhenAHandlerNameHoldsAnAudioDescriptionWord() {
      var names =
          RenditionNames.forAudioTracks(
              List.of(
                  copied(
                      audio("ac3", "eng").handlerName(Optional.of("Descriptive audio")).build())));

      assertThat(names)
          .containsExactly(new RenditionName("Descriptive audio", Set.of(DESCRIBES_VIDEO)));
    }

    @Test
    @DisplayName("Should mark nothing when only a generic handler name holds a commentary word")
    void shouldMarkNothingWhenOnlyAGenericHandlerNameHoldsACommentaryWord() {
      var names =
          audioNames(
              copied(
                  audio("ac3", "eng")
                      .handlerName(Optional.of("Gestionnaire de commentaire"))
                      .build()));

      assertThat(names).containsExactly("English");
    }

    // Two tracks share each title, so the names are built and show the flags.
    @ParameterizedTest
    @MethodSource("dispositionsAgainstWords")
    @DisplayName(
        "Should take the flags from the dispositions when a disposition and a word disagree")
    void shouldTakeTheFlagsFromTheDispositionsWhenADispositionAndAWordDisagree(
        UnaryOperator<StreamInfo.StreamInfoBuilder> dispositionAndTitle,
        String flag,
        Set<RenditionCharacteristic> characteristics) {
      var names =
          RenditionNames.forAudioTracks(
              List.of(
                  copied(dispositionAndTitle.apply(audio("ac3", "eng")).build()),
                  copied(dispositionAndTitle.apply(audio("ac3", "fre")).build())));

      assertThat(names)
          .containsExactly(
              new RenditionName("English " + flag, characteristics),
              new RenditionName("French " + flag, characteristics));
    }

    static Stream<Arguments> dispositionsAgainstWords() {
      return Stream.of(
          Arguments.of(
              Named.<UnaryOperator<StreamInfo.StreamInfoBuilder>>of(
                  "comment against an audio description word",
                  track ->
                      track.title(Optional.of("Descriptive audio")).comment(Optional.of(true))),
              "Commentary",
              Set.of()),
          Arguments.of(
              Named.<UnaryOperator<StreamInfo.StreamInfoBuilder>>of(
                  "visual_impaired against a commentary word",
                  track ->
                      track
                          .title(Optional.of("Director's Commentary"))
                          .audioProperties(
                              Optional.of(
                                  AudioStreamProperties.builder().visualImpaired(true).build()))),
              "Audio description",
              Set.of(DESCRIBES_VIDEO)),
          Arguments.of(
              Named.<UnaryOperator<StreamInfo.StreamInfoBuilder>>of(
                  "clean_effects against an audio description word",
                  track ->
                      track
                          .title(Optional.of("Descriptive audio"))
                          .audioProperties(
                              Optional.of(
                                  AudioStreamProperties.builder().cleanEffects(true).build()))),
              "Music and effects",
              Set.of()));
    }

    @Test
    @DisplayName("Should add the format and layout when untitled tracks in one language collide")
    void shouldAddTheFormatAndLayoutWhenUntitledTracksInOneLanguageCollide() {
      var names =
          audioNames(
              copied(audio("truehd", "eng").audioProperties(layout("7.1")).build()),
              copied(audio("ac3", "eng").audioProperties(layout("5.1(side)")).build()));

      assertThat(names).containsExactly("English · TrueHD 7.1", "English · AC-3 5.1");
    }

    @Test
    @DisplayName("Should number the names in file order when the format and layout still collide")
    void shouldNumberTheNamesInFileOrderWhenTheFormatAndLayoutStillCollide() {
      var names =
          audioNames(
              copied(audio("ac3", "eng").audioProperties(layout("5.1(side)")).build()),
              copied(audio("ac3", "eng").audioProperties(layout("5.1")).build()));

      assertThat(names).containsExactly("English · AC-3 5.1", "English · AC-3 5.1 2");
    }

    @Test
    @DisplayName(
        "Should add the format only to the built name when a built name collides with a title")
    void shouldAddTheFormatOnlyToTheBuiltNameWhenABuiltNameCollidesWithATitle() {
      var names =
          audioNames(
              copied(audio("aac", "eng").title(Optional.of("English")).build()),
              copied(audio("ac3", "eng").audioProperties(layout("5.1")).build()));

      assertThat(names).containsExactly("English", "English · AC-3 5.1");
    }

    @Test
    @DisplayName("Should add no format to names that do not collide")
    void shouldAddNoFormatToNamesThatDoNotCollide() {
      var names =
          audioNames(
              copied(audio("truehd", "eng").audioProperties(layout("7.1")).build()),
              copied(
                  audio("ac3", "eng")
                      .comment(Optional.of(true))
                      .audioProperties(layout("stereo"))
                      .build()));

      assertThat(names).containsExactly("English", "English Commentary");
    }

    @ParameterizedTest
    @MethodSource("formatsByCodec")
    @DisplayName("Should name the codec's common format when colliding names add the format")
    void shouldNameTheCodecsCommonFormatWhenCollidingNamesAddTheFormat(
        String codec, String format) {
      var names =
          audioNames(
              copied(audio(codec, "eng").audioProperties(layout("stereo")).build()),
              copied(audio("aac", "eng").audioProperties(layout("mono")).build()));

      assertThat(names.getFirst()).isEqualTo("English · " + format + " Stereo");
    }

    static Stream<Arguments> formatsByCodec() {
      return Stream.of(
          Arguments.of("aac", "AAC"),
          Arguments.of("ac3", "AC-3"),
          Arguments.of("eac3", "E-AC-3"),
          Arguments.of("truehd", "TrueHD"),
          Arguments.of("dts", "DTS"),
          Arguments.of("flac", "FLAC"),
          Arguments.of("alac", "ALAC"),
          Arguments.of("opus", "Opus"),
          Arguments.of("pcm_s24le", "PCM"),
          Arguments.of("pcm_s16be", "PCM"),
          Arguments.of("mp3", "MP3"),
          Arguments.of("vorbis", "VORBIS"));
    }

    @Test
    @DisplayName("Should name a DTS-HD MA track's format when its profile names DTS-HD MA")
    void shouldNameADtsHdMaTracksFormatWhenItsProfileNamesDtsHdMa() {
      var names =
          audioNames(
              copied(
                  audio("dts", "eng")
                      .audioProfile(Optional.of("DTS-HD MA"))
                      .audioProperties(layout("5.1(side)"))
                      .build()),
              copied(
                  audio("dts", "eng")
                      .audioProfile(Optional.of("DTS-HD HRA"))
                      .audioProperties(layout("5.1(side)"))
                      .build()));

      assertThat(names).containsExactly("English · DTS-HD MA 5.1", "English · DTS 5.1");
    }

    @Test
    @DisplayName("Should add Atmos to the format when a copied E-AC-3 track carries Dolby Atmos")
    void shouldAddAtmosToTheFormatWhenACopiedEac3TrackCarriesDolbyAtmos() {
      var names =
          audioNames(
              copied(
                  audio("eac3", "eng")
                      .audioProfile(Optional.of("Dolby Digital Plus + Dolby Atmos"))
                      .audioProperties(layout("7.1"))
                      .build()),
              copied(audio("ac3", "eng").audioProperties(layout("5.1(side)")).build()));

      assertThat(names).containsExactly("English · E-AC-3 Atmos 7.1", "English · AC-3 5.1");
    }

    @Test
    @DisplayName("Should leave Atmos out of the format when the E-AC-3 track is encoded")
    void shouldLeaveAtmosOutOfTheFormatWhenTheEac3TrackIsEncoded() {
      var names =
          audioNames(
              encoded(
                  audio("eac3", "eng")
                      .audioProfile(Optional.of("Dolby Digital Plus + Dolby Atmos"))
                      .audioProperties(layout("7.1"))
                      .build()),
              encoded(audio("ac3", "eng").audioProperties(layout("5.1(side)")).build()));

      assertThat(names).containsExactly("English · E-AC-3 7.1", "English · AC-3 5.1");
    }

    @Test
    @DisplayName("Should add Atmos to the format when a copied TrueHD track carries Dolby Atmos")
    void shouldAddAtmosToTheFormatWhenACopiedTrueHdTrackCarriesDolbyAtmos() {
      var names =
          audioNames(
              copied(
                  audio("truehd", "eng")
                      .audioProfile(Optional.of("Dolby TrueHD + Dolby Atmos"))
                      .audioProperties(layout("7.1"))
                      .build()),
              copied(audio("truehd", "eng").audioProperties(layout("5.1(side)")).build()));

      assertThat(names).containsExactly("English · TrueHD Atmos 7.1", "English · TrueHD 5.1");
    }

    @Test
    @DisplayName("Should add DTS:X to the format when a copied DTS-HD MA track carries DTS:X")
    void shouldAddDtsXToTheFormatWhenACopiedDtsHdMaTrackCarriesDtsX() {
      var names =
          audioNames(
              copied(
                  audio("dts", "eng")
                      .audioProfile(Optional.of("DTS-HD MA + DTS:X"))
                      .audioProperties(layout("7.1"))
                      .build()),
              encoded(
                  audio("dts", "eng")
                      .audioProfile(Optional.of("DTS-HD MA + DTS:X"))
                      .audioProperties(layout("7.1"))
                      .build()));

      assertThat(names).containsExactly("English · DTS-HD MA DTS:X 7.1", "English · DTS-HD MA 7.1");
    }

    @Test
    @DisplayName("Should capitalize the layout when it is a word")
    void shouldCapitalizeTheLayoutWhenItIsAWord() {
      var names =
          audioNames(
              copied(audio("aac", "eng").audioProperties(layout("mono")).build()),
              copied(audio("aac", "eng").audioProperties(layout("stereo")).build()),
              copied(audio("ac3", "eng").audioProperties(layout("quad(side)")).build()));

      assertThat(names)
          .containsExactly("English · AAC Mono", "English · AAC Stereo", "English · AC-3 Quad");
    }

    @Test
    @DisplayName("Should show the channel count when the layout is unknown")
    void shouldShowTheChannelCountWhenTheLayoutIsUnknown() {
      var names =
          audioNames(
              copied(audio("ac3", "eng").channels(OptionalInt.of(6)).build()),
              copied(audio("ac3", "eng").channels(OptionalInt.of(1)).build()));

      assertThat(names).containsExactly("English · AC-3 6 channels", "English · AC-3 1 channel");
    }

    @Test
    @DisplayName("Should show the channel count when the layout is blank")
    void shouldShowTheChannelCountWhenTheLayoutIsBlank() {
      var names =
          audioNames(
              copied(
                  audio("ac3", "eng")
                      .audioProperties(layout(" "))
                      .channels(OptionalInt.of(6))
                      .build()),
              copied(audio("ac3", "eng").audioProperties(layout("stereo")).build()));

      assertThat(names).containsExactly("English · AC-3 6 channels", "English · AC-3 Stereo");
    }

    @Test
    @DisplayName("Should add the layout alone when the codec is blank")
    void shouldAddTheLayoutAloneWhenTheCodecIsBlank() {
      var names =
          audioNames(
              copied(audio(" ", "eng").audioProperties(layout("5.1(side)")).build()),
              copied(audio("ac3", "eng").audioProperties(layout("5.1(side)")).build()));

      assertThat(names).containsExactly("English · 5.1", "English · AC-3 5.1");
    }

    @Test
    @DisplayName(
        "Should add the format alone when neither the layout nor the channel count is known")
    void shouldAddTheFormatAloneWhenNeitherTheLayoutNorTheChannelCountIsKnown() {
      var names =
          audioNames(
              copied(audio("ac3", "eng").build()),
              copied(audio("eac3", "eng").channels(OptionalInt.of(0)).build()));

      assertThat(names).containsExactly("English · AC-3", "English · E-AC-3");
    }

    @Test
    @DisplayName("Should number the names when neither the format nor the layout is known")
    void shouldNumberTheNamesWhenNeitherTheFormatNorTheLayoutIsKnown() {
      var names =
          audioNames(
              copied(audio("ac3", "eng").codec(Optional.empty()).build()),
              copied(audio("ac3", "eng").codec(Optional.empty()).build()));

      assertThat(names).containsExactly("English", "English 2");
    }

    @Test
    @DisplayName("Should name no rendition when the group has no tracks")
    void shouldNameNoRenditionWhenTheGroupHasNoTracks() {
      assertThat(RenditionNames.forAudioTracks(List.of())).isEmpty();
    }

    @Test
    @DisplayName("Should reject the group when it is missing")
    void shouldRejectTheGroupWhenItIsMissing() {
      assertThatNullPointerException()
          .isThrownBy(() -> RenditionNames.forAudioTracks(null))
          .withMessageContaining("tracks");
    }
  }

  @Nested
  @DisplayName("Quoted String Safety")
  class QuotedStringSafety {

    // RFC 8216 section 4.2 forbids a carriage return, a line feed and a double quote in a quoted
    // string, and VLC's and FFmpeg's HLS readers drop a backslash.
    @Test
    @DisplayName("Should replace each forbidden character when a title holds all four")
    void shouldReplaceEachForbiddenCharacterWhenATitleHoldsAllFour() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Signs \"and\" Songs\r\nPart\\Two")).build());

      assertThat(names).containsExactly("Signs 'and' Songs  Part/Two · SRT");
    }

    @Test
    @DisplayName(
        "Should replace each forbidden character when an audio handler name holds all four")
    void shouldReplaceEachForbiddenCharacterWhenAnAudioHandlerNameHoldsAllFour() {
      var names =
          audioNames(
              copied(
                  audio("aac", "eng")
                      .handlerName(Optional.of("Main \"Mix\"\nLeft\\Right\rCut"))
                      .build()));

      assertThat(names).containsExactly("Main 'Mix' Left/Right Cut");
    }

    @Test
    @DisplayName("Should treat two titles as shared when they differ only by a replaced character")
    void shouldTreatTwoTitlesAsSharedWhenTheyDifferOnlyByAReplacedCharacter() {
      var names =
          subtitleNames(
              subtitle("eng").title(Optional.of("Signs \"Full\"")).build(),
              subtitle("fre").title(Optional.of("Signs 'Full'")).build());

      assertThat(names).containsExactly("English · SRT", "French · SRT");
    }
  }

  @Nested
  @DisplayName("Language Words")
  class LanguageWords {

    @ParameterizedTest
    @MethodSource("languageWordsByTag")
    @DisplayName("Should name the language in English when a track's tag names a language")
    void shouldNameTheLanguageInEnglishWhenATracksTagNamesALanguage(String tag, String word) {
      var names = subtitleNames(subtitle(tag).build());

      assertThat(names).containsExactly(word + " · SRT");
    }

    // ADR 0096: the language table "holds the regional variants that viewers need, such as
    // Brazilian Portuguese". A tag that the table knows is named by its table entry, so en-US is
    // English. A language outside the table keeps its tag's region or script.
    static Stream<Arguments> languageWordsByTag() {
      return Stream.of(
          Arguments.of("en", "English"),
          Arguments.of("eng", "English"),
          Arguments.of("en-US", "English"),
          Arguments.of("fre", "French"),
          Arguments.of("ger", "German"),
          Arguments.of("pt-BR", "Portuguese (Brazil)"),
          Arguments.of("pt-PT", "Portuguese"),
          Arguments.of("sr-Latn", "Serbian"),
          Arguments.of("fil", "Filipino"),
          Arguments.of("fil-PH", "Filipino (Philippines)"),
          Arguments.of("yue-Hant", "Cantonese (Traditional)"));
    }

    @Test
    @DisplayName(
        "Should number untitled tracks when their tags name one table language in two regions")
    void shouldNumberUntitledTracksWhenTheirTagsNameOneTableLanguageInTwoRegions() {
      var names = subtitleNames(subtitle("en-US").build(), subtitle("en-GB").build());

      assertThat(names).containsExactly("English · SRT", "English · SRT 2");
    }

    // Whether the language has a name decides Unknown. A region or a script names no language.
    @ParameterizedTest
    @ValueSource(
        strings = {"und", "qaa", "", " ", "und-US", "qaa-US", "und-Latn", "qaa-Latn-US", "xx-US"})
    @DisplayName("Should name the language Unknown when a track's tag names no language")
    void shouldNameTheLanguageUnknownWhenATracksTagNamesNoLanguage(String tag) {
      var names = subtitleNames(subtitle(tag).forcedDisposition(true).build());

      assertThat(names).containsExactly("Unknown Forced · SRT");
    }

    @Test
    @DisplayName("Should name the language Unknown when a track has no language tag")
    void shouldNameTheLanguageUnknownWhenATrackHasNoLanguageTag() {
      var names =
          audioNames(
              copied(audio("ac3", "eng").language(Optional.empty()).build()),
              copied(
                  audio("ac3", "eng")
                      .language(Optional.empty())
                      .comment(Optional.of(true))
                      .build()));

      assertThat(names).containsExactly("Unknown", "Unknown Commentary");
    }

    @Test
    @DisplayName("Should keep a title as written when the track has no language")
    void shouldKeepATitleAsWrittenWhenTheTrackHasNoLanguage() {
      var names = subtitleNames(subtitle("und").title(Optional.of("Signs")).build());

      assertThat(names).containsExactly("Signs · SRT");
    }
  }

  private static StreamInfo.StreamInfoBuilder subtitle(String language) {
    return StreamInfo.builder()
        .codecType("subtitle")
        .codec(Optional.of("subrip"))
        .language(Optional.of(language));
  }

  private static StreamInfo.StreamInfoBuilder audio(String codec, String language) {
    return StreamInfo.builder()
        .codecType("audio")
        .codec(Optional.of(codec))
        .language(Optional.of(language));
  }

  private static Optional<AudioStreamProperties> layout(String channelLayout) {
    return Optional.of(
        AudioStreamProperties.builder().channelLayout(Optional.of(channelLayout)).build());
  }

  private static AudioRenditionTrack copied(StreamInfo stream) {
    return AudioRenditionTrack.builder().stream(stream).copied(true).build();
  }

  private static AudioRenditionTrack encoded(StreamInfo stream) {
    return AudioRenditionTrack.builder().stream(stream).copied(false).build();
  }

  private static List<String> subtitleNames(StreamInfo... tracks) {
    return RenditionNames.forSubtitleTracks(List.of(tracks)).stream()
        .map(RenditionName::name)
        .toList();
  }

  private static List<String> audioNames(AudioRenditionTrack... tracks) {
    return RenditionNames.forAudioTracks(List.of(tracks)).stream()
        .map(RenditionName::name)
        .toList();
  }
}
