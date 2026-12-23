package com.streamarr.server.services.library;

import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.MatchingFailure;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.MovieService;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.metadata.MetadataFetchOutcome;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.Found;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.NotFound;
import com.streamarr.server.services.metadata.MetadataSearchOutcome.TemporarilyUnavailable;
import com.streamarr.server.services.metadata.RemoteSearchResult;
import com.streamarr.server.services.metadata.movie.MovieMetadataProviderResolver;
import com.streamarr.server.services.parsers.video.DefaultVideoFileMetadataParser;
import com.streamarr.server.services.parsers.video.ExternalIdVideoFileMetadataParser;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class MovieFileProcessor {

  private final DefaultVideoFileMetadataParser defaultVideoFileMetadataParser;
  private final ExternalIdVideoFileMetadataParser externalIdVideoFileMetadataParser;
  private final MovieMetadataProviderResolver movieMetadataProviderResolver;
  private final MovieService movieService;
  private final MediaFileRepository mediaFileRepository;

  public MovieFileProcessor(
      DefaultVideoFileMetadataParser defaultVideoFileMetadataParser,
      ExternalIdVideoFileMetadataParser externalIdVideoFileMetadataParser,
      MovieMetadataProviderResolver movieMetadataProviderResolver,
      MovieService movieService,
      MediaFileRepository mediaFileRepository) {
    this.defaultVideoFileMetadataParser = defaultVideoFileMetadataParser;
    this.externalIdVideoFileMetadataParser = externalIdVideoFileMetadataParser;
    this.movieMetadataProviderResolver = movieMetadataProviderResolver;
    this.movieService = movieService;
    this.mediaFileRepository = mediaFileRepository;
  }

  public MatchingOutcome process(FileDiscovery discovery, MediaFile mediaFile) {
    var mediaInformationResult = parseMediaFileForMovieInfo(discovery, mediaFile);

    if (mediaInformationResult.isEmpty()) {
      var outcome =
          markMatchingFailed(
              mediaFile, MatchingFailure.of(MediaFileStatus.METADATA_PARSING_FAILED));

      log.error(
          "Failed to parse MediaFile id: {} at path: '{}'",
          mediaFile.getId(),
          mediaFile.getFilepathUri());

      return outcome;
    }

    log.info(
        "Parsed filename for MediaFile id: {}. Title: {} and Year: {}",
        mediaFile.getId(),
        mediaInformationResult.get().title(),
        mediaInformationResult.get().year());

    var searchOutcome =
        movieMetadataProviderResolver.search(discovery.library(), mediaInformationResult.get());

    return switch (searchOutcome) {
      case NotFound _ -> {
        var outcome =
            markMatchingFailed(mediaFile, MatchingFailure.of(MediaFileStatus.METADATA_NOT_FOUND));

        log.error(
            "Failed to find matching search result for MediaFile id: {} at path: '{}'",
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
            "Metadata provider unavailable for MediaFile id: {} at path: '{}'",
            mediaFile.getId(),
            mediaFile.getFilepathUri(),
            unavailable.cause());
        yield outcome;
      }
      case Found(var movieSearchResult) -> {
        log.info(
            "Found metadata search result during enrichment for MediaFile id: {}. Metadata provider: {} and External id: {}",
            mediaFile.getId(),
            movieSearchResult.externalSourceType(),
            movieSearchResult.externalId());

        yield markIfNotMatched(
            mediaFile, enrichMovieMetadata(discovery, mediaFile, movieSearchResult));
      }
    };
  }

  private Optional<VideoFileParserResult> parseMediaFileForMovieInfo(
      FileDiscovery discovery, MediaFile mediaFile) {
    var filename = FilepathCodec.filenameOf(mediaFile.getFilepathUri());
    var parsed = defaultVideoFileMetadataParser.parse(filename);

    if (parsed.isEmpty() || StringUtils.isEmpty(parsed.get().title())) {
      return Optional.empty();
    }

    var result = parsed.get();
    if (result.year() == null) {
      result = parseFolderName(discovery, mediaFile, filename).orElse(result);
    }

    var externalIdResult = externalIdVideoFileMetadataParser.parse(filename);
    if (externalIdResult.isEmpty()) {
      return Optional.of(result);
    }

    return Optional.of(
        VideoFileParserResult.builder()
            .title(result.title())
            .year(result.year())
            .externalId(externalIdResult.get().externalId())
            .externalSource(externalIdResult.get().externalSource())
            .build());
  }

  private Optional<VideoFileParserResult> parseFolderName(
      FileDiscovery discovery, MediaFile mediaFile, String filename) {
    var folders = discovery.foldersOf(mediaFile);
    if (folders.isEmpty()) {
      return Optional.empty();
    }

    var parent = defaultVideoFileMetadataParser.parse(folders.getLast());
    var datedParent = parent.filter(result -> result.year() != null);
    if (datedParent.isPresent()
        || folders.size() == 1
        || discovery.hasSupplementalFolder(folders)) {
      return datedParent;
    }

    var file = defaultVideoFileMetadataParser.parse(StringUtils.substringBeforeLast(filename, "."));
    var confirmedParent = parent.filter(folder -> file.filter(folder::hasSameTitleAs).isPresent());
    return defaultVideoFileMetadataParser
        .parse(folders.getFirst())
        .filter(result -> result.year() != null)
        .filter(result ->
            confirmedParent.stream()
                .noneMatch(movie -> isGroupedBy(folders.getFirst(), result, movie)));
  }

  // "Festival 2020" groups Harbor, but "Harbor 2020" is the movie's own folder.
  private boolean isGroupedBy(
      String folder, VideoFileParserResult group, VideoFileParserResult movie) {
    return folder.endsWith(" " + group.year()) && !group.hasSameTitleAs(movie);
  }

  private MatchingOutcome enrichMovieMetadata(
      FileDiscovery discovery, MediaFile mediaFile, RemoteSearchResult remoteSearchResult) {
    try {
      return updateOrSaveEnrichedMovie(discovery, mediaFile, remoteSearchResult);
    } catch (Exception ex) {
      log.error("Failure enriching movie metadata:", ex);
      return new MatchingOutcome.NotMatched(
          new MatchingFailure(MediaFileStatus.ENRICHMENT_FAILED, ItemFailureReason.TEMPORARY));
    }
  }

  private MatchingOutcome updateOrSaveEnrichedMovie(
      FileDiscovery discovery, MediaFile mediaFile, RemoteSearchResult remoteSearchResult) {
    var tmdbId = remoteSearchResult.externalId();
    var optionalMovie = movieService.addMediaFileToMovieByTmdbId(tmdbId, mediaFile);

    if (optionalMovie.isPresent()) {
      markMediaFileAsMatched(mediaFile);
      return new MatchingOutcome.Matched();
    }

    return switch (movieMetadataProviderResolver.getMetadata(
        remoteSearchResult, discovery.library())) {
      case MetadataFetchOutcome.Found(var metadataResult) -> {
        UniqueRows.createOrUseStored(
            () ->
                movieService.createMovieWithAssociations(
                    metadataResult, mediaFile, discovery.artworkRun()),
            () -> movieService.addMediaFileToMovieByTmdbId(tmdbId, mediaFile));
        markMediaFileAsMatched(mediaFile);
        yield new MatchingOutcome.Matched();
      }
      case MetadataFetchOutcome.NotFound<?> _ ->
          new MatchingOutcome.NotMatched(MatchingFailure.of(MediaFileStatus.METADATA_NOT_FOUND));
      case MetadataFetchOutcome.Failed<?> failed ->
          new MatchingOutcome.NotMatched(
              new MatchingFailure(MediaFileStatus.ENRICHMENT_FAILED, failed.reason()));
    };
  }

  private void markMediaFileAsMatched(MediaFile mediaFile) {
    mediaFile.setStatus(MediaFileStatus.MATCHED);
    mediaFile.setFailureReason(null);
    mediaFileRepository.save(mediaFile);
  }

  private MatchingOutcome markIfNotMatched(MediaFile mediaFile, MatchingOutcome outcome) {
    if (outcome instanceof MatchingOutcome.NotMatched(var failure)) {
      mediaFileRepository.tryMarkMatchingFailed(mediaFile.getId(), failure);
    }

    return outcome;
  }

  private MatchingOutcome markMatchingFailed(MediaFile mediaFile, MatchingFailure failure) {
    return markIfNotMatched(mediaFile, new MatchingOutcome.NotMatched(failure));
  }
}
