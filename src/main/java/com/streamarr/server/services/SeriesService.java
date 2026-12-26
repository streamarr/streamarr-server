package com.streamarr.server.services;

import static com.streamarr.server.domain.media.ContentRating.certificationsOf;

import com.streamarr.server.domain.media.ArtworkSources;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeListing;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.metadata.Company;
import com.streamarr.server.domain.metadata.Genre;
import com.streamarr.server.domain.metadata.Person;
import com.streamarr.server.domain.visibility.VisibleItems;
import com.streamarr.server.repositories.CompanyRepository;
import com.streamarr.server.repositories.GenreRepository;
import com.streamarr.server.repositories.PersonRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.artwork.ArtworkRun;
import com.streamarr.server.services.artwork.ImageService;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.metadata.MetadataResult;
import com.streamarr.server.services.pagination.LibraryItemPager;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import com.streamarr.server.services.parsers.show.EpisodePathMetadataParser;
import com.streamarr.server.services.parsers.show.EpisodePathResult;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Builder
@RequiredArgsConstructor
public class SeriesService {

  private final SeriesRepository seriesRepository;
  private final CreditService creditService;
  private final LibrarySeriesList librarySeriesList;
  private final ArtworkRequestService artworkRequestService;
  private final ImageService imageService;
  private final SeasonRepository seasonRepository;
  private final EpisodeRepository episodeRepository;
  private final MediaFileRepository mediaFileRepository;
  private final PersonRepository personRepository;
  private final GenreRepository genreRepository;
  private final CompanyRepository companyRepository;
  private final EpisodePathMetadataParser episodeParser;
  private final ApplicationEventPublisher events;
  private final AddedTimes addedTimes;
  private final TitleVisibilityService titleVisibility;

  @Transactional
  public Series saveSeriesWithMediaFile(Series series, MediaFile mediaFile) {
    var savedSeries = seriesRepository.saveAndFlush(series);

    savedSeries.addFile(mediaFile);

    return seriesRepository.save(savedSeries);
  }

  @Transactional(readOnly = true)
  public Optional<Series> findInLibraryByTmdbId(UUID libraryId, String tmdbId) {
    return seriesRepository.findInLibraryByTmdbId(libraryId, tmdbId);
  }

  @Transactional
  public Series saveSeries(Series series) {
    return seriesRepository.saveAndFlush(series);
  }

  @Transactional
  public Series createSeriesWithAssociations(
      MetadataResult<Series> metadataResult, ArtworkRun artworkRun) {
    var series = metadataResult.entity();
    creditService
        .getOrCreateCredits(
            MediaTitleCreditsRequest.fromMetadataResult(
                metadataResult, ImageRefreshMode.PRESERVE, artworkRun))
        .copyTo(series);

    var savedSeries = seriesRepository.saveAndFlush(series);

    artworkRequestService.requestPrimaryArtwork(
        artworkRun,
        ArtworkSources.builder()
            .targetId(savedSeries.getId())
            .targetType(ImageEntityType.SERIES)
            .sources(metadataResult.imageSources())
            .build());

    events.publishEvent(LibraryItemAddedEvent.of(savedSeries, MediaType.SERIES));
    return savedSeries;
  }

  @Transactional
  public Season createSeasonWithEpisodes(SeasonWithEpisodesRequest request) {
    var series = request.series();
    var details = request.details();
    var library = request.library();
    var season =
        seasonRepository.saveAndFlush(
            Season.builder()
                .title(details.name())
                .seasonNumber(details.seasonNumber())
                .overview(details.overview())
                .airDate(details.airDate())
                .series(series)
                .library(library)
                .build());

    artworkRequestService.requestPrimaryArtwork(
        request.artworkRun(),
        ArtworkSources.builder()
            .targetId(season.getId())
            .targetType(ImageEntityType.SEASON)
            .sources(details.imageSources())
            .build());

    var episodes =
        details.episodes().stream()
            .map(ep ->
                Episode.builder()
                    .title(ep.name())
                    .episodeNumber(ep.episodeNumber())
                    .listing(EpisodeListing.LISTED)
                    .overview(ep.overview())
                    .airDate(ep.airDate())
                    .runtime(ep.runtime())
                    .season(season)
                    .library(library)
                    .build())
            .toList();

    var savedEpisodes = episodeRepository.saveAllAndFlush(episodes);
    requestEpisodeArtwork(savedEpisodes, request);

    events.publishEvent(LibraryItemUpdatedEvent.forEveryProfile(series, MediaType.SERIES));
    return season;
  }

  @Transactional
  public Series refreshSeriesMetadata(
      Series item, MetadataResult<Series> metadataResult, ArtworkRun artworkRun) {
    var existing = seriesRepository.findForUpdateById(item.getId()).orElseThrow();
    var previousTitle = existing.getTitleSort();
    var formerCertifications = certificationsOf(existing.getContentRating());
    var fresh = metadataResult.entity();

    existing.setTitle(fresh.getTitle());
    existing.setOriginalTitle(fresh.getOriginalTitle());
    existing.setTitleSort(fresh.getTitleSort());
    existing.setTagline(fresh.getTagline());
    existing.setSummary(fresh.getSummary());
    existing.setRuntime(fresh.getRuntime());
    existing.setContentRating(fresh.getContentRating());
    existing.setFirstAirDate(fresh.getFirstAirDate());
    creditService
        .getOrCreateCredits(
            MediaTitleCreditsRequest.fromMetadataResult(
                metadataResult, artworkRun.imageRefreshMode(), artworkRun))
        .refresh(existing);

    var saved = seriesRepository.saveAndFlush(existing);
    var isReRated = !formerCertifications.equals(certificationsOf(saved.getContentRating()));
    var changesList = isReRated || AddedTimes.changesOrder(previousTitle, saved);
    if (changesList && saved.getAddedAt() != null) {
      events.publishEvent(
          new RecentlyAddedMediaChangedEvent(
              saved.getLibrary().getId(), saved.getId(), formerCertifications));
    }

    artworkRequestService.requestPrimaryArtwork(
        artworkRun,
        ArtworkSources.builder()
            .targetId(saved.getId())
            .targetType(ImageEntityType.SERIES)
            .sources(metadataResult.imageSources())
            .build());
    events.publishEvent(
        LibraryItemUpdatedEvent.forEveryProfile(saved, MediaType.SERIES, formerCertifications));
    return saved;
  }

  @Transactional
  public Season refreshSeasonWithEpisodes(SeasonWithEpisodesRequest request) {
    var series = seriesRepository.findForUpdateById(request.series().getId()).orElseThrow();
    var details = request.details();
    var library = request.library();
    var season =
        seasonRepository
            .findBySeriesIdAndSeasonNumber(series.getId(), details.seasonNumber())
            .orElseGet(() -> Season.builder().series(series).library(library).build());

    season.setTitle(details.name());
    season.setSeasonNumber(details.seasonNumber());
    season.setOverview(details.overview());
    season.setAirDate(details.airDate());

    var savedSeason = seasonRepository.saveAndFlush(season);
    episodeRepository.lockSeasonForRefresh(savedSeason.getId());
    artworkRequestService.requestPrimaryArtwork(
        request.artworkRun(),
        ArtworkSources.builder()
            .targetId(savedSeason.getId())
            .targetType(ImageEntityType.SEASON)
            .sources(details.imageSources())
            .build());

    if (details.episodes().isEmpty()) {
      markLegacyPlaceholdersUnlisted(savedSeason.getId());
    } else {
      refreshEpisodes(savedSeason, request);
    }

    events.publishEvent(LibraryItemUpdatedEvent.forEveryProfile(series, MediaType.SERIES));
    return savedSeason;
  }

  private void refreshEpisodes(Season savedSeason, SeasonWithEpisodesRequest request) {
    var details = request.details();
    var library = request.library();
    var stored = episodeRepository.findBySeasonIdOrderByEpisodeNumber(savedSeason.getId());
    var remaining =
        stored.stream().collect(Collectors.toMap(Episode::getEpisodeNumber, episode -> episode));
    var episodes =
        details.episodes().stream()
            .map(epDetails -> {
              var episode =
                  Optional.ofNullable(remaining.remove(epDetails.episodeNumber()))
                      .orElseGet(
                          () -> Episode.builder().season(savedSeason).library(library).build());
              episode.setListing(EpisodeListing.LISTED);
              episode.setTitle(epDetails.name());
              episode.setEpisodeNumber(epDetails.episodeNumber());
              episode.setOverview(epDetails.overview());
              episode.setAirDate(epDetails.airDate());
              episode.setRuntime(epDetails.runtime());
              return episode;
            })
            .toList();

    remaining
        .values()
        .forEach(episode -> {
          episode.setListing(EpisodeListing.NOT_LISTED);
          episode.setTitle("Episode " + episode.getEpisodeNumber());
          episode.setOverview(null);
          episode.setAirDate(null);
          episode.setRuntime(null);
        });
    var savedEpisodes = episodeRepository.saveAllAndFlush(episodes);
    updateEpisodeFiles(stored);
    requestEpisodeArtwork(savedEpisodes, request);
  }

  @Transactional
  public void repairLegacyPlaceholders(Series series, int seasonNumber) {
    var season = seasonRepository.findBySeriesIdAndSeasonNumber(series.getId(), seasonNumber);
    if (season.isEmpty()) {
      return;
    }

    // An arrival also locks the series first, so neither writes over the other's episode row.
    seriesRepository.findForUpdateById(series.getId()).orElseThrow();
    var seasonId = season.get().getId();
    episodeRepository.lockSeasonForRefresh(seasonId);
    if (markLegacyPlaceholdersUnlisted(seasonId)) {
      events.publishEvent(LibraryItemUpdatedEvent.forEveryProfile(series, MediaType.SERIES));
    }
  }

  private boolean markLegacyPlaceholdersUnlisted(UUID seasonId) {
    var placeholders =
        episodeRepository.findBySeasonIdOrderByEpisodeNumber(seasonId).stream()
            .filter(Episode::isLegacyPlaceholder)
            .toList();
    if (placeholders.isEmpty()) {
      return false;
    }

    placeholders.forEach(episode -> episode.setListing(EpisodeListing.NOT_LISTED));
    episodeRepository.flush();
    updateEpisodeFiles(placeholders);
    return true;
  }

  private void updateEpisodeFiles(List<Episode> stored) {
    var episodes = stored.stream().collect(Collectors.toMap(Episode::getId, episode -> episode));
    var files = mediaFileRepository.findByMediaIdIn(episodes.keySet());
    for (var file : files) {
      var episode = episodes.get(file.getMediaId());
      var title =
          episode.getListing() == EpisodeListing.NOT_LISTED ? filenameTitle(file, episode) : null;
      episode.attachFile(file, title);
    }
  }

  // Discovery adds the season only for a file in a season folder, so try the filename alone first.
  private String filenameTitle(MediaFile file, Episode episode) {
    var filename = FilepathCodec.filenameOf(file.getFilepathUri());
    return episodeParser
        .parse("/" + filename)
        .or(() -> episodeParser.parseInSeason(filename, episode.getSeason().getSeasonNumber()))
        .map(EpisodePathResult::getEpisodeTitle)
        .orElse(null);
  }

  private void requestEpisodeArtwork(
      List<? extends Episode> episodes, SeasonWithEpisodesRequest request) {
    for (var episode : episodes) {
      request.details().episodes().stream()
          .filter(details -> details.episodeNumber() == episode.getEpisodeNumber())
          .findFirst()
          .ifPresent(details ->
              artworkRequestService.requestPrimaryArtwork(
                  request.artworkRun(),
                  ArtworkSources.builder()
                      .targetId(episode.getId())
                      .targetType(ImageEntityType.EPISODE)
                      .sources(details.imageSources())
                      .build()));
    }
  }

  @Transactional
  public Series addMediaFile(UUID seriesId, MediaFile mediaFile) {
    var series = seriesRepository.findById(seriesId).orElseThrow();
    series.addFile(mediaFile);

    return seriesRepository.saveAndFlush(series);
  }

  @Transactional
  public void deleteByLibraryId(UUID libraryId) {
    deleteSeries(seriesRepository.findByLibrary_Id(libraryId));
  }

  @Transactional
  public void deleteSeriesById(UUID seriesId) {
    seriesRepository
        .findForUpdateById(seriesId)
        .ifPresent(series -> {
          var seasons = seasonRepository.findBySeriesIdOrderBySeasonNumber(seriesId);
          var episodes =
              seasons.stream()
                  .flatMap(season ->
                      episodeRepository.findBySeasonIdOrderByEpisodeNumber(season.getId()).stream())
                  .toList();
          episodes.forEach(addedTimes::saveDeletedItem);
          episodeRepository.deleteAll(episodes);
          seasonRepository.deleteAll(seasons);
          deleteSeries(List.of(series));
          events.publishEvent(
              LibraryItemRemovedEvent.of(
                  series, MediaType.SERIES, certificationsOf(series.getContentRating())));
        });
  }

  private void deleteSeries(List<Series> seriesList) {
    if (seriesList.isEmpty()) {
      return;
    }

    imageService.prepareSeriesDeletion(seriesList.stream().map(Series::getId).toList());
    seriesRepository.deleteAll(seriesList);
  }

  /** Empty for an id without a series, and for a series hidden from the selected Profile. */
  @Transactional(readOnly = true)
  public Optional<Series> findById(AuthenticatedIdentity identity, UUID id) {
    if (!titleVisibility.mayLookUp(identity, id)) {
      return Optional.empty();
    }

    return seriesRepository.findById(id);
  }

  /** Returns the series with the given ids; an id without a series is left out. */
  @Transactional(readOnly = true)
  public List<Series> findSeriesByIds(Collection<UUID> seriesIds) {
    return seriesRepository.findAllById(seriesIds);
  }

  /** Returns the episodes with the given ids; an id without an episode is left out. */
  @Transactional(readOnly = true)
  public List<Episode> findEpisodesByIds(Collection<UUID> episodeIds) {
    return episodeRepository.findAllById(episodeIds);
  }

  /** Returns the seasons that hold the given episodes, each season once. */
  @Transactional(readOnly = true)
  public List<Season> findSeasonsByEpisodeIds(Collection<UUID> episodeIds) {
    return seasonRepository.findAllById(findSeasonIdsByEpisodeIds(episodeIds));
  }

  /** Returns the series that hold the given episodes, each series once. */
  @Transactional(readOnly = true)
  public List<Series> findSeriesByEpisodeIds(Collection<UUID> episodeIds) {
    var seriesIds =
        seasonRepository.findAllById(findSeasonIdsByEpisodeIds(episodeIds)).stream()
            .map(season -> season.getSeries().getId())
            .collect(Collectors.toSet());
    return seriesRepository.findAllById(seriesIds);
  }

  private Set<UUID> findSeasonIdsByEpisodeIds(Collection<UUID> episodeIds) {
    return episodeRepository.findAllById(episodeIds).stream()
        .map(episode -> episode.getSeason().getId())
        .collect(Collectors.toSet());
  }

  /** Returns the given series ids whose series has no provider id. */
  @Transactional(readOnly = true)
  public Set<UUID> findUnmatchedSeriesIds(Collection<UUID> seriesIds) {
    return seriesRepository.findUnmatchedSeriesIds(seriesIds);
  }

  @Transactional(readOnly = true)
  public List<MediaFile> findMediaFiles(UUID entityId) {
    return mediaFileRepository.findByMediaId(entityId);
  }

  @Transactional(readOnly = true)
  public List<Season> findSeasons(UUID seriesId) {
    return seasonRepository.findBySeriesIdOrderBySeasonNumber(seriesId);
  }

  @Transactional(readOnly = true)
  public List<Season> findSeasonsWithFiles(UUID seriesId) {
    return seasonRepository.findDistinctBySeriesIdAndEpisodesFilesIsNotEmptyOrderBySeasonNumber(
        seriesId);
  }

  /** Empty for an id without a season, and for a season hidden from the selected Profile. */
  @Transactional(readOnly = true)
  public Optional<Season> findSeasonById(AuthenticatedIdentity identity, UUID seasonId) {
    if (!titleVisibility.mayLookUp(identity, seasonId)) {
      return Optional.empty();
    }

    return seasonRepository.findById(seasonId);
  }

  /** Returns the seasons with the given ids; an id without a season is left out. */
  @Transactional(readOnly = true)
  public List<Season> findSeasonsByIds(Collection<UUID> seasonIds) {
    return seasonRepository.findAllById(seasonIds);
  }

  /** Empty for an id without an episode, and for an episode hidden from the selected Profile. */
  @Transactional(readOnly = true)
  public Optional<Episode> findEpisodeById(AuthenticatedIdentity identity, UUID episodeId) {
    if (!titleVisibility.mayLookUp(identity, episodeId)) {
      return Optional.empty();
    }

    return episodeRepository.findById(episodeId);
  }

  @Transactional(readOnly = true)
  public List<Episode> findEpisodes(UUID seasonId) {
    return episodeRepository.findBySeasonIdAndFilesIsNotEmptyOrderByEpisodeNumber(seasonId);
  }

  @Transactional(readOnly = true)
  public List<Company> findStudios(UUID seriesId) {
    return companyRepository.findBySeriesId(seriesId);
  }

  @Transactional(readOnly = true)
  public List<Person> findCast(UUID seriesId) {
    return personRepository.findCastBySeriesId(seriesId);
  }

  @Transactional(readOnly = true)
  public List<Person> findDirectors(UUID seriesId) {
    return personRepository.findDirectorsBySeriesId(seriesId);
  }

  @Transactional(readOnly = true)
  public List<Genre> findGenres(UUID seriesId) {
    return genreRepository.findBySeriesId(seriesId);
  }

  /** A page of a Library's series, in the filter's sort order. */
  public ListPage<Series> getSeriesWithFilter(VisibleItems items, PageRequest request) {
    return LibraryItemPager.page(librarySeriesList, items, request);
  }
}
