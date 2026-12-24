package com.streamarr.server.services.parsers.show;

import com.streamarr.server.services.parsers.MetadataParser;
import com.streamarr.server.services.parsers.show.regex.EpisodeRegexContainer;
import com.streamarr.server.services.parsers.show.regex.EpisodeRegexFixtures;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Order(0)
public class EpisodePathMetadataParser implements MetadataParser<EpisodePathResult> {

  // Values 200-1927 are ambiguous video resolutions (e.g. 1920x1080). The first regular
  // TV broadcast was in 1928, so anything below that in the ambiguous range is rejected.
  public static final int EARLIEST_TV_BROADCAST_YEAR = 1928;

  private static final String ENDING_EPISODE_NUMBER = "endingepnumber";
  private static final Pattern EXTRA_EPISODE = Pattern.compile("(?i)\\G(?: *- *)?(?:s\\d+)?e\\d+");
  private static final Pattern RANGE_OR_VERSION =
      Pattern.compile("(?i)\\G(?:-\\d{1,3}(?:x\\d{1,3})?|v\\d+)\\b");
  private static final Pattern YEAR_ONLY = Pattern.compile("\\(\\d{4}\\)");
  private static final Pattern RELEASE_GROUP = Pattern.compile("^-[A-Z0-9]{2}[a-zA-Z0-9]*$");
  private static final List<Pattern> RELEASE_TAGS =
      List.of(
          Pattern.compile("[\\[{]"),
          Pattern.compile("(?i)\\b(?:\\d{3,4}[pi]|\\d+bit|4k)\\b"),
          Pattern.compile("(?i)\\b(?:web-?dl|webrip|blu-?ray|dvdrip|b[rd]rip)\\b"),
          Pattern.compile("(?i)\\b(?:[xh]\\.?26[45]|hevc|xvid|aac\\d*)\\b"),
          Pattern.compile("(?i)\\b(?:ddp\\d+|hdr10)\\b"),
          Pattern.compile("(?i)\\b(?:[hs]dtv|dvd|raw-hd)(?=$|[-)])"));
  private static final Pattern LAST_WORD =
      Pattern.compile("(?i)\\b(dolby vision|[a-z0-9]+)[ .-]*$");
  private static final Set<String> RELEASE_QUALIFIERS =
      Set.of(
          "amzn",
          "nf",
          "dsnp",
          "hmax",
          "atvp",
          "pcok",
          "pmtp",
          "hulu",
          "subbed",
          "dv",
          "web",
          "repack",
          "proper",
          "internal",
          "real",
          "french",
          "german",
          "ita",
          "eng",
          "multi",
          "dl",
          "dolby vision",
          "hdr",
          "hdtv");

  private final EpisodeRegexFixtures episodeRegexFixtures;

  // "05 Episode Title" needs a season prefix. Keep unrelated folder text out of episode patterns.
  public Optional<EpisodePathResult> parseInSeason(String filename, int seasonNumber) {
    return parse("Season " + seasonNumber + "/" + filename);
  }

  public Optional<EpisodePathResult> parse(String filename) {
    var optionalResult =
        episodeRegexFixtures.getStandardRegexContainerList().stream()
            .map(regexContainer -> attemptMatch(filename, regexContainer))
            .filter(episodePathResult ->
                episodePathResult.isPresent() && episodePathResult.get().isSuccess())
            .findFirst()
            .flatMap(i -> i);

    if (optionalResult.isEmpty()) {
      return optionalResult;
    }

    var episodePathResult = optionalResult.get();

    if (isNotMissingInfo(episodePathResult)) {
      return optionalResult;
    }

    return Optional.of(fillAdditionalInfo(filename, episodePathResult));
  }

  private Optional<EpisodePathResult> attemptMatch(
      String filename, EpisodeRegexContainer regexContainer) {
    return switch (regexContainer) {
      case EpisodeRegexContainer.DateRegex d -> attemptDateMatch(d.regex(), filename);
      case EpisodeRegexContainer.NamedGroupRegex d -> attemptNamedMatch(d.regex(), filename);
      case EpisodeRegexContainer.IndexedGroupRegex d -> attemptIndexedMatch(d.regex(), filename);
    };
  }

  private Optional<EpisodePathResult> attemptDateMatch(Pattern pattern, String filename) {
    var originalFilename = filename;
    // This is a hack to handle wmc naming
    filename = filename.replace('_', '-');

    var match = pattern.matcher(filename);

    if (!match.matches()) {
      return Optional.empty();
    }

    var year = Integer.parseInt(match.group("year"));
    var month = Integer.parseInt(match.group("month"));
    var day = Integer.parseInt(match.group("day"));

    var parsedDate = LocalDate.of(year, month, day);
    var seriesName = extractSeriesNameBeforeDate(originalFilename, match);

    return Optional.of(
        EpisodePathResult.builder()
            .date(parsedDate)
            .seriesName(seriesName)
            .success(true)
            .onlyDate(true)
            .build());
  }

  private String extractSeriesNameBeforeDate(String originalFilename, Matcher match) {
    var dateStart =
        Math.min(match.start("year"), Math.min(match.start("month"), match.start("day")));
    var lastSep = Math.max(originalFilename.lastIndexOf('/'), originalFilename.lastIndexOf('\\'));

    if (lastSep + 1 >= dateStart) {
      return null;
    }

    var nameCandidate = originalFilename.substring(lastSep + 1, dateStart);
    var cleaned = cleanSeriesName(nameCandidate);
    return StringUtils.isBlank(cleaned) ? null : cleaned;
  }

  private Optional<EpisodePathResult> attemptNamedMatch(Pattern pattern, String filename) {
    var match = pattern.matcher(filename);

    if (!match.matches()) {
      return Optional.empty();
    }

    var episodeNumber = getIntFromGroup(match, "epnumber");
    var seasonNumber = getIntFromGroup(match, "seasonnumber");
    var endingEpisodeNumber = getAndValidateEndingEpisodeNumber(filename, episodeNumber, match);
    var seriesName = getSeriesName(match);
    var lastNumber = endingEpisodeNumber.isPresent() ? ENDING_EPISODE_NUMBER : "epnumber";

    return Optional.of(
        EpisodePathResult.builder()
            .seasonNumber(seasonNumber)
            .episodeNumber(episodeNumber)
            .episodeTitle(
                episodeNumber.isPresent() ? episodeTitle(filename, match.end(lastNumber)) : null)
            .endingEpisodeNumber(endingEpisodeNumber)
            .seriesName(seriesName)
            .success(isValidResult(episodeNumber, seasonNumber))
            .build());
  }

  private Optional<EpisodePathResult> attemptIndexedMatch(Pattern pattern, String filename) {
    var match = pattern.matcher(filename);

    if (!match.matches()) {
      return Optional.empty();
    }

    var seasonNumber = getIntFromGroup(match, 1);
    var episodeNumber = getIntFromGroup(match, 2);

    return Optional.of(
        EpisodePathResult.builder()
            .seasonNumber(seasonNumber)
            .episodeNumber(episodeNumber)
            .episodeTitle(episodeTitle(filename, match.end(2)))
            .success(isValidResult(episodeNumber, seasonNumber))
            .build());
  }

  private static String episodeTitle(String filename, int start) {
    if (start <= FilenameUtils.indexOfLastSeparator(filename)) {
      return "";
    }

    var suffix = FilenameUtils.removeExtension(filename.substring(start)).replace('_', ' ');
    suffix = EXTRA_EPISODE.matcher(suffix).replaceAll("");
    suffix = RANGE_OR_VERSION.matcher(suffix).replaceAll("");
    if (RELEASE_GROUP.matcher(suffix).matches()) {
      return "";
    }

    int end = suffix.length();
    for (var pattern : RELEASE_TAGS) {
      var tag = pattern.matcher(suffix);
      if (tag.find()) {
        end = Math.min(end, tag.start());
      }
    }

    var title = suffix.substring(0, end);
    if (end < suffix.length()) {
      title = stripReleaseQualifiers(title);
    }

    var cleaned = StringUtils.normalizeSpace(StringUtils.strip(title.replace('.', ' '), " -"));
    if (YEAR_ONLY.matcher(cleaned).matches()
        || cleaned.codePoints().noneMatch(Character::isLetterOrDigit)) {
      return "";
    }

    return cleaned;
  }

  private static String stripReleaseQualifiers(String title) {
    int opening = title.lastIndexOf('(');
    if (opening > title.lastIndexOf(')')) {
      title = title.substring(0, opening);
    }

    var word = LAST_WORD.matcher(title.replace('.', ' '));
    while (word.find() && RELEASE_QUALIFIERS.contains(word.group(1).toLowerCase(Locale.ROOT))) {
      word.region(0, word.start());
    }

    var prefix = title.substring(0, word.regionEnd());
    return StringUtils.strip(prefix, " -").isEmpty() || prefix.endsWith(".") ? prefix : title;
  }

  private OptionalInt getAndValidateEndingEpisodeNumber(
      String filename, OptionalInt episodeNumber, Matcher match) {
    var endingEpisodeNumber = getIntFromGroup(match, ENDING_EPISODE_NUMBER);

    if (endingEpisodeNumber.isEmpty()) {
      return endingEpisodeNumber;
    }

    if (isDuplicateEpisodeAndEndingEpisode(episodeNumber, endingEpisodeNumber)) {
      return OptionalInt.empty();
    }

    var endingNumberGroupEndIndex = match.end(ENDING_EPISODE_NUMBER);

    // An ending number followed by digits, 'p' or 'i' is a resolution, so "s09e14-1080p.mkv" is not
    // a multi-episode from E14 to E108.
    if (endingNumberGroupEndIndex >= filename.length()
        || "0123456789iIpP".indexOf(filename.charAt(endingNumberGroupEndIndex)) < 0) {
      return endingEpisodeNumber;
    }

    return OptionalInt.empty();
  }

  private String getSeriesName(Matcher match) {
    try {
      var seriesName = match.group("seriesname");
      return StringUtils.isBlank(seriesName) ? null : cleanSeriesName(seriesName);
    } catch (IllegalArgumentException _) {
      return null;
    }
  }

  private OptionalInt getIntFromGroup(Matcher match, String groupName) {
    try {
      return stringToOptionalIntConverter(match.group(groupName));
    } catch (IllegalArgumentException _) {
      return OptionalInt.empty();
    }
  }

  private OptionalInt getIntFromGroup(Matcher match, int groupIndex) {
    try {
      return stringToOptionalIntConverter(match.group(groupIndex));
    } catch (IndexOutOfBoundsException _) {
      return OptionalInt.empty();
    }
  }

  private OptionalInt stringToOptionalIntConverter(String input) {
    if (StringUtils.isBlank(input)) {
      return OptionalInt.empty();
    }

    return tryStringToOptionalIntConversion(input);
  }

  private OptionalInt tryStringToOptionalIntConversion(String input) {
    try {
      return OptionalInt.of(Integer.parseInt(input));
    } catch (NumberFormatException _) {
      return OptionalInt.empty();
    }
  }

  private boolean isValidResult(OptionalInt episodeNumber, OptionalInt seasonNumber) {
    return episodeNumber.isPresent()
        && (seasonNumber.isEmpty() || isValidSeasonNumber(seasonNumber.getAsInt()));
  }

  private boolean isValidSeasonNumber(int seasonNumber) {
    return (seasonNumber < 200 || seasonNumber >= EARLIEST_TV_BROADCAST_YEAR)
        && seasonNumber <= 2500;
  }

  private String cleanSeriesName(String input) {
    return input.trim().replaceAll("(^[_.-]++)|([_.-]++$)", "").trim();
  }

  private EpisodePathResult fillAdditionalInfo(String filename, EpisodePathResult result) {

    var multipleEpisodeRegexContainerSet =
        new ArrayList<>(episodeRegexFixtures.getMultipleEpisodeRegexContainerList());

    if (StringUtils.isBlank(result.getSeriesName())) {
      multipleEpisodeRegexContainerSet.addAll(
          0,
          episodeRegexFixtures.getStandardRegexContainerList().stream()
              .filter(EpisodeRegexContainer.NamedGroupRegex.class::isInstance)
              .toList());
    }

    return fillAdditionalInfo(filename, result, multipleEpisodeRegexContainerSet);
  }

  private EpisodePathResult fillAdditionalInfo(
      String filename, EpisodePathResult result, List<EpisodeRegexContainer> expressions) {
    EpisodePathResult.EpisodePathResultBuilder builder = result.toBuilder();

    for (var expression : expressions) {
      var newResultOptional = attemptMatch(filename, expression);

      if (newResultOptional.isEmpty() || !newResultOptional.get().isSuccess()) {
        continue;
      }

      var newResult = newResultOptional.get();

      if (StringUtils.isBlank(result.getSeriesName())
          && StringUtils.isNotBlank(newResult.getSeriesName())) {
        builder.seriesName(newResult.getSeriesName());
      }

      if (isDuplicateEpisodeAndEndingEpisode(
          result.getEpisodeNumber(), newResult.getEndingEpisodeNumber())) {
        continue;
      }

      if (result.getEndingEpisodeNumber().isEmpty() && result.getEpisodeNumber().isPresent()) {
        builder.endingEpisodeNumber(newResult.getEndingEpisodeNumber());
      }

      if (isNotMissingInfo(result)) {
        break;
      }
    }

    return builder.build();
  }

  private boolean isDuplicateEpisodeAndEndingEpisode(
      OptionalInt episodeNumber, OptionalInt endingEpisodeNumber) {
    return (episodeNumber.isPresent() && endingEpisodeNumber.isPresent())
        && (episodeNumber.getAsInt() == endingEpisodeNumber.getAsInt());
  }

  private boolean isNotMissingInfo(EpisodePathResult result) {
    return StringUtils.isNotBlank(result.getSeriesName())
        && result.getEndingEpisodeNumber().isPresent();
  }
}
