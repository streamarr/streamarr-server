package com.streamarr.server.services.parsers.show;

import com.streamarr.server.services.parsers.MetadataParser;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.regex.Pattern;
import lombok.Builder;
import org.springframework.stereotype.Service;

@Service
public class SeasonPathMetadataParser implements MetadataParser<SeasonPathMetadataParser.Result> {

  private static final List<String> SEASON_FOLDER_NAMES =
      List.of("season", "sæson", "temporada", "saison", "staffel", "series", "сезон", "stagione");
  private static final Pattern TITLED_SEASON =
      Pattern.compile(
          "(?:"
              + String.join("|", SEASON_FOLDER_NAMES)
              + ")\\s*+\\d++\\s++(?:-\\s++\\S.*|\\(\\d{4}\\))");

  private static final Pattern EPISODE_RELEASE =
      Pattern.compile("s\\d++[._ -]*+e(?:p(?:isode)?+[._ -]*+)?+\\d");

  public record Result(OptionalInt seasonNumber, boolean isSeasonFolder) {
    @Builder
    // compact constructor for @Builder
    public Result {}
  }

  public Optional<Result> parse(String folderName) {
    if (folderName.isBlank()) {
      return Optional.of(
          Result.builder().seasonNumber(OptionalInt.empty()).isSeasonFolder(false).build());
    }

    return Optional.of(getSeasonNumberFromFolderName(folderName));
  }

  private Result getSeasonNumberFromFolderName(String folderName) {
    var directoryName = folderName.toLowerCase(Locale.ROOT);

    var specialAliasResult = evaluatePathForSpecialAliases(directoryName);

    if (specialAliasResult.isPresent()) {
      return specialAliasResult.get();
    }

    var numericFolderResult = evaluatePathForNumericSeasonFolders(directoryName);

    if (numericFolderResult.isPresent()) {
      return numericFolderResult.get();
    }

    var shortNameResult = evaluatePathForOptimisticShortName(directoryName);

    if (shortNameResult.isPresent()) {
      return shortNameResult.get();
    }

    var folderEvaluationResult = evaluatePathUsingFolderNames(directoryName);

    if (folderEvaluationResult.isPresent() && folderEvaluationResult.get().isSeasonFolder()) {
      return folderEvaluationResult.get();
    }

    return evaluatePathUsingParts(directoryName)
        .or(() -> folderEvaluationResult)
        .orElseGet(
            () -> Result.builder().seasonNumber(OptionalInt.empty()).isSeasonFolder(false).build());
  }

  private Optional<Result> evaluatePathForSpecialAliases(String path) {
    var trimmedPath = path.trim();

    if (!trimmedPath.equals("specials") && !trimmedPath.equals("extras")) {
      return Optional.empty();
    }

    return Optional.of(
        Result.builder().seasonNumber(OptionalInt.of(0)).isSeasonFolder(true).build());
  }

  private Optional<Result> evaluatePathForNumericSeasonFolders(String path) {
    var result = tryStringToOptionalIntConversion(path);

    if (result.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(Result.builder().seasonNumber(result).isSeasonFolder(true).build());
  }

  private OptionalInt tryStringToOptionalIntConversion(String input) {
    try {
      return OptionalInt.of(Integer.parseInt(input));
    } catch (NumberFormatException _) {
      return OptionalInt.empty();
    }
  }

  private Optional<Result> evaluatePathForOptimisticShortName(String path) {
    if (!path.startsWith("s")) {
      return Optional.empty();
    }

    var seasonNumberString = path.substring(1);

    var result = tryStringToOptionalIntConversion(seasonNumberString);

    if (result.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(Result.builder().seasonNumber(result).isSeasonFolder(true).build());
  }

  private Optional<Result> evaluatePathUsingFolderNames(String path) {
    if (SEASON_FOLDER_NAMES.stream().noneMatch(path::contains)) {
      return Optional.empty();
    }

    return getSeasonNumberFromPathSubstring(path);
  }

  private Optional<Result> getSeasonNumberFromPathSubstring(String path) {
    var numericStart = indexOfFirstDigitOutsideParentheses(path);

    if (numericStart == -1) {
      return Optional.of(
          Result.builder().seasonNumber(OptionalInt.empty()).isSeasonFolder(false).build());
    }

    var numericEnd = endOfDigitRun(path, numericStart);
    var optionalSeasonNumber =
        tryStringToOptionalIntConversion(path.substring(numericStart, numericEnd));

    if (optionalSeasonNumber.isPresent()) {
      return Optional.of(
          Result.builder()
              .seasonNumber(optionalSeasonNumber)
              .isSeasonFolder(numericEnd == path.length() || TITLED_SEASON.matcher(path).matches())
              .build());
    }

    return Optional.empty();
  }

  private static int indexOfFirstDigitOutsideParentheses(String path) {
    var parenthesisDepth = 0;

    for (var i = 0; i < path.length(); i++) {
      var ch = path.charAt(i);

      if (ch == '(') {
        parenthesisDepth++;
      }

      if (ch == ')') {
        parenthesisDepth = Math.max(0, parenthesisDepth - 1);
      }

      if (Character.isDigit(ch) && parenthesisDepth == 0) {
        return i;
      }
    }

    return -1;
  }

  private static int endOfDigitRun(String path, int start) {
    var end = start;

    while (end < path.length() && Character.isDigit(path.charAt(end))) {
      end++;
    }

    return end;
  }

  private Optional<Result> evaluatePathUsingParts(String path) {
    if (EPISODE_RELEASE.matcher(path).find()) {
      return Optional.empty();
    }

    var seasons =
        Arrays.stream(path.split("[._ -]", -1))
            .map(this::tryGetSeasonNumberFromPart)
            .flatMapToInt(OptionalInt::stream)
            .distinct()
            .limit(2)
            .toArray();
    if (seasons.length != 1) {
      return Optional.empty();
    }

    return Optional.of(new Result(OptionalInt.of(seasons[0]), true));
  }

  private OptionalInt tryGetSeasonNumberFromPart(String part) {
    if (part.length() < 2 || !part.startsWith("s")) {
      return OptionalInt.empty();
    }

    return tryStringToOptionalIntConversion(part.substring(1));
  }
}
