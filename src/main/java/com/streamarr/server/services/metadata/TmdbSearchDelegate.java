package com.streamarr.server.services.metadata;

import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.Found;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.NotFound;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.TemporarilyUnavailable;
import com.streamarr.server.services.metadata.TmdbSearchResultScorer.CandidateResult;
import com.streamarr.server.services.metadata.tmdb.TmdbApiException;
import com.streamarr.server.services.metadata.tmdb.TmdbFindResults;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import java.io.IOException;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class TmdbSearchDelegate {

  private final TheMovieDatabaseHttpService theMovieDatabaseHttpService;

  @FunctionalInterface
  public interface DirectLookup {
    RemoteSearchResult lookup(String externalId) throws IOException, InterruptedException;
  }

  @FunctionalInterface
  public interface TextSearch<R> {
    List<R> search(VideoFileParserResult videoInfo) throws IOException, InterruptedException;
  }

  @FunctionalInterface
  public interface AlternativeTitleLookup<R> {
    List<String> lookup(R result) throws IOException, InterruptedException;
  }

  @Builder
  public record TextSearchSteps<R>(
      @NonNull TextSearch<R> search,
      @NonNull Function<R, CandidateResult> candidate,
      @NonNull AlternativeTitleLookup<R> alternativeTitles,
      @NonNull Function<R, RemoteSearchResult> result) {}

  private record Candidate<R>(@NonNull R result, @NonNull CandidateResult scoring) {}

  public MetadataSearchOutcome search(
      VideoFileParserResult videoInformation,
      Function<TmdbFindResults, Optional<RemoteSearchResult>> findResultExtractor,
      DirectLookup directLookup,
      Function<VideoFileParserResult, MetadataSearchOutcome> textSearch) {
    var findResult = searchByExternalId(videoInformation, findResultExtractor, directLookup);
    if (findResult instanceof Found) {
      return findResult;
    }

    if (findResult instanceof TemporarilyUnavailable(var cause)
        && cause instanceof InterruptedException) {
      return findResult;
    }

    var textResult = textSearch.apply(videoInformation);
    if (!(textResult instanceof NotFound)) {
      return textResult;
    }

    if (findResult instanceof TemporarilyUnavailable) {
      return findResult;
    }

    return textResult;
  }

  public <R> MetadataSearchOutcome searchByText(
      VideoFileParserResult videoInformation, TextSearchSteps<R> steps) {
    try {
      var results = steps.search().search(videoInformation);

      if (results.isEmpty() && StringUtils.isNotBlank(videoInformation.year())) {
        var withoutYear =
            VideoFileParserResult.builder()
                .title(videoInformation.title())
                .externalId(videoInformation.externalId())
                .externalSource(videoInformation.externalSource())
                .build();
        results = steps.search().search(withoutYear);
      }

      if (results.isEmpty()) {
        return new NotFound();
      }

      var candidates =
          results.stream()
              .map(result -> new Candidate<>(result, steps.candidate().apply(result)))
              .toList();
      var match = bestMatch(videoInformation, candidates).map(steps.result());
      if (match.isEmpty()) {
        match = bestMatchByAlternativeTitles(videoInformation, candidates, steps);
      }

      if (match.isEmpty()) {
        return new NotFound();
      }

      return new Found(match.get());

    } catch (IOException ex) {
      log.error("Failure requesting search results:", ex);
      return new TemporarilyUnavailable(ex);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      log.error("Search interrupted:", ex);
      return new TemporarilyUnavailable(ex);
    }
  }

  private static <R> Optional<RemoteSearchResult> bestMatchByAlternativeTitles(
      VideoFileParserResult videoInformation,
      List<Candidate<R>> candidates,
      TextSearchSteps<R> steps)
      throws IOException, InterruptedException {
    var sameYearCandidates =
        candidates.stream()
            .filter(candidate -> candidate.scoring().isFromYear(videoInformation.year()))
            .toList();

    var titleKey = alternativeTitleKey(videoInformation.title());
    var matches = new HashMap<String, RemoteSearchResult>();
    for (var candidate : sameYearCandidates) {
      var titles = steps.alternativeTitles().lookup(candidate.result());
      if (!titleKey.isEmpty()
          && titles.stream()
              .map(TmdbSearchDelegate::alternativeTitleKey)
              .anyMatch(titleKey::equals)) {
        var result = steps.result().apply(candidate.result());
        matches.putIfAbsent(result.externalId(), result);
      }
    }

    return matches.size() == 1 ? matches.values().stream().findFirst() : Optional.empty();
  }

  private static String alternativeTitleKey(String title) {
    return Normalizer.normalize(StringUtils.defaultString(title), Normalizer.Form.NFD)
        .toLowerCase(Locale.ROOT)
        .replaceAll("[^\\p{L}\\p{N}]", "");
  }

  private static <R> Optional<R> bestMatch(
      VideoFileParserResult videoInformation, List<Candidate<R>> candidates) {
    var bestIndex =
        TmdbSearchResultScorer.selectBestMatch(
            videoInformation.title(),
            videoInformation.year(),
            candidates.stream().map(Candidate::scoring).toList());
    if (bestIndex.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(candidates.get(bestIndex.getAsInt()).result());
  }

  private MetadataSearchOutcome searchByExternalId(
      VideoFileParserResult videoInformation,
      Function<TmdbFindResults, Optional<RemoteSearchResult>> findResultExtractor,
      DirectLookup directLookup) {
    if (StringUtils.isBlank(videoInformation.externalId())
        || videoInformation.externalSource() == null) {
      return new NotFound();
    }

    if (videoInformation.externalSource() == ExternalSourceType.TMDB) {
      return searchByDirectTmdbId(videoInformation, directLookup);
    }

    var tmdbSource =
        TheMovieDatabaseHttpService.EXTERNAL_SOURCES.get(videoInformation.externalSource());
    if (tmdbSource == null) {
      return new NotFound();
    }

    try {
      var findResults =
          theMovieDatabaseHttpService.findByExternalId(videoInformation.externalId(), tmdbSource);

      return findResultExtractor
          .apply(findResults)
          .<MetadataSearchOutcome>map(Found::new)
          .orElseGet(NotFound::new);
    } catch (IOException ex) {
      log.warn(
          "TMDB /find failed for external ID '{}', falling back to text search",
          videoInformation.externalId(),
          ex);
      return new TemporarilyUnavailable(ex);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      log.error("TMDB /find interrupted for external ID '{}'", videoInformation.externalId(), ex);
      return new TemporarilyUnavailable(ex);
    }
  }

  private MetadataSearchOutcome searchByDirectTmdbId(
      VideoFileParserResult videoInformation, DirectLookup directLookup) {
    try {
      return new Found(directLookup.lookup(videoInformation.externalId()));
    } catch (TmdbApiException ex) {
      if (ex.getStatusCode() == 404) {
        return new NotFound();
      }

      log.warn(
          "TMDB direct lookup failed for ID '{}', falling back to text search",
          videoInformation.externalId(),
          ex);
      return new TemporarilyUnavailable(ex);
    } catch (IOException ex) {
      log.warn(
          "TMDB direct lookup failed for ID '{}', falling back to text search",
          videoInformation.externalId(),
          ex);
      return new TemporarilyUnavailable(ex);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      log.error("TMDB direct lookup interrupted for ID '{}'", videoInformation.externalId(), ex);
      return new TemporarilyUnavailable(ex);
    }
  }
}
