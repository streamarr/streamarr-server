package com.streamarr.server.services.metadata.movie;

import com.streamarr.server.domain.ExternalAgentStrategy;
import com.streamarr.server.domain.ExternalIdentifier;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.services.metadata.MetadataFetchOutcome;
import com.streamarr.server.services.metadata.MetadataProvider;
import com.streamarr.server.services.metadata.MetadataResult;
import com.streamarr.server.services.metadata.MetadataSearchOutcome;
import com.streamarr.server.services.metadata.RemoteSearchResult;
import com.streamarr.server.services.metadata.TheMovieDatabaseHttpService;
import com.streamarr.server.services.metadata.TmdbMetadataMapper;
import com.streamarr.server.services.metadata.TmdbSearchDelegate;
import com.streamarr.server.services.metadata.TmdbSearchDelegate.TextSearchSteps;
import com.streamarr.server.services.metadata.TmdbSearchResultScorer;
import com.streamarr.server.services.metadata.tmdb.TmdbCredits;
import com.streamarr.server.services.metadata.tmdb.TmdbFindResults;
import com.streamarr.server.services.metadata.tmdb.TmdbMovie;
import com.streamarr.server.services.metadata.tmdb.TmdbSearchResult;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import com.streamarr.server.utils.TitleSortUtil;
import java.io.IOException;
import java.time.LocalDate;
import java.util.Collections;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class TMDBMovieProvider implements MetadataProvider<Movie> {

  private final TheMovieDatabaseHttpService theMovieDatabaseHttpService;
  private final TmdbSearchDelegate searchDelegate;

  @Getter private final ExternalAgentStrategy agentStrategy = ExternalAgentStrategy.TMDB;

  public MetadataSearchOutcome search(VideoFileParserResult videoInformation) {
    return searchDelegate.search(
        videoInformation,
        this::extractFindResult,
        this::lookupAndCacheByDirectTmdbId,
        this::searchByText);
  }

  private Optional<RemoteSearchResult> extractFindResult(TmdbFindResults findResults) {
    var movieResults = findResults.getMovieResults();
    if (movieResults == null || movieResults.isEmpty()) {
      return Optional.empty();
    }
    var tmdbResult = movieResults.getFirst();
    return Optional.of(
        RemoteSearchResult.builder()
            .externalSourceType(ExternalSourceType.TMDB)
            .externalId(String.valueOf(tmdbResult.getId()))
            .title(tmdbResult.getTitle())
            .build());
  }

  private RemoteSearchResult lookupAndCacheByDirectTmdbId(String externalId)
      throws IOException, InterruptedException {
    var tmdbMovie = theMovieDatabaseHttpService.getMovieMetadata(externalId);
    return RemoteSearchResult.builder()
        .externalSourceType(ExternalSourceType.TMDB)
        .externalId(String.valueOf(tmdbMovie.getId()))
        .title(tmdbMovie.getTitle())
        .build();
  }

  private MetadataSearchOutcome searchByText(VideoFileParserResult videoInformation) {
    return searchDelegate.searchByText(
        videoInformation,
        TextSearchSteps.<TmdbSearchResult>builder()
            .search(info -> theMovieDatabaseHttpService.searchForMovie(info).getResults())
            .candidate(r ->
                new TmdbSearchResultScorer.CandidateResult(
                    r.getTitle(), r.getOriginalTitle(), r.getReleaseDate()))
            .alternativeTitles(r ->
                TmdbMetadataMapper.mapAlternativeTitles(
                    theMovieDatabaseHttpService
                        .getMovieAlternativeTitles(String.valueOf(r.getId()))
                        .getTitles()))
            .result(r ->
                RemoteSearchResult.builder()
                    .externalSourceType(ExternalSourceType.TMDB)
                    .externalId(String.valueOf(r.getId()))
                    .title(r.getTitle())
                    .build())
            .build());
  }

  public MetadataFetchOutcome<MetadataResult<Movie>> getMetadata(
      RemoteSearchResult remoteSearchResult, Library library) {
    try {
      var tmdbMovie = theMovieDatabaseHttpService.getMovieMetadata(remoteSearchResult.externalId());

      var credits = Optional.ofNullable(tmdbMovie.getCredits());
      var castList = credits.map(TmdbCredits::getCast).orElse(Collections.emptyList());
      var crewList = credits.map(TmdbCredits::getCrew).orElse(Collections.emptyList());
      var releaseDateResults = Optional.ofNullable(tmdbMovie.getReleaseDates());
      var productionCompanies =
          Optional.ofNullable(tmdbMovie.getProductionCompanies()).orElse(Collections.emptyList());
      var tmdbGenres = Optional.ofNullable(tmdbMovie.getGenres()).orElse(Collections.emptyList());

      var movieRating =
          releaseDateResults.map(r -> r.getResults()).orElse(Collections.emptyList()).stream()
              .filter(info -> "US".equals(info.getIso31661()))
              .flatMap(info -> info.getReleaseDates().stream())
              .filter(release -> StringUtils.isNotBlank(release.getCertification()))
              .findFirst();

      var movieBuilder =
          Movie.builder()
              .library(library)
              .title(tmdbMovie.getTitle())
              .externalIds(mapExternalIds(tmdbMovie))
              .tagline(tmdbMovie.getTagline())
              .summary(tmdbMovie.getOverview())
              .runtime(tmdbMovie.getRuntime())
              .originalTitle(tmdbMovie.getOriginalTitle())
              .titleSort(TitleSortUtil.computeTitleSort(tmdbMovie.getTitle()))
              .studios(TmdbMetadataMapper.mapCompanies(productionCompanies))
              .cast(TmdbMetadataMapper.mapCast(castList))
              .directors(TmdbMetadataMapper.mapDirectors(crewList))
              .genres(TmdbMetadataMapper.mapGenres(tmdbGenres));

      if (StringUtils.isNotBlank(tmdbMovie.getReleaseDate())) {
        movieBuilder.releaseDate(LocalDate.parse(tmdbMovie.getReleaseDate()));
      }

      movieRating.ifPresent(movieRelease ->
          movieBuilder.contentRating(
              new ContentRating("MPAA", movieRelease.getCertification(), "US")));

      var imageSources =
          TmdbMetadataMapper.buildPosterAndBackdropSources(
              tmdbMovie.getPosterPath(), tmdbMovie.getBackdropPath());
      var personImageSources = TmdbMetadataMapper.buildPersonImageSources(castList, crewList);
      var companyImageSources = TmdbMetadataMapper.buildCompanyImageSources(productionCompanies);

      return new MetadataFetchOutcome.Found<>(
          new MetadataResult<>(
              movieBuilder.build(), imageSources, personImageSources, companyImageSources));

    } catch (IOException ex) {
      log.error(
          "Failure enriching movie metadata using TMDB id '{}'",
          remoteSearchResult.externalId(),
          ex);
      return TmdbMetadataMapper.fetchFailure(ex);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      log.error(
          "Metadata enrichment interrupted for TMDB id '{}'", remoteSearchResult.externalId(), ex);
      return new MetadataFetchOutcome.Failed<>(ex);
    }
  }

  private Set<ExternalIdentifier> mapExternalIds(TmdbMovie tmdbMovie) {

    var externalIdSet = new HashSet<ExternalIdentifier>();

    externalIdSet.add(
        ExternalIdentifier.builder()
            .externalSourceType(ExternalSourceType.TMDB)
            .externalId(String.valueOf(tmdbMovie.getId()))
            .build());

    if (StringUtils.isNotBlank(tmdbMovie.getImdbId())) {
      externalIdSet.add(
          ExternalIdentifier.builder()
              .externalSourceType(ExternalSourceType.IMDB)
              .externalId(tmdbMovie.getImdbId())
              .build());
    }

    return externalIdSet;
  }
}
