package com.streamarr.server.services.library;

import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.EpisodeListing;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.ItemOutcome;
import com.streamarr.server.domain.media.MatchingFailure;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.services.SeasonWithEpisodesRequest;
import com.streamarr.server.services.SeriesService;
import com.streamarr.server.services.events.library.CollectablesChangedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.metadata.MetadataFetchOutcome;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.Found;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.NotFound;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.TemporarilyUnavailable;
import com.streamarr.server.services.metadata.RemoteSearchResult;
import com.streamarr.server.services.metadata.series.SeasonDetails;
import com.streamarr.server.services.metadata.series.SeriesMetadataProviderResolver;
import com.streamarr.server.services.parsers.show.EpisodePathMetadataParser;
import com.streamarr.server.services.parsers.show.EpisodePathResult;
import com.streamarr.server.services.parsers.show.SeasonPathMetadataParser;
import com.streamarr.server.services.parsers.show.SeriesFolderNameParser;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class SeriesFileProcessor {

  private final EpisodePathMetadataParser episodePathMetadataParser;
  private final SeasonPathMetadataParser seasonPathMetadataParser;
  private final SeriesFolderNameParser seriesFolderNameParser;
  private final SeriesMetadataProviderResolver seriesMetadataProviderResolver;
  private final DateBasedEpisodeResolver dateBasedEpisodeResolver;
  private final SeriesService seriesService;
  private final MediaFileRepository mediaFileRepository;
  private final SeasonRepository seasonRepository;
  private final EpisodeRepository episodeRepository;
  private final ApplicationEventPublisher events;

  public SeriesFileProcessor(
      EpisodePathMetadataParser episodePathMetadataParser,
      SeasonPathMetadataParser seasonPathMetadataParser,
      SeriesFolderNameParser seriesFolderNameParser,
      SeriesMetadataProviderResolver seriesMetadataProviderResolver,
      DateBasedEpisodeResolver dateBasedEpisodeResolver,
      SeriesService seriesService,
      MediaFileRepository mediaFileRepository,
      SeasonRepository seasonRepository,
      EpisodeRepository episodeRepository,
      ApplicationEventPublisher events) {
    this.episodePathMetadataParser = episodePathMetadataParser;
    this.seasonPathMetadataParser = seasonPathMetadataParser;
    this.seriesFolderNameParser = seriesFolderNameParser;
    this.seriesMetadataProviderResolver = seriesMetadataProviderResolver;
    this.dateBasedEpisodeResolver = dateBasedEpisodeResolver;
    this.seriesService = seriesService;
    this.mediaFileRepository = mediaFileRepository;
    this.seasonRepository = seasonRepository;
    this.episodeRepository = episodeRepository;
    this.events = events;
  }

  // Only old placeholders need a provider check. A real episode can also be named "Episode N".
  SeasonListings legacyListings(Library library) {
    var seasons = new HashMap<UUID, Season>();
    for (var episode :
        episodeRepository
            .findByLibrary_IdAndListingAndAirDateIsNullAndOverviewIsNullAndRuntimeIsNull(
                library.getId(), EpisodeListing.UNCHECKED)) {
      if (episode.isLegacyPlaceholder()) {
        seasons.put(episode.getId(), episode.getSeason());
      }
    }

    return new SeasonListings(seasons);
  }

  MatchingOutcome checkLegacySeason(FileDiscovery discovery, Season season) {
    var series = season.getSeries();
    var tmdb =
        series.getExternalIds().stream()
            .filter(id -> id.getExternalSourceType() == ExternalSourceType.TMDB)
            .findFirst();
    if (tmdb.isEmpty()) {
      return new MatchingOutcome.SkippedAsMatched();
    }

    return checkStoredSeason(
        discovery,
        new RequestedSeason(series, tmdb.get().getExternalId(), season.getSeasonNumber()),
        season);
  }

  private MatchingOutcome checkStoredSeason(
      FileDiscovery discovery, RequestedSeason requested, Season season) {
    try {
      var lookup = loadSeason(discovery, requested, Optional.of(season), null);
      if (!lookup.loaded()) {
        return new MatchingOutcome.SkippedAsMatched();
      }

      return new MatchingOutcome.CheckedSeason(
          lookup.outcome() instanceof MetadataFetchOutcome.Failed<?> failed
              ? failed.toItemOutcome()
              : new ItemOutcome.Succeeded());
    } catch (RuntimeException failure) {
      log.warn("Could not check legacy episode listings for season {}", season.getId(), failure);
      return new MatchingOutcome.CheckedSeason(
          ItemOutcome.Failed.of(ItemFailureReason.TEMPORARY, failure));
    }
  }

  public MatchingOutcome process(FileDiscovery discovery, MediaFile mediaFile) {
    var folders = discovery.foldersOf(mediaFile);
    if (discovery.hasSupplementalFolder(folders)) {
      return markMatchingFailed(
          mediaFile, MatchingFailure.of(MediaFileStatus.METADATA_PARSING_FAILED));
    }

    var nearest = nearestSeasonFolder(folders);
    var filename = FilepathCodec.filenameOf(mediaFile.getFilepathUri());
    var parseResult = parseEpisode(filename, nearest);

    if (parseResult.isEmpty()) {
      var outcome =
          markMatchingFailed(
              mediaFile, MatchingFailure.of(MediaFileStatus.METADATA_PARSING_FAILED));
      log.error(
          "Failed to parse episode info from MediaFile id: {} at path: '{}'",
          mediaFile.getId(),
          mediaFile.getFilepathUri());
      return outcome;
    }

    var parsed = parseResult.get();
    var isDateOnly = isDateOnlyEpisode(parsed);

    if (parsed.getEpisodeNumber().isEmpty() && !isDateOnly) {
      var outcome =
          markMatchingFailed(
              mediaFile, MatchingFailure.of(MediaFileStatus.METADATA_PARSING_FAILED));
      log.error(
          "Failed to parse episode info from MediaFile id: {} at path: '{}'",
          mediaFile.getId(),
          mediaFile.getFilepathUri());
      return outcome;
    }

    // A file like 24/24.S01E01.mkv confirms that the first folder names the series.
    var fileSeries = seriesOf(parsed);
    var season =
        nearest.filter(folder ->
            folder.index() > 0
                || !namesSameSeries(seriesFolderNameParser.parse(folders.getFirst()), fileSeries));
    var series =
        season.filter(folder -> folder.index() == 0).isPresent()
            ? seriesAtLibraryRoot(discovery, fileSeries)
            : resolveSeriesInfo(
                new EpisodeLocation(folders, season, mediaFile.getFilepathUri()),
                fileSeries,
                discovery.seriesFolders());

    if (series.isEmpty() || StringUtils.isBlank(series.get().title())) {
      var outcome =
          markMatchingFailed(
              mediaFile, MatchingFailure.of(MediaFileStatus.METADATA_PARSING_FAILED));
      log.error(
          "Could not determine series name from MediaFile id: {} at path: '{}'",
          mediaFile.getId(),
          mediaFile.getFilepathUri());
      return outcome;
    }

    var parserResult = series.get();
    var searchOutcome = seriesMetadataProviderResolver.search(discovery.library(), parserResult);

    return switch (searchOutcome) {
      case NotFound _ -> {
        var outcome =
            markMatchingFailed(mediaFile, MatchingFailure.of(MediaFileStatus.METADATA_NOT_FOUND));
        log.error(
            "Failed to find TMDB match for series '{}' from MediaFile id: {} at path: '{}'",
            parserResult.title(),
            mediaFile.getId(),
            mediaFile.getFilepathUri());
        yield outcome;
      }
      case TemporarilyUnavailable unavailable -> {
        var outcome =
            markMatchingFailed(
                mediaFile,
                new MatchingFailure(MediaFileStatus.METADATA_UNAVAILABLE, unavailable.reason()));
        log.error(
            "Metadata provider unavailable for series '{}' from MediaFile id: {} at path: '{}'",
            parserResult.title(),
            mediaFile.getId(),
            mediaFile.getFilepathUri(),
            unavailable.cause());
        yield outcome;
      }
      case Found(var searchResult) -> {
        if (isDateOnly) {
          yield processDateOnlyEpisode(discovery, mediaFile, searchResult, parsed);
        }

        var episodeNumber = parsed.getEpisodeNumber().getAsInt();
        var seasonNumber =
            season.map(SeasonFolder::number).orElseGet(() -> parsed.getSeasonNumber().orElse(1));

        log.info(
            "Parsed series file: series='{}', season={}, episode={} for MediaFile id: {}",
            parserResult.title(),
            seasonNumber,
            episodeNumber,
            mediaFile.getId());

        yield markIfNotMatched(
            mediaFile,
            enrichSeriesMetadata(
                discovery,
                mediaFile,
                searchResult,
                seasonNumber,
                new EpisodeToMatch(episodeNumber, parsed.getEpisodeTitle(), null)));
      }
    };
  }

  private MatchingOutcome processDateOnlyEpisode(
      FileDiscovery discovery,
      MediaFile mediaFile,
      RemoteSearchResult searchResult,
      EpisodePathResult parseResult) {
    var dateResolution =
        dateBasedEpisodeResolver.resolve(
            discovery.library(), searchResult.externalId(), parseResult.getDate());

    if (!(dateResolution instanceof MetadataFetchOutcome.Found(var resolution))) {
      log.error(
          "Failed to resolve date {} to episode for series TMDB id '{}', MediaFile id: {}",
          parseResult.getDate(),
          searchResult.externalId(),
          mediaFile.getId());
      return markMatchingFailed(mediaFile, matchingFailureOf(mediaFile, dateResolution));
    }

    log.info(
        "Resolved date {} to season={}, episode={} for series TMDB id '{}', MediaFile id: {}",
        parseResult.getDate(),
        resolution.seasonNumber(),
        resolution.episodeNumber(),
        searchResult.externalId(),
        mediaFile.getId());

    return markIfNotMatched(
        mediaFile,
        enrichSeriesMetadata(
            discovery,
            mediaFile,
            searchResult,
            resolution.seasonNumber(),
            new EpisodeToMatch(
                resolution.episodeNumber(), parseResult.getEpisodeTitle(), resolution.details())));
  }

  private record SeasonFolder(int number, int index) {}

  private Optional<SeasonFolder> nearestSeasonFolder(List<String> folders) {
    for (var i = folders.size() - 1; i >= 0; i--) {
      var season = seasonFolder(folders.get(i));
      if (season.isPresent()) {
        return Optional.of(new SeasonFolder(season.get().seasonNumber().orElseThrow(), i));
      }
    }

    return Optional.empty();
  }

  private Optional<SeasonPathMetadataParser.Result> seasonFolder(String name) {
    return seasonPathMetadataParser
        .parse(name)
        .filter(SeasonPathMetadataParser.Result::isSeasonFolder);
  }

  // "05 Episode Title" needs a season prefix. Keep unrelated folder text out of episode patterns.
  private Optional<EpisodePathResult> parseEpisode(String filename, Optional<SeasonFolder> season) {
    var prefix = season.map(folder -> "Season " + folder.number()).orElse("");
    return episodePathMetadataParser.parse(prefix + "/" + filename);
  }

  private Optional<VideoFileParserResult> seriesAtLibraryRoot(
      FileDiscovery discovery, VideoFileParserResult fileSeries) {
    var folder = discovery.libraryFolderName().map(seriesFolderNameParser::parse);
    if (StringUtils.isBlank(fileSeries.title())) {
      return folder;
    }

    if (folder.isEmpty() || !namesSameSeries(folder.get(), fileSeries)) {
      return Optional.of(fileSeries);
    }

    return completeFromFilename(folder.get(), fileSeries);
  }

  private record EpisodeLocation(
      @NonNull List<String> folders,
      @NonNull Optional<SeasonFolder> season,
      @NonNull String filepathUri) {}

  private Optional<VideoFileParserResult> resolveSeriesInfo(
      EpisodeLocation location, VideoFileParserResult fileSeries, SeriesFolderEvidence evidence) {
    var folders = location.folders();
    if (folders.isEmpty()) {
      return Optional.of(fileSeries);
    }

    var first = seriesFolderNameParser.parse(folders.getFirst());
    if (StringUtils.isBlank(first.title())) {
      return Optional.of(fileSeries);
    }

    if (hasYearOrId(first)) {
      return completeFromFilename(first, fileSeries);
    }

    var series = groupedSeries(location, fileSeries, evidence).orElse(first);
    // Only the second folder can have a provider id here, and no filename may contradict it.
    if (series.externalId() != null && !compatibleIdentifiers(series, fileSeries)) {
      return Optional.empty();
    }

    return completeFromFilename(series, fileSeries);
  }

  // The second folder, when it names a series and the first folder only groups it with others.
  private Optional<VideoFileParserResult> groupedSeries(
      EpisodeLocation location, VideoFileParserResult fileSeries, SeriesFolderEvidence evidence) {
    var season = location.season();
    if (season.filter(folder -> folder.index() > 1).isEmpty()) {
      return Optional.empty();
    }

    var name = location.folders().get(1);
    var nested = seriesFolderNameParser.parse(name);
    var looksLikeSeason = seasonFolder(name).isPresent();
    if (StringUtils.isBlank(nested.title()) || (looksLikeSeason && !hasYearOrId(nested))) {
      return Optional.empty();
    }

    // A provider id identifies the series even when the filename has a different title.
    if (nested.externalId() != null && !looksLikeSeason && !hasSeasonLabel(nested)) {
      return Optional.of(nested);
    }

    if (StringUtils.isNotBlank(fileSeries.title())) {
      return Optional.of(nested).filter(folder -> namesSameSeries(folder, fileSeries));
    }

    if (hasYearOrId(nested) && !looksLikeSeason) {
      return Optional.of(nested);
    }

    return Optional.of(nested)
        .filter(folder ->
            evidence.hasNamedEpisode(
                location.filepathUri(), filename -> namesSeries(filename, season, folder)));
  }

  // The season parser misses "Season 1" when a tag follows it. A bare number is a series title.
  private boolean hasSeasonLabel(VideoFileParserResult folder) {
    return !StringUtils.isNumeric(folder.title()) && seasonFolder(folder.title()).isPresent();
  }

  private boolean namesSeries(
      String filename, Optional<SeasonFolder> season, VideoFileParserResult nested) {
    return parseEpisode(filename, season)
        .map(this::seriesOf)
        .filter(series -> namesSameSeries(nested, series) && compatibleIdentifiers(nested, series))
        .isPresent();
  }

  // Release names often repeat the folder's year without parentheses, as in Harbor.2018.S01E01.
  private static boolean namesSameSeries(VideoFileParserResult folder, VideoFileParserResult file) {
    if (folder.hasSameTitleAs(file)) {
      return true;
    }

    if (folder.year() == null) {
      return false;
    }

    var titleWithYear = folder.title() + " " + folder.year();
    return folder.toBuilder().title(titleWithYear).build().hasSameTitleAs(file);
  }

  // A filename with the folder's title adds the fields the folder lacks. When the two disagree,
  // neither identifies the series.
  private static Optional<VideoFileParserResult> completeFromFilename(
      VideoFileParserResult folder, VideoFileParserResult file) {
    if (!namesSameSeries(folder, file)) {
      return Optional.of(folder);
    }

    if (!compatibleIdentifiers(folder, file)) {
      return Optional.empty();
    }

    var series = folder.toBuilder();
    if (folder.year() == null) {
      series.year(file.year());
    }

    if (folder.externalId() == null) {
      series.externalSource(file.externalSource()).externalId(file.externalId());
    }

    return Optional.of(series.build());
  }

  private static boolean compatibleIdentifiers(
      VideoFileParserResult folder, VideoFileParserResult file) {
    return compatible(folder.year(), file.year())
        && compatible(folder.externalSource(), file.externalSource())
        && compatible(folder.externalId(), file.externalId());
  }

  private static <T> boolean compatible(T folder, T file) {
    return folder == null || file == null || folder.equals(file);
  }

  private static boolean hasYearOrId(VideoFileParserResult result) {
    return result.year() != null || result.externalId() != null;
  }

  private VideoFileParserResult seriesOf(EpisodePathResult episode) {
    var name = Objects.toString(episode.getSeriesName(), "");
    return seriesFolderNameParser.parse(name.replace('.', ' '));
  }

  private record EpisodeToMatch(int number, String title, SeasonDetails details) {}

  private record RequestedSeason(Series series, String tmdbId, int number) {}

  private MatchingOutcome enrichSeriesMetadata(
      FileDiscovery discovery,
      MediaFile mediaFile,
      RemoteSearchResult searchResult,
      int seasonNumber,
      EpisodeToMatch episodeToMatch) {

    try {
      var seriesOutcome = findOrCreateSeries(discovery, searchResult);

      if (!(seriesOutcome instanceof MetadataFetchOutcome.Found(var series))) {
        return new MatchingOutcome.NotMatched(matchingFailureOf(mediaFile, seriesOutcome));
      }

      var seasonOpt = seasonRepository.findBySeriesIdAndSeasonNumber(series.getId(), seasonNumber);

      var effectiveSeason =
          resolveEffectiveSeasonNumber(
              discovery.library(), searchResult.externalId(), seasonNumber, seasonOpt);

      if (!(effectiveSeason instanceof MetadataFetchOutcome.Found(var effectiveSeasonNumber))) {
        return new MatchingOutcome.NotMatched(matchingFailureOf(mediaFile, effectiveSeason));
      }

      if (effectiveSeasonNumber != seasonNumber) {
        seasonOpt =
            seasonRepository.findBySeriesIdAndSeasonNumber(series.getId(), effectiveSeasonNumber);
      }

      var requested = new RequestedSeason(series, searchResult.externalId(), effectiveSeasonNumber);
      var outcome = episodeFor(discovery, requested, seasonOpt, episodeToMatch);
      if (!(outcome instanceof MetadataFetchOutcome.Found(var episode))) {
        return new MatchingOutcome.NotMatched(matchingFailureOf(mediaFile, outcome));
      }

      if (episode.isLegacyPlaceholder()) {
        var check = checkStoredSeason(discovery, requested, episode.getSeason());
        var attached = attachFile(mediaFile, episode, episodeToMatch.title());
        return check instanceof MatchingOutcome.CheckedSeason ? check : attached;
      }

      return attachFile(mediaFile, episode, episodeToMatch.title());
    } catch (Exception ex) {
      log.error("Failure enriching series metadata for MediaFile id: {}", mediaFile.getId(), ex);
      return new MatchingOutcome.NotMatched(
          new MatchingFailure(MediaFileStatus.ENRICHMENT_FAILED, ItemFailureReason.TEMPORARY));
    }
  }

  private MatchingOutcome attachFile(MediaFile mediaFile, Episode episode, String title) {
    var status = mediaFileRepository.attachToEpisode(mediaFile, episode, title);
    events.publishEvent(new CollectablesChangedEvent(Set.of(episode.getId())));
    return status == MediaFileStatus.MATCHED
        ? new MatchingOutcome.Matched()
        : new MatchingOutcome.NotMatched(MatchingFailure.of(status));
  }

  private MetadataFetchOutcome<Integer> resolveEffectiveSeasonNumber(
      Library library, String externalId, int seasonNumber, Optional<Season> existingSeason) {
    if (existingSeason.isPresent()
        || seasonNumber < EpisodePathMetadataParser.EARLIEST_TV_BROADCAST_YEAR) {
      return new MetadataFetchOutcome.Found<>(seasonNumber);
    }

    var resolved =
        seriesMetadataProviderResolver.resolveSeasonNumber(library, externalId, seasonNumber);

    if (resolved instanceof MetadataFetchOutcome.NotFound<Integer>) {
      log.warn(
          "Could not resolve year-based season {} for series TMDB id '{}'",
          seasonNumber,
          externalId);
    }

    return resolved;
  }

  private MetadataFetchOutcome<Episode> episodeFor(
      FileDiscovery discovery,
      RequestedSeason requested,
      Optional<Season> stored,
      EpisodeToMatch target) {
    var existing =
        stored.flatMap(season ->
            episodeRepository.findBySeasonIdAndEpisodeNumber(season.getId(), target.number()));
    if (existing.isPresent()
        && (target.details() == null || existing.get().getListing() == EpisodeListing.LISTED)) {
      return new MetadataFetchOutcome.Found<>(existing.get());
    }

    return loadSeason(discovery, requested, stored, target)
        .outcome()
        .map(season -> findOrCreateEpisode(season, discovery.library(), target));
  }

  private Episode findOrCreateEpisode(Season season, Library library, EpisodeToMatch requested) {
    return episodeRepository
        .findBySeasonIdAndEpisodeNumber(season.getId(), requested.number())
        .orElseGet(() ->
            UniqueRows.createOrUseStored(
                () -> createEpisode(season, library, requested),
                () ->
                    episodeRepository.findBySeasonIdAndEpisodeNumber(
                        season.getId(), requested.number())));
  }

  private Episode createEpisode(Season season, Library library, EpisodeToMatch requested) {
    var episode =
        episodeRepository.insertPlaceholder(
            Episode.builder()
                .title(
                    StringUtils.defaultIfBlank(requested.title(), "Episode " + requested.number()))
                .listing(EpisodeListing.NOT_LISTED)
                .episodeNumber(requested.number())
                .season(season)
                .library(library)
                .build());
    events.publishEvent(new CollectablesChangedEvent(Set.of(episode.getId())));
    return episode;
  }

  private MetadataFetchOutcome<Series> findOrCreateSeries(
      FileDiscovery discovery, RemoteSearchResult searchResult) {
    var existing =
        seriesService.findInLibraryByTmdbId(discovery.library().getId(), searchResult.externalId());
    if (existing.isPresent()) {
      return new MetadataFetchOutcome.Found<>(existing.get());
    }

    return seriesMetadataProviderResolver
        .getMetadata(searchResult, discovery.library())
        .map(metadataResult ->
            UniqueRows.createOrUseStored(
                () ->
                    seriesService.createSeriesWithAssociations(
                        metadataResult, discovery.artworkRun()),
                () ->
                    seriesService.findInLibraryByTmdbId(
                        discovery.library().getId(), searchResult.externalId())));
  }

  private SeasonListings.Lookup loadSeason(
      FileDiscovery discovery,
      RequestedSeason requested,
      Optional<Season> stored,
      EpisodeToMatch target) {
    return discovery
        .listings()
        .once(
            requested.series().getId(),
            requested.number(),
            () -> {
              var listing = seasonDetails(discovery.library(), requested, target);
              if (listing instanceof MetadataFetchOutcome.NotFound<?> && stored.isPresent()) {
                seriesService.repairLegacyPlaceholders(requested.series(), requested.number());
                return new MetadataFetchOutcome.Found<>(stored.get());
              }

              return listing.map(details -> {
                if (stored.isPresent() && unlistedWatcherFile(discovery, target, details)) {
                  return stored.get();
                }

                return saveSeason(
                    SeasonWithEpisodesRequest.builder()
                        .series(requested.series())
                        .details(details)
                        .library(discovery.library())
                        .artworkRun(discovery.artworkRun())
                        .build(),
                    stored.isPresent());
              });
            });
  }

  private MetadataFetchOutcome<SeasonDetails> seasonDetails(
      Library library, RequestedSeason requested, EpisodeToMatch target) {
    if (target != null && target.details() != null) {
      return new MetadataFetchOutcome.Found<>(target.details());
    }

    return seriesMetadataProviderResolver.getSeasonDetails(
        library, requested.tmdbId(), requested.number());
  }

  private static boolean unlistedWatcherFile(
      FileDiscovery discovery, EpisodeToMatch target, SeasonDetails details) {
    return target != null
        && discovery.artworkRun().libraryOperationId().isEmpty()
        && details.episodes().stream().noneMatch(ep -> ep.episodeNumber() == target.number());
  }

  private Season saveSeason(SeasonWithEpisodesRequest request, boolean stored) {
    if (stored) {
      return seriesService.refreshSeasonWithEpisodes(request);
    }

    return UniqueRows.createOrUseStored(
        () -> seriesService.createSeasonWithEpisodes(request),
        () ->
            seasonRepository.findBySeriesIdAndSeasonNumber(
                request.series().getId(), request.details().seasonNumber()));
  }

  private static MatchingFailure matchingFailureOf(
      MediaFile mediaFile, MetadataFetchOutcome<?> outcome) {
    log.error("Failed to fetch series metadata for MediaFile id: {}", mediaFile.getId());
    if (outcome instanceof MetadataFetchOutcome.Failed<?> failed) {
      return new MatchingFailure(MediaFileStatus.ENRICHMENT_FAILED, failed.reason());
    }

    return MatchingFailure.of(MediaFileStatus.METADATA_NOT_FOUND);
  }

  private boolean isDateOnlyEpisode(EpisodePathResult result) {
    return result.isOnlyDate() && result.getDate() != null;
  }

  private MatchingOutcome markIfNotMatched(MediaFile mediaFile, MatchingOutcome outcome) {
    if (outcome instanceof MatchingOutcome.NotMatched(var failure)
        && failure.status() != MediaFileStatus.EPISODE_NOT_LISTED) {
      mediaFileRepository.tryMarkMatchingFailed(mediaFile.getId(), failure);
    }

    return outcome;
  }

  private MatchingOutcome markMatchingFailed(MediaFile mediaFile, MatchingFailure failure) {
    return markIfNotMatched(mediaFile, new MatchingOutcome.NotMatched(failure));
  }
}
