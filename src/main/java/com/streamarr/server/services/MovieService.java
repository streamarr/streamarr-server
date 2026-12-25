package com.streamarr.server.services;

import static com.streamarr.server.domain.media.ContentRating.certificationsOf;

import com.streamarr.server.domain.media.ArtworkSources;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.ImageSource;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaType;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.metadata.Company;
import com.streamarr.server.domain.metadata.Genre;
import com.streamarr.server.domain.metadata.Person;
import com.streamarr.server.domain.metadata.Rating;
import com.streamarr.server.domain.metadata.Review;
import com.streamarr.server.domain.visibility.VisibleItems;
import com.streamarr.server.repositories.CompanyRepository;
import com.streamarr.server.repositories.GenreRepository;
import com.streamarr.server.repositories.PersonRepository;
import com.streamarr.server.repositories.RatingRepository;
import com.streamarr.server.repositories.ReviewRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.artwork.ArtworkRun;
import com.streamarr.server.services.artwork.ImageService;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.library.LibraryItemAddedEvent;
import com.streamarr.server.services.events.library.LibraryItemRemovedEvent;
import com.streamarr.server.services.events.library.LibraryItemUpdatedEvent;
import com.streamarr.server.services.events.library.RecentlyAddedMediaChangedEvent;
import com.streamarr.server.services.metadata.MetadataResult;
import com.streamarr.server.services.pagination.LibraryItemPager;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@Builder
@RequiredArgsConstructor
public class MovieService {

  private final MovieRepository movieRepository;
  private final CreditService creditService;
  private final LibraryMoviesList libraryMoviesList;
  private final ArtworkRequestService artworkRequestService;
  private final ImageService imageService;
  private final MediaFileRepository mediaFileRepository;
  private final PersonRepository personRepository;
  private final GenreRepository genreRepository;
  private final CompanyRepository companyRepository;
  private final RatingRepository ratingRepository;
  private final ReviewRepository reviewRepository;
  private final ApplicationEventPublisher events;
  private final AddedTimes addedTimes;
  private final TitleVisibilityService titleVisibility;

  /**
   * Attaches the file to the movie with this TMDB id in the file's own library. Versions of a title
   * in one library share its movie. A movie in another library never takes the file.
   */
  @Transactional
  public Optional<Movie> addMediaFileToMovieByTmdbId(String id, MediaFile mediaFile) {
    var movie = movieRepository.findInLibraryByTmdbId(mediaFile.getLibraryId(), id);

    if (movie.isEmpty()) {
      log.debug("No movie found with TMDB ID: {}", id);
      return Optional.empty();
    }

    var existing = movie.get();
    var previous = existing.getAddedAt();
    var absent = existing.getFiles().isEmpty();
    addedTimes.arrive(existing, mediaFile);
    existing.addFile(mediaFile);
    var saved = movieRepository.saveAndFlush(movie.get());
    if (absent || !saved.getAddedAt().equals(previous)) {
      events.publishEvent(
          new RecentlyAddedMediaChangedEvent(mediaFile.getLibraryId(), saved.getId()));
    }

    events.publishEvent(LibraryItemUpdatedEvent.forEveryProfile(saved, MediaType.MOVIE));
    return Optional.of(saved);
  }

  @Transactional
  public boolean tryDeleteMovieById(UUID movieId) {
    return movieRepository
        .findForUpdateById(movieId)
        .map(movie -> {
          addedTimes.saveDeletedItem(movie);
          deleteMovies(List.of(movie));
          events.publishEvent(
              LibraryItemRemovedEvent.of(
                  movie, MediaType.MOVIE, certificationsOf(movie.getContentRating())));
          return true;
        })
        .orElse(false);
  }

  @Transactional
  public void deleteByLibraryId(UUID libraryId) {
    deleteMovies(movieRepository.findByLibrary_Id(libraryId));
  }

  private void deleteMovies(List<Movie> movies) {
    if (movies.isEmpty()) {
      return;
    }

    imageService.prepareMovieDeletion(movies.stream().map(Movie::getId).toList());
    movieRepository.deleteAll(movies);
  }

  @Transactional
  public Movie saveMovieWithMediaFile(Movie movie, MediaFile mediaFile) {
    addedTimes.arrive(movie, mediaFile);
    var savedMovie = movieRepository.saveAndFlush(movie);

    savedMovie.addFile(mediaFile);

    var result = movieRepository.save(savedMovie);
    events.publishEvent(
        new RecentlyAddedMediaChangedEvent(result.getLibrary().getId(), result.getId()));
    return result;
  }

  @Transactional
  public Movie createMovieWithAssociations(
      MetadataResult<Movie> metadataResult, MediaFile mediaFile, ArtworkRun artworkRun) {
    var movie = metadataResult.entity();
    creditService
        .getOrCreateCredits(
            MediaTitleCreditsRequest.fromMetadataResult(
                metadataResult, ImageRefreshMode.PRESERVE, artworkRun))
        .copyTo(movie);

    var savedMovie = saveMovieWithMediaFile(movie, mediaFile);

    requestPrimaryArtwork(savedMovie.getId(), metadataResult.imageSources(), artworkRun);

    events.publishEvent(LibraryItemAddedEvent.of(savedMovie, MediaType.MOVIE));

    return savedMovie;
  }

  @Transactional
  public Movie refreshMovieMetadata(
      Movie item, MetadataResult<Movie> metadataResult, ArtworkRun artworkRun) {
    var existing = movieRepository.findForUpdateById(item.getId()).orElseThrow();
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
    existing.setReleaseDate(fresh.getReleaseDate());
    creditService
        .getOrCreateCredits(
            MediaTitleCreditsRequest.fromMetadataResult(
                metadataResult, artworkRun.imageRefreshMode(), artworkRun))
        .refresh(existing);

    var saved = movieRepository.saveAndFlush(existing);
    var isReRated = !formerCertifications.equals(certificationsOf(saved.getContentRating()));
    var changesList = isReRated || AddedTimes.changesOrder(previousTitle, saved);
    if (changesList && !saved.getFiles().isEmpty()) {
      events.publishEvent(
          new RecentlyAddedMediaChangedEvent(
              saved.getLibrary().getId(), saved.getId(), formerCertifications));
    }

    requestPrimaryArtwork(saved.getId(), metadataResult.imageSources(), artworkRun);
    events.publishEvent(
        LibraryItemUpdatedEvent.forEveryProfile(saved, MediaType.MOVIE, formerCertifications));
    return saved;
  }

  private void requestPrimaryArtwork(
      UUID movieId, List<ImageSource> sources, ArtworkRun artworkRun) {
    artworkRequestService.requestPrimaryArtwork(
        artworkRun,
        ArtworkSources.builder()
            .targetId(movieId)
            .targetType(ImageEntityType.MOVIE)
            .sources(sources)
            .build());
  }

  /** Empty for an id without a movie, and for a movie hidden from the selected Profile. */
  @Transactional(readOnly = true)
  public Optional<Movie> findById(AuthenticatedIdentity identity, UUID id) {
    if (!titleVisibility.mayLookUp(identity, id)) {
      return Optional.empty();
    }

    return movieRepository.findById(id);
  }

  /** Returns the movies with the given ids; an id without a movie is left out. */
  @Transactional(readOnly = true)
  public List<Movie> findMoviesByIds(Collection<UUID> movieIds) {
    return movieRepository.findAllById(movieIds);
  }

  /** Returns the given movie ids whose movie has no provider id. */
  @Transactional(readOnly = true)
  public Set<UUID> findUnmatchedMovieIds(Collection<UUID> movieIds) {
    return movieRepository.findUnmatchedMovieIds(movieIds);
  }

  @Transactional(readOnly = true)
  public List<MediaFile> findMediaFiles(UUID movieId) {
    return mediaFileRepository.findByMediaId(movieId);
  }

  @Transactional(readOnly = true)
  public List<Company> findStudios(UUID movieId) {
    return companyRepository.findByMovieId(movieId);
  }

  @Transactional(readOnly = true)
  public List<Person> findCast(UUID movieId) {
    return personRepository.findCastByMovieId(movieId);
  }

  @Transactional(readOnly = true)
  public List<Person> findDirectors(UUID movieId) {
    return personRepository.findDirectorsByMovieId(movieId);
  }

  @Transactional(readOnly = true)
  public List<Genre> findGenres(UUID movieId) {
    return genreRepository.findByMovieId(movieId);
  }

  @Transactional(readOnly = true)
  public List<Rating> findRatings(UUID movieId) {
    return ratingRepository.findByMovie_Id(movieId);
  }

  @Transactional(readOnly = true)
  public List<Review> findReviews(UUID movieId) {
    return reviewRepository.findByMovie_Id(movieId);
  }

  /** A page of a Library's movies, in the filter's sort order. */
  public ListPage<Movie> getMoviesWithFilter(VisibleItems items, PageRequest request) {
    return LibraryItemPager.page(libraryMoviesList, items, request);
  }
}
