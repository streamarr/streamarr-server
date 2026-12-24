package com.streamarr.server.services.parsers.video;

import static com.streamarr.server.services.parsers.ParserPatterns.EXTERNAL_ID_TAG;

import com.streamarr.server.services.parsers.MetadataParser;
import com.streamarr.server.services.validation.VideoExtensionValidator;
import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

@Service
@Order(100)
@RequiredArgsConstructor
public class DefaultVideoFileMetadataParser implements MetadataParser<VideoFileParserResult> {

  private static final String TRAILING_SYMBOLS = "-–—";
  private static final String PREFERRED_YEAR_SEPARATORS = "_.()[]-";
  private static final String SUPPORTED_YEAR_SEPARATORS = " _.()[]-";
  private static final String INVALID_TITLE_ENDINGS = "_,.-";
  private static final String TEXT_BEFORE_ID_ENDINGS = " _,.-–—[{(";
  private static final String TITLE_BEFORE_ID_ENDINGS = " _,.[{(";
  private static final String TEXT_AFTER_ID_STARTS = " _,.-–—]})";
  private static final Pattern ID_TAG_OR_YEAR_REGEX =
      Pattern.compile("(?:" + EXTERNAL_ID_TAG.pattern() + ")|(?<year>(?:19|20)\\d{2})");
  private static final Pattern LEADING_YEAR_REGEX =
      Pattern.compile("^\\((?<year>(?:19|20)\\d{2})\\) +(?<title>\\S.*)$", Pattern.DOTALL);
  private static final Pattern INVALID_YEAR_SUFFIX_REGEX =
      Pattern.compile("\\d|[xX]\\d{3}|\\W\\d{2}\\W\\d{2}");
  private static final Pattern TAG_REGEX =
      Pattern.compile("^\\s*\\[[^]]+](?!\\.\\w+$)\\s*(?<cleaned>.+)");
  private static final String WORD_SEPARATOR = "[ _,.()\\[\\]\\-]";
  private static final String TECHNICAL_WORDS =
      "3d|sbs|tab|hsbs|htab|mvc|HDR|HDC|UHD|UltraHD|4k|ac3|dts|dc|divx|divx5|dsr|dsrip|dvd|dvdrip|dvdscr|dvdscreener|screener|dvdivx|fs|hdtv|hdrip|hdtvrip|multisubs|ntsc|ogg|ogm|pdtv|repack|rerip|cd[1-9]|r3|r5|bd5|bd|se|svcd|read.nfo|nfofix|ws|telesync|ts|telecine|tc|brrip|bdrip|480p|480i|576p|576i|720p|720i|1080p|1080i|2160p|hrhd|hrhdtv|hddvd|bluray|blu-ray|x264|x265|h264|xvid|xvidvd|www.www|AAC";
  private static final String WORDS_ALSO_USED_AS_TITLES =
      "custom|dutch|cam|fragment|internal|limited|pal|proper|retail|swedish|german|unrated|xxx|\\[.*]";
  private static final Pattern KNOWN_WORD_EXCLUSIONS_REGEX =
      Pattern.compile(
          "%s(%s|%s)(%s|$)"
              .formatted(
                  WORD_SEPARATOR, TECHNICAL_WORDS, WORDS_ALSO_USED_AS_TITLES, WORD_SEPARATOR),
          Pattern.CASE_INSENSITIVE);
  private static final Pattern LEADING_TECHNICAL_WORD_REGEX =
      Pattern.compile(
          "^(%s)(%s|$)".formatted(TECHNICAL_WORDS, WORD_SEPARATOR), Pattern.CASE_INSENSITIVE);

  private final VideoExtensionValidator videoExtensionValidator;

  public Optional<VideoFileParserResult> parse(String filename) {

    if (StringUtils.isBlank(filename)) {
      return Optional.empty();
    }

    var name = withoutExtensionAfterId(filename);
    var extractedMetadata = extractTitleAndYear(name);

    if (extractedMetadata.isPresent()) {
      return resultFromTitleAndYear(extractedMetadata.orElseThrow());
    }

    return resultFromFilenameAsTitle(name);
  }

  // Otherwise the extension would be the only text left, and become the title.
  private String withoutExtensionAfterId(String filename) {
    if (!videoExtensionValidator.validate(StringUtils.substringAfterLast(filename, "."))) {
      return filename;
    }

    var stem = StringUtils.substringBeforeLast(filename, ".");
    var parts = EXTERNAL_ID_TAG.split(stem, -1);
    var endsWithId =
        parts.length > 1 && StringUtils.containsOnly(parts[parts.length - 1], TEXT_AFTER_ID_STARTS);

    return endsWithId ? stem : filename;
  }

  private Optional<VideoFileParserResult> resultFromTitleAndYear(ExtractedMetadata metadata) {
    if (StringUtils.isBlank(metadata.rawTitle())) {
      return Optional.empty();
    }

    return Optional.of(
        VideoFileParserResult.builder()
            .title(cleanTitle(metadata.rawTitle(), metadata.endsAtYear()))
            .year(cleanYear(metadata.year()))
            .build());
  }

  private Optional<VideoFileParserResult> resultFromFilenameAsTitle(String filename) {
    var cleanedInput = cleanTitle(filename, false);

    if (StringUtils.isBlank(cleanedInput)) {
      return Optional.empty();
    }

    return Optional.of(VideoFileParserResult.builder().title(cleanedInput).build());
  }

  private Optional<ExtractedMetadata> extractTitleAndYear(String filename) {
    var blankTitleMatch = Optional.<ExtractedMetadata>empty();

    for (var separatorMode : YearSeparatorMode.values()) {
      var extractedMetadata = findLastYear(filename, separatorMode);

      if (extractedMetadata.isEmpty()) {
        continue;
      }

      var metadata = extractedMetadata.orElseThrow();

      if (StringUtils.isNotBlank(metadata.rawTitle())) {
        return extractedMetadata;
      }

      blankTitleMatch = extractedMetadata;
    }

    var leadingYear = extractLeadingYear(filename.trim());

    if (leadingYear.isPresent()) {
      return leadingYear;
    }

    return blankTitleMatch;
  }

  private Optional<ExtractedMetadata> extractLeadingYear(String filename) {
    var matcher = LEADING_YEAR_REGEX.matcher(filename);

    if (!matcher.matches()) {
      return Optional.empty();
    }

    return Optional.of(new ExtractedMetadata(matcher.group("title"), matcher.group("year"), false));
  }

  private Optional<ExtractedMetadata> findLastYear(
      String filename, YearSeparatorMode separatorMode) {
    var yearMatcher = ID_TAG_OR_YEAR_REGEX.matcher(filename);
    ExtractedMetadata lastMatch = null;

    while (yearMatcher.find()) {
      if (yearMatcher.group("year") == null || hasInvalidYearSuffix(filename, yearMatcher.end())) {
        continue;
      }

      var rawTitle = rawTitleBeforeYear(filename.substring(0, yearMatcher.start()), separatorMode);

      if (rawTitle.isPresent()) {
        lastMatch = new ExtractedMetadata(rawTitle.orElseThrow(), yearMatcher.group(), true);
      }
    }

    return Optional.ofNullable(lastMatch);
  }

  private Optional<String> rawTitleBeforeYear(String value, YearSeparatorMode separatorMode) {
    return switch (separatorMode) {
      case PREFERRED -> rawTitleBeforePreferredSeparator(value);
      case SUPPORTED -> rawTitleBeforeSupportedSeparator(value);
    };
  }

  private Optional<String> rawTitleBeforePreferredSeparator(String value) {
    var separatorIndex = value.length() - 1;

    if (separatorIndex <= 0 || !contains(PREFERRED_YEAR_SEPARATORS, value.charAt(separatorIndex))) {
      return Optional.empty();
    }

    if (contains(INVALID_TITLE_ENDINGS, value.charAt(separatorIndex - 1))) {
      return Optional.empty();
    }

    return Optional.of(value.substring(0, separatorIndex));
  }

  private Optional<String> rawTitleBeforeSupportedSeparator(String value) {
    var separatorIndex = value.length() - 1;

    if (separatorIndex <= 0 || !contains(SUPPORTED_YEAR_SEPARATORS, value.charAt(separatorIndex))) {
      return Optional.empty();
    }

    while (separatorIndex > 0
        && contains(INVALID_TITLE_ENDINGS, value.charAt(separatorIndex - 1))) {
      separatorIndex--;
    }

    if (separatorIndex == 0) {
      return Optional.empty();
    }

    return Optional.of(value.substring(0, separatorIndex));
  }

  private boolean contains(String characters, char candidate) {
    return characters.indexOf(candidate) >= 0;
  }

  private boolean hasInvalidYearSuffix(String filename, int yearEnd) {
    return INVALID_YEAR_SUFFIX_REGEX.matcher(filename.substring(yearEnd)).lookingAt();
  }

  private String cleanTitle(String rawTitle, boolean endsAtYear) {
    var parts = EXTERNAL_ID_TAG.split(rawTitle, -1);

    if (parts.length == 1) {
      return cleanTitlePart(rawTitle);
    }

    // With no year behind it, the text after the last id can be release information such as 1080p.
    var titleParts = endsAtYear ? parts.length : parts.length - 1;

    return IntStream.range(0, parts.length)
        .mapToObj(index -> cleanTextAroundIds(parts, index))
        .filter(StringUtils::isNotBlank)
        .findFirst()
        .or(() -> titleLikeReleaseTag(Arrays.stream(parts, 0, titleParts)))
        .orElseGet(() -> idTagIn(rawTitle));
  }

  // Beside an id, titles such as [REC] and Cam look like release tags. A dash still marks a group.
  private Optional<String> titleLikeReleaseTag(Stream<String> titleParts) {
    return titleParts
        .map(text -> StringUtils.stripStart(text, TEXT_AFTER_ID_STARTS))
        .map(text -> StringUtils.stripEnd(text, TITLE_BEFORE_ID_ENDINGS))
        .filter(text -> !LEADING_TECHNICAL_WORD_REGEX.matcher(text).find())
        .map(this::cleanTitlePart)
        .map(title -> StringUtils.stripStart(title, TEXT_AFTER_ID_STARTS))
        .map(title -> StringUtils.stripEnd(title, TEXT_BEFORE_ID_ENDINGS))
        .filter(StringUtils::isNotBlank)
        .findFirst();
  }

  private String cleanTextAroundIds(String[] parts, int index) {
    var title = cleanTitlePart(parts[index]);

    if (index > 0) {
      title = StringUtils.stripStart(title, TEXT_AFTER_ID_STARTS);
    }

    if (index < parts.length - 1) {
      title = StringUtils.stripEnd(title, TEXT_BEFORE_ID_ENDINGS);
    }

    return title;
  }

  // A result without a title would skip the direct id lookup.
  private String idTagIn(String rawTitle) {
    var idMatcher = EXTERNAL_ID_TAG.matcher(rawTitle);

    return idMatcher.find() ? idMatcher.group() : "";
  }

  private String cleanTitlePart(String titlePart) {
    var cleanTitle = titlePart.trim();

    cleanTitle = removeExclusions(cleanTitle);
    cleanTitle = removeTags(cleanTitle);
    cleanTitle = removeTrailingSymbols(cleanTitle);

    return cleanTitle.trim();
  }

  private String removeExclusions(String title) {
    var exclusionMatcher = KNOWN_WORD_EXCLUSIONS_REGEX.matcher(title);

    if (!exclusionMatcher.find()) {
      return title;
    }

    return title.substring(0, exclusionMatcher.start());
  }

  private String removeTags(String title) {
    var tagMatcher = TAG_REGEX.matcher(title);

    if (!tagMatcher.matches()) {
      return title;
    }

    return tagMatcher.group("cleaned");
  }

  private String removeTrailingSymbols(String title) {
    var end = title.length();

    while (end > 0 && TRAILING_SYMBOLS.indexOf(title.charAt(end - 1)) >= 0) {
      end--;
    }

    return title.substring(0, end);
  }

  private String cleanYear(String year) {
    return year.trim();
  }

  private record ExtractedMetadata(String rawTitle, String year, boolean endsAtYear) {}

  private enum YearSeparatorMode {
    PREFERRED,
    SUPPORTED
  }
}
