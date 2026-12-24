package com.streamarr.server.services.parsers.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.streamarr.server.services.validation.VideoExtensionValidator;
import java.time.Duration;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Default Video File Metadata Parsing Tests")
class DefaultVideoFileMetadataParserTest {

  private final DefaultVideoFileMetadataParser defaultVideoFileMetadataParser =
      new DefaultVideoFileMetadataParser(new VideoExtensionValidator());

  @Test
  @DisplayName("Should parse promptly when a dash run is not trailing")
  void shouldParsePromptlyWhenDashRunIsNotTrailing() {
    var filename = "A" + "-".repeat(20_000) + "Z";

    assertTimeoutPreemptively(
        Duration.ofMillis(500),
        () ->
            assertThat(defaultVideoFileMetadataParser.parse(filename).orElseThrow().title())
                .isEqualTo(filename));
  }

  @Test
  @DisplayName("Should parse promptly when a year follows an unsupported separator")
  void shouldParsePromptlyWhenYearFollowsUnsupportedSeparator() {
    var filename = "A" + " ".repeat(30_000) + ",2010";

    assertTimeoutPreemptively(
        Duration.ofMillis(500),
        () ->
            assertThat(defaultVideoFileMetadataParser.parse(filename).orElseThrow().title())
                .isEqualTo(filename));
  }

  @ParameterizedTest
  @ValueSource(strings = {"{", "("})
  @DisplayName("Should parse promptly when brackets repeat without a provider id")
  void shouldParsePromptlyWhenBracketsRepeatWithoutProviderId(String bracket) {
    var filename = bracket.repeat(30_000);

    assertTimeoutPreemptively(
        Duration.ofMillis(500),
        () ->
            assertThat(defaultVideoFileMetadataParser.parse(filename).orElseThrow().title())
                .isEqualTo(filename));
  }

  @Test
  @DisplayName("Should keep the title and release year when a provider id looks like a later year")
  void shouldKeepTitleAndReleaseYearWhenProviderIdLooksLikeALaterYear() {
    var result =
        defaultVideoFileMetadataParser.parse("Lantern Quorum (1987) {tmdb-2024}").orElseThrow();

    assertThat(result)
        .extracting(VideoFileParserResult::title, VideoFileParserResult::year)
        .containsExactly("Lantern Quorum", "1987");
  }

  @Test
  @DisplayName("Should keep a numeric title without a year when only the provider id follows it")
  void shouldKeepNumericTitleWithoutYearWhenOnlyProviderIdFollowsIt() {
    var result = defaultVideoFileMetadataParser.parse("2043 {TMDBid-1997}").orElseThrow();

    assertThat(result.title()).isEqualTo("2043");
    assertThat(result.year()).isNull();
  }

  @ParameterizedTest
  @CsvSource({
    "Harbor [imdb-tt7654321].mkv, Harbor",
    "Harbor {tmdb-1997}.mkv, Harbor",
    "Harbor (tvdb-1997).mkv, Harbor",
    "Harbor[tmdb-1997].mkv, Harbor",
    "Harbor {tmdb-1997}1080p.mkv, Harbor",
    "Harbor{tmdb-1997}1080p.mkv, Harbor",
    "Harbor [tmdb-1997] Extended.mkv, Harbor",
    "Night.Harbor.[imdb-tt7654321].mkv, Night.Harbor",
    "Night_Harbor_{tmdb-1997}.mkv, Night_Harbor",
    "Harbor [[tmdb-1997]].mkv, Harbor",
    "Harbor {{tmdb-1997}}.mkv, Harbor",
    "Harbor ({tmdb-1997}).mkv, Harbor",
    "'Harbor, {tmdb-1997}.mkv', Harbor",
    "[Group] Harbor {tmdb-1997}.mkv, Harbor",
    "{tmdb-1997} Harbor [imdb-tt7654321].mkv, Harbor"
  })
  @DisplayName("Should end the title at the provider id when the filename has no year")
  void shouldEndTitleAtProviderIdWhenFilenameHasNoYear(String filename, String title) {
    var result = defaultVideoFileMetadataParser.parse(filename).orElseThrow();

    assertThat(result.title()).isEqualTo(title);
    assertThat(result.year()).isNull();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "(1987) Harbor {tmdb-2024}.mkv",
        "Harbor.1987[imdb-tt7654321]1080p.mkv",
        "Harbor 1987{tmdb-2024}x264.mkv",
        "Harbor 1987 {tmdb-2024}1920p.mkv",
        "Harbor - [tmdb-2024] - (1987).mkv",
        "Harbor {tmdb-2024} Extended (1987).mkv",
        "[tmdb-2024] Harbor (1987).mkv",
        "{tmdb-2024}.Harbor.1987.1080p.mkv",
        "Harbor.[tmdb-2024].(1987)",
        "Harbor.{tmdb-2024}.1987",
        "{tmdb-2024} - Harbor (1987).mkv",
        "( {tmdb-2024} ) Harbor (1987).mkv",
        "{{tmdb-2024}} Harbor (1987).mkv",
        "{{tmdb-2024}} [Group] Harbor (1987).mkv",
        "{tmdb-2024} - [Group] - Harbor (1987).mkv"
      })
  @DisplayName(
      "Should keep the title and release year when a provider id sits anywhere around them")
  void shouldKeepTitleAndReleaseYearWhenProviderIdSitsAnywhereAroundThem(String filename) {
    var result = defaultVideoFileMetadataParser.parse(filename).orElseThrow();

    assertThat(result)
        .extracting(VideoFileParserResult::title, VideoFileParserResult::year)
        .containsExactly("Harbor", "1987");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "[tmdb-2024].avi",
        "[tmdb-2024].MKV",
        "[tmdb-2024] .mkv",
        "([tmdb-2024]).mp4",
        "( [tmdb-2024] ).mkv",
        "{[tmdb-2024]}.mkv"
      })
  @DisplayName("Should use the provider id as the title when the filename has no other text")
  void shouldUseProviderIdAsTitleWhenFilenameHasNoOtherText(String filename) {
    var result = defaultVideoFileMetadataParser.parse(filename).orElseThrow();

    assertThat(result.title()).isEqualTo("[tmdb-2024]");
    assertThat(result.year()).isNull();
  }

  @ParameterizedTest
  @CsvSource({
    "[REC].[tmdb-2024].1987.mkv, [REC]",
    "[REC]_[tmdb-2024] (1987).mkv, [REC]",
    "{tmdb-2024}.[REC].1987.mkv, [REC]",
    "{tmdb-2024}.Cam.1987.mkv, Cam",
    "{tmdb-2024}_Cam_(1987).mkv, Cam",
    "{tmdb-2024}.xXx.1987.1080p.mkv, xXx"
  })
  @DisplayName("Should keep the title when it looks like a release tag beside a provider id")
  void shouldKeepTitleWhenItLooksLikeReleaseTagBesideProviderId(String filename, String title) {
    var result = defaultVideoFileMetadataParser.parse(filename).orElseThrow();

    assertThat(result)
        .extracting(VideoFileParserResult::title, VideoFileParserResult::year)
        .containsExactly(title, "1987");
  }

  @ParameterizedTest
  @ValueSource(strings = {"Harbor", "Dusk", "Her", "Up"})
  @DisplayName("Should keep the title after the provider id when a folder name starts with the id")
  void shouldKeepTitleAfterProviderIdWhenFolderNameStartsWithTheId(String title) {
    var result = defaultVideoFileMetadataParser.parse("{tmdb-1997}." + title).orElseThrow();

    assertThat(result.title()).isEqualTo(title);
    assertThat(result.year()).isNull();
  }

  @Test
  @DisplayName("Should return empty when a year has only whitespace before it")
  void shouldReturnEmptyWhenYearHasOnlyWhitespaceBeforeIt() {
    assertThat(defaultVideoFileMetadataParser.parse("  2012")).isEmpty();
  }

  @Test
  @DisplayName("Should return empty when title cleanup removes the entire filename")
  void shouldReturnEmptyWhenTitleCleanupRemovesEntireFilename() {
    assertThat(defaultVideoFileMetadataParser.parse("---")).isEmpty();
  }

  @Test
  @DisplayName(
      "Should use supported separator fallback when preferred separator follows invalid title ending")
  void shouldUseSupportedSeparatorFallbackWhenPreferredSeparatorFollowsInvalidTitleEnding() {
    var result = defaultVideoFileMetadataParser.parse("Movie-.2012").orElseThrow();

    assertThat(result.title()).isEqualTo("Movie");
    assertThat(result.year()).isEqualTo("2012");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"'--- 2012', '--- 2012'", "'2012 Title', '2012 Title'", "'[2012] Title', Title"})
  @DisplayName("Should not extract year when filename lacks supported release-year placement")
  void shouldNotExtractYearWhenFilenameLacksSupportedReleaseYearPlacement(
      String filename, String expectedTitle) {
    var result = defaultVideoFileMetadataParser.parse(filename).orElseThrow();

    assertThat(result.title()).isEqualTo(expectedTitle);
    assertThat(result.year()).isNull();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"(2012) Title", "(2012)    Title", "  (2012) Title  "})
  @DisplayName("Should extract title and year when filename starts with a parenthesized year")
  void shouldExtractTitleAndYearWhenFilenameStartsWithParenthesizedYear(String filename) {
    var result = defaultVideoFileMetadataParser.parse(filename).orElseThrow();

    assertThat(result.title()).isEqualTo("Title");
    assertThat(result.year()).isEqualTo("2012");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"1900", "2099"})
  @DisplayName("Should extract supported boundary year when filename starts with it")
  void shouldExtractSupportedBoundaryYearWhenFilenameStartsWithIt(String year) {
    var result = defaultVideoFileMetadataParser.parse("(" + year + ") Title").orElseThrow();

    assertThat(result.title()).isEqualTo("Title");
    assertThat(result.year()).isEqualTo(year);
  }

  @Test
  @DisplayName("Should extract leading year when title contains a line break")
  void shouldExtractLeadingYearWhenTitleContainsLineBreak() {
    var result = defaultVideoFileMetadataParser.parse("(2012) Title\nSecond Line").orElseThrow();

    assertThat(result.title()).isEqualTo("Title\nSecond Line");
    assertThat(result.year()).isEqualTo("2012");
  }

  @Test
  @DisplayName("Should prefer trailing year when filename also starts with a parenthesized year")
  void shouldPreferTrailingYearWhenFilenameAlsoStartsWithParenthesizedYear() {
    var result = defaultVideoFileMetadataParser.parse("(2012) Title (2020)").orElseThrow();

    assertThat(result.title()).isEqualTo("(2012) Title");
    assertThat(result.year()).isEqualTo("2020");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"(1899) Title", "(2100) Title"})
  @DisplayName("Should preserve out-of-range parenthesized year as title text")
  void shouldPreserveOutOfRangeParenthesizedYearAsTitleText(String filename) {
    var result = defaultVideoFileMetadataParser.parse(filename).orElseThrow();

    assertThat(result.title()).isEqualTo(filename);
    assertThat(result.year()).isNull();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "(2012)Title",
        "(2012)",
        "(2012)  ",
        "(2012-01-01) Title",
        "(2012x1080) Title",
        "(2012)\tTitle"
      })
  @DisplayName("Should preserve malformed parenthesized leading year as title text")
  void shouldPreserveMalformedParenthesizedLeadingYearAsTitleText(String filename) {
    var result = defaultVideoFileMetadataParser.parse(filename).orElseThrow();

    assertThat(result.title()).isEqualTo(filename.trim());
    assertThat(result.year()).isNull();
  }

  @Test
  @DisplayName("Should parse long title after leading year promptly")
  void shouldParseLongTitleAfterLeadingYearPromptly() {
    var title = "A".repeat(30_000);

    assertTimeoutPreemptively(
        Duration.ofMillis(500),
        () -> {
          var result = defaultVideoFileMetadataParser.parse("(2012) " + title).orElseThrow();

          assertThat(result.title()).isEqualTo(title);
          assertThat(result.year()).isEqualTo("2012");
        });
  }

  @Test
  @DisplayName("Should reject long blank title after leading year promptly")
  void shouldRejectLongBlankTitleAfterLeadingYearPromptly() {
    var filename = "(2012) " + " ".repeat(30_000);

    assertTimeoutPreemptively(
        Duration.ofMillis(500),
        () -> {
          var result = defaultVideoFileMetadataParser.parse(filename).orElseThrow();

          assertThat(result.title()).isEqualTo("(2012)");
          assertThat(result.year()).isNull();
        });
  }

  @Nested
  @DisplayName("Title and Year Extraction Tests")
  class SuccessfulTitleAndYearExtractionTests {

    @Builder
    record TestCase(String title, String year, String filename) {}

    private TestCase.TestCaseBuilder aCase() {
      return TestCase.builder();
    }

    @TestFactory
    @DisplayName("Should extract title and year when filename contains release metadata")
    Stream<DynamicNode> shouldExtractTitleAndYearWhenFilenameContainsReleaseMetadata() {
      return Stream.of(
              aCase().title("Garnet Vale").year("2002").filename("Garnet Vale 2002").build(),
              aCase().title("Garnet Vale").year("2002").filename("Garnet Vale (2002)").build(),
              aCase().title("Veldane").year("1988").filename("Veldane 1988").build(),
              aCase().title("Veldane").year("1988").filename("Veldane (1988)").build(),
              aCase().title("$").year("1973").filename("$ 1973").build(),
              aCase().title("$").year("1973").filename("$ (1973)").build(),
              aCase()
                  .title("Tricky Movie Name 2001")
                  .year("2012")
                  .filename("Tricky Movie Name 2001 2012")
                  .build(),
              aCase()
                  .title("Tricky Movie Name 2001")
                  .year("2012")
                  .filename("Tricky Movie Name 2001 (2012)")
                  .build(),
              aCase()
                  .title("Marsh Warden")
                  .year("2018")
                  .filename("Marsh Warden [Multi-Subs] 2018")
                  .build(),
              aCase()
                  .title("Marsh Warden")
                  .year("2018")
                  .filename("Marsh Warden [Multi-Subs] [2018]")
                  .build(),
              aCase()
                  .title("Marsh Warden")
                  .year("2018")
                  .filename("Marsh Warden [Multi-Subs] (2018)")
                  .build(),
              aCase()
                  .title("A Breezy Picture")
                  .year("1995")
                  .filename("[Multi-Subs] A Breezy Picture (1995)")
                  .build(),
              aCase()
                  .title("The.Improbable.Mass.of.Gentle.Static")
                  .year("2022")
                  .filename("The.Improbable.Mass.of.Gentle.Static.2022.HDR.2160p.WEB.H265")
                  .build(),
              aCase()
                  .title("The Movie Title")
                  .year("2010")
                  .filename(
                      "The Movie Title (2010) Ultimate Extended Edition [imdb-tt5203941][IMAX HYBRID][Bluray-1080p Proper][3D][DV HDR10][DTS 5.1][x264]")
                  .build(),
              aCase()
                  .title("Home Movie 2012-12-12")
                  .year("2012")
                  .filename("Home Movie 2012-12-12 2012")
                  .build(),
              aCase()
                  .title("3 nights to sail")
                  .year("2014")
                  .filename("3 nights to sail (2014)")
                  .build(),
              aCase()
                  .title("3.Nights.to.Sail")
                  .year("2014")
                  .filename("3.Nights.to.Sail.2014.720p.BluRay.x264.PELT")
                  .build(),
              aCase()
                  .title("Fern Warden")
                  .year("1988")
                  .filename("Fern Warden 1988 REMASTERED 1080p BluRay x264 AAC - Quill")
                  .build(),
              aCase()
                  .title("A Movie")
                  .year("1996")
                  .filename("A Movie (1996) - AnotherTitle 2019.mp4")
                  .build(),
              aCase()
                  .title("Meridian Glide")
                  .year("2016")
                  .filename("Meridian Glide - 2016 - WEBDL-1080p - x264 AC3")
                  .build(),
              aCase().title("No Space").year("2000").filename("No Space(2000)").build(),
              aCase().title("Mr. Bramble").year("2019").filename("Mr. Bramble 2019").build(),
              aCase().title("512").year("2006").filename("512 (2006)").build(),
              aCase().title("512 2").year("2006").filename("512 2 (2006)").build(),
              aCase().title("512 - 2").year("2006").filename("512 - 2 (2006)").build(),
              aCase()
                  .title("[HUM]")
                  .year("2007")
                  .filename("[HUM] (2007) - [REMUX-1080p][AC3 5.1].mkv")
                  .build(),
              aCase()
                  .title("Glint")
                  .year("2022")
                  .filename("Glint (2022) [WEBDL-1080p][EAC3 5.1][h264]-KLV.mkv")
                  .build(),
              aCase()
                  .title("3 Anchors")
                  .year("2009")
                  .filename("3 Anchors - (2009) - [Bluray-1080p][DTS-HD MA 5.1].mkv")
                  .build())
          .map(testCase ->
              DynamicTest.dynamicTest(
                  testCase.filename(),
                  () -> {
                    var result = defaultVideoFileMetadataParser.parse(testCase.filename());

                    assertThat(result.orElseThrow().title()).isEqualTo(testCase.title());
                    assertThat(result.orElseThrow().year()).isEqualTo(testCase.year());
                  }));
    }
  }

  @Nested
  @DisplayName("Title-Only Extraction Tests")
  class SuccessfulTitleExtractionTests {

    record TestCase(String title, String filename) {}

    @TestFactory
    @DisplayName("Should extract title without year when filename has no extractable release year")
    Stream<DynamicNode> shouldExtractTitleWithoutYearWhenFilenameHasNoExtractableReleaseYear() {
      return Stream.of(
              new TestCase("a", " a "),
              new TestCase("$", " $ "),
              new TestCase("2002", " 2002 "),
              new TestCase("Just a Title", "Just a Title"),
              new TestCase("Title With Future Year 3001", "Title With Future Year 3001"),
              new TestCase("Some Movie", "Some Movie 480p"),
              new TestCase("Some Movie", "Some Movie [480p]"),
              new TestCase("Home Movie 2012.12.12", "Home Movie 2012.12.12"),
              new TestCase("Home Movie 2012-12-12", "Home Movie 2012-12-12"),
              new TestCase("Known.Exclusion", "Known.Exclusion.4k"),
              new TestCase("Known.Exclusion", "Known.Exclusion.UltraHD"),
              new TestCase("Known.Exclusion", "Known.Exclusion.UHD"),
              new TestCase("Zuhdiyyat", "Zuhdiyyat"),
              new TestCase("Known.Exclusion", "Known.Exclusion.HDC"),
              new TestCase("Known.Exclusion", "Known.Exclusion.HDR"),
              new TestCase("Known.Exclusion", "Known.Exclusion.BDrip"),
              new TestCase("Known.Exclusion", "Known.Exclusion.BDrip-HDC"),
              new TestCase("Known.Exclusion", "Known.Exclusion.4K.UltraHD.HDR.BDrip-HDC"))
          .map(testCase ->
              DynamicTest.dynamicTest(
                  testCase.filename(),
                  () -> {
                    var result = defaultVideoFileMetadataParser.parse(testCase.filename());

                    assertThat(result.orElseThrow().title()).isEqualTo(testCase.title());
                    assertThat(result.orElseThrow().year()).isNull();
                  }));
    }
  }

  @Nested
  @DisplayName("Adversarial Metadata Extraction Tests")
  class AdversarialExtractionTests {

    @Builder
    record TestCase(String title, String year, String filename) {}

    private TestCase.TestCaseBuilder testCase() {
      return TestCase.builder();
    }

    @TestFactory
    @DisplayName("Should extract metadata when filename contains adversarial numbering or scripts")
    Stream<DynamicNode> shouldExtractMetadataWhenFilenameContainsAdversarialNumberingOrScripts() {
      return Stream.of(
              testCase()
                  .title("Iron Orchard 1974")
                  .year("2011")
                  .filename("Iron Orchard 1974 (2011)")
                  .build(),
              testCase().title("2049").year("2019").filename("2049 (2019)").build(),
              testCase()
                  .title("480 Velvet Antenna")
                  .year(null)
                  .filename("480 Velvet Antenna")
                  .build(),
              testCase().title("銅の子午線　特別版").year("2016").filename("銅の子午線　特別版 (2016)").build(),
              testCase().title("달빛 수리공").year("2021").filename("[MOKSA] 달빛 수리공 (2021)").build(),
              testCase()
                  .title("Медный меридиан")
                  .year("1987")
                  .filename("Медный меридиан (1987)")
                  .build(),
              testCase()
                  .title("Paper Comet ½")
                  .year("2003")
                  .filename("Paper Comet ½ (2003)")
                  .build(),
              testCase()
                  .title("Paper Comet")
                  .year(null)
                  .filename("Paper Comet [1920x1080]")
                  .build(),
              testCase()
                  .title("Signal Garden")
                  .year("2019")
                  .filename("Signal Garden 2019 x264")
                  .build(),
              testCase()
                  .title("Quiet Alloy")
                  .year("2014")
                  .filename("Quiet Alloy – 2014 – WEBDL-1080p")
                  .build(),
              // U+0301 combining acute: the decomposed (NFD) form must survive unnormalized.
              testCase()
                  .title("Clémentine Harvest")
                  .year("2015")
                  .filename("Clémentine Harvest (2015)")
                  .build())
          .map(testCase ->
              DynamicTest.dynamicTest(
                  testCase.filename(),
                  () -> {
                    var result = defaultVideoFileMetadataParser.parse(testCase.filename());

                    assertThat(result.orElseThrow().title()).isEqualTo(testCase.title());
                    assertThat(result.orElseThrow().year()).isEqualTo(testCase.year());
                  }));
    }
  }

  @Nested
  @DisplayName("Unsuccessful Metadata Extraction Tests")
  class UnsuccessfulExtractionTests {

    @Builder
    record TestCase(String name, String input) {}

    private TestCase.TestCaseBuilder testCase() {
      return TestCase.builder();
    }

    @TestFactory
    @DisplayName("Should return empty when filename has no metadata")
    Stream<DynamicNode> shouldReturnEmptyWhenFilenameHasNoMetadata() {
      return Stream.of(
              testCase().name("when given null input").input(null).build(),
              testCase().name("when given empty input").input("").build(),
              testCase().name("when given blank input").input(" ").build())
          .map(testCase ->
              DynamicTest.dynamicTest(
                  testCase.name(),
                  () -> {
                    var result = defaultVideoFileMetadataParser.parse(testCase.input());

                    assertTrue(result.isEmpty());
                  }));
    }
  }
}
