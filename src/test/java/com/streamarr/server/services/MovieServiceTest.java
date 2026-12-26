package com.streamarr.server.services;

import static com.streamarr.server.fakes.TestImages.createTestImage;
import static com.streamarr.server.fixtures.ImageServiceFixture.imageServiceBuilder;
import static com.streamarr.server.fixtures.PaginationFixture.firstRows;
import static com.streamarr.server.fixtures.PaginationFixture.rowsFrom;
import static com.streamarr.server.fixtures.VisibleItemsFixture.everyItem;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.domain.AlphabetLetter;
import com.streamarr.server.domain.ExternalIdentifier;
import com.streamarr.server.domain.ExternalSourceType;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.Image;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageRefreshMode;
import com.streamarr.server.domain.media.ImageSize;
import com.streamarr.server.domain.media.ImageSource;
import com.streamarr.server.domain.media.ImageSource.TmdbImageSource;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.metadata.Company;
import com.streamarr.server.domain.metadata.Genre;
import com.streamarr.server.domain.metadata.Person;
import com.streamarr.server.domain.pagination.MediaFilter;
import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.PaginationDirection;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.fakes.FakeDeletedItemRepository;
import com.streamarr.server.fakes.FakeImageRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakeTmdbHttpService;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.ArtworkFixture;
import com.streamarr.server.fixtures.CreditServiceFixture;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MetadataFixture;
import com.streamarr.server.services.artwork.ArtworkRequestService;
import com.streamarr.server.services.artwork.ArtworkRun;
import com.streamarr.server.services.artwork.ArtworkRunSummary;
import com.streamarr.server.services.artwork.FinishedImageCounts;
import com.streamarr.server.services.metadata.MetadataResult;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Movie Service Tests")
class MovieServiceTest {

  private FakeMovieRepository movieRepository;
  private FakeImageRepository imageRepository;
  private FakeTmdbHttpService imageDownloader;
  private ArtworkFixture artwork;
  private ArtworkRequestService artworkRequestService;
  private ArtworkRun artworkRun;
  private MovieService movieService;

  @BeforeEach
  void setUp() {
    movieRepository = new FakeMovieRepository();
    imageRepository = new FakeImageRepository();
    imageDownloader = new FakeTmdbHttpService();
    imageDownloader.setImageData(createTestImage(600, 900));
    artwork =
        ArtworkFixture.builder()
            .imageRepository(imageRepository)
            .imageDownloader(imageDownloader)
            .build();
    artworkRequestService = artwork.artworkRequestService();
    artworkRun =
        artworkRequestService.openLibraryOperationRun(
            "scan", ImageRefreshMode.PRESERVE, UUID.randomUUID());
    var fileSystem = Jimfs.newFileSystem(Configuration.unix());
    var imageService =
        imageServiceBuilder().imageRepository(imageRepository).fileSystem(fileSystem).build();
    movieService =
        MovieService.builder()
            .movieRepository(movieRepository)
            .creditService(CreditServiceFixture.creditServiceBuilder().build())
            .libraryMoviesList(new LibraryMoviesList(movieRepository))
            .artworkRequestService(artworkRequestService)
            .imageService(imageService)
            .events(_ -> {})
            .addedTimes(new AddedTimes(new FakeDeletedItemRepository(), new MutableClock()))
            .build();
  }

  @AfterEach
  void tearDown() {
    artworkRun.close();
  }

  @Nested
  @DisplayName("Sorting")
  class Sorting {

    @Test
    @DisplayName("Should apply default title ASC sort when given empty filter")
    void shouldApplyDefaultTitleAscSortWhenGivenEmptyFilter() {
      movieRepository.save(movieBuilder("Zebra").build());
      movieRepository.save(movieBuilder("Apple").build());

      var result =
          movieService.getMoviesWithFilter(everyItem(MediaFilter.builder().build()), firstRows(10));

      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Apple", "Zebra");
    }

    @Test
    @DisplayName("Should apply provided sort direction when given explicit filter")
    void shouldApplyProvidedSortDirectionWhenGivenExplicitFilter() {
      movieRepository.save(movieBuilder("Apple").build());
      movieRepository.save(movieBuilder("Zebra").build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.TITLE)
              .sortDirection(SortDirection.DESC)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Zebra", "Apple");
    }

    @Test
    @DisplayName("Should sort by release date ascending when sort is RELEASE_DATE ASC")
    void shouldSortByReleaseDateWhenSortIsReleaseDateAsc() {
      movieRepository.save(
          Movie.builder().title("Old Movie").releaseDate(LocalDate.of(2000, 1, 1)).build());
      movieRepository.save(
          Movie.builder().title("New Movie").releaseDate(LocalDate.of(2024, 6, 15)).build());
      movieRepository.save(
          Movie.builder().title("Mid Movie").releaseDate(LocalDate.of(2010, 3, 20)).build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.RELEASE_DATE)
              .sortDirection(SortDirection.ASC)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      assertThat(result.rows())
          .extracting(pi -> pi.item().getTitle())
          .containsExactly("Old Movie", "Mid Movie", "New Movie");
    }

    @Test
    @DisplayName("Should sort by release date descending when sort is RELEASE_DATE DESC")
    void shouldSortByReleaseDateWhenSortIsReleaseDateDesc() {
      movieRepository.save(
          Movie.builder().title("Old Movie").releaseDate(LocalDate.of(2000, 1, 1)).build());
      movieRepository.save(
          Movie.builder().title("New Movie").releaseDate(LocalDate.of(2024, 6, 15)).build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.RELEASE_DATE)
              .sortDirection(SortDirection.DESC)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      assertThat(result.rows())
          .extracting(pi -> pi.item().getTitle())
          .containsExactly("New Movie", "Old Movie");
    }

    @Test
    @DisplayName("Should sort by runtime ascending when sort is RUNTIME ASC")
    void shouldSortByRuntimeWhenSortIsRuntimeAsc() {
      movieRepository.save(Movie.builder().title("Short").runtime(90).build());
      movieRepository.save(Movie.builder().title("Long").runtime(180).build());
      movieRepository.save(Movie.builder().title("Medium").runtime(120).build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.RUNTIME)
              .sortDirection(SortDirection.ASC)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      assertThat(result.rows())
          .extracting(pi -> pi.item().getTitle())
          .containsExactly("Short", "Medium", "Long");
    }

    @Test
    @DisplayName("Should sort by runtime descending when sort is RUNTIME DESC")
    void shouldSortByRuntimeWhenSortIsRuntimeDesc() {
      movieRepository.save(Movie.builder().title("Short").runtime(90).build());
      movieRepository.save(Movie.builder().title("Long").runtime(180).build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.RUNTIME)
              .sortDirection(SortDirection.DESC)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      assertThat(result.rows())
          .extracting(pi -> pi.item().getTitle())
          .containsExactly("Long", "Short");
    }

    @Test
    @DisplayName("Should place null release date last when sorting by release date")
    void shouldPlaceNullReleaseDateLastWhenSortingByReleaseDate() {
      movieRepository.save(
          Movie.builder().title("Dated Movie").releaseDate(LocalDate.of(2020, 1, 1)).build());
      movieRepository.save(Movie.builder().title("Undated Movie").build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.RELEASE_DATE)
              .sortDirection(SortDirection.ASC)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      assertThat(result.rows())
          .extracting(pi -> pi.item().getTitle())
          .containsExactly("Dated Movie", "Undated Movie");
    }

    @Test
    @DisplayName("Should place null release date last when sorting by RELEASE_DATE DESC")
    void shouldPlaceNullReleaseDateLastWhenSortingByReleaseDateDesc() {
      movieRepository.save(
          Movie.builder().title("Dated Movie").releaseDate(LocalDate.of(2020, 1, 1)).build());
      movieRepository.save(Movie.builder().title("Undated Movie").build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.RELEASE_DATE)
              .sortDirection(SortDirection.DESC)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      assertThat(result.rows())
          .extracting(pi -> pi.item().getTitle())
          .containsExactly("Dated Movie", "Undated Movie");
    }

    @Test
    @DisplayName("Should place null runtime last when sorting by runtime")
    void shouldPlaceNullRuntimeLastWhenSortingByRuntime() {
      movieRepository.save(Movie.builder().title("With Runtime").runtime(120).build());
      movieRepository.save(Movie.builder().title("No Runtime").build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.RUNTIME)
              .sortDirection(SortDirection.ASC)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      assertThat(result.rows())
          .extracting(pi -> pi.item().getTitle())
          .containsExactly("With Runtime", "No Runtime");
    }
  }

  @Nested
  @DisplayName("Cursor Pagination")
  class CursorPagination {

    @Test
    @DisplayName("Should paginate forward using cursor when sorted by title")
    void shouldPaginateForwardUsingCursorWhenSortedByTitle() {
      movieRepository.save(movieBuilder("Apple").build());
      movieRepository.save(movieBuilder("Banana").build());
      movieRepository.save(movieBuilder("Cherry").build());

      var filter = MediaFilter.builder().build();
      var firstPage = movieService.getMoviesWithFilter(everyItem(filter), firstRows(1));

      assertThat(firstPage.rows()).hasSize(1);
      assertThat(firstPage.rows().getFirst().item().getTitle()).isEqualTo("Apple");
      assertThat(firstPage.hasNextPage()).isTrue();

      var lastItem = firstPage.rows().getLast();
      var secondPage =
          movieService.getMoviesWithFilter(
              everyItem(filter), rowsFrom(1, PaginationDirection.FORWARD, lastItem));

      assertThat(secondPage.rows()).hasSize(1);
      assertThat(secondPage.rows().getFirst().item().getTitle()).isEqualTo("Banana");
      assertThat(secondPage.hasNextPage()).isTrue();
    }

    @Test
    @DisplayName("Should paginate backward using cursor when sorted by title")
    void shouldPaginateBackwardUsingCursorWhenSortedByTitle() {
      movieRepository.save(movieBuilder("Apple").build());
      movieRepository.save(movieBuilder("Banana").build());
      movieRepository.save(movieBuilder("Cherry").build());

      var filter = MediaFilter.builder().build();
      var allMovies = movieService.getMoviesWithFilter(everyItem(filter), firstRows(3));
      var lastItem = allMovies.rows().getLast();

      var backwardPage =
          movieService.getMoviesWithFilter(
              everyItem(filter), rowsFrom(1, PaginationDirection.REVERSE, lastItem));

      assertThat(backwardPage.rows()).hasSize(1);
      assertThat(backwardPage.rows().getFirst().item().getTitle()).isEqualTo("Banana");
      assertThat(backwardPage.hasPreviousPage()).isTrue();
    }

    @Test
    @DisplayName("Should maintain canonical order when paginating backward from TITLE DESC")
    void shouldMaintainCanonicalOrderWhenPaginatingBackwardFromTitleDesc() {
      movieRepository.save(movieBuilder("Apple").build());
      movieRepository.save(movieBuilder("Banana").build());
      movieRepository.save(movieBuilder("Cherry").build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.TITLE)
              .sortDirection(SortDirection.DESC)
              .build();

      var allMovies = movieService.getMoviesWithFilter(everyItem(filter), firstRows(3));
      assertThat(allMovies.rows()).hasSize(3);

      var lastItem = allMovies.rows().getLast();
      var backwardPage =
          movieService.getMoviesWithFilter(
              everyItem(filter), rowsFrom(1, PaginationDirection.REVERSE, lastItem));

      assertThat(backwardPage.rows()).hasSize(1);
      assertThat(backwardPage.rows().getFirst().item().getTitle()).isEqualTo("Banana");
    }

    @Test
    @DisplayName("Should maintain canonical order when paginating backward")
    void shouldMaintainCanonicalOrderWhenPaginatingBackward() {
      movieRepository.save(movieBuilder("Apple").build());
      movieRepository.save(movieBuilder("Banana").build());
      movieRepository.save(movieBuilder("Cherry").build());
      movieRepository.save(movieBuilder("Date").build());

      var filter = MediaFilter.builder().build();
      var forwardAll = movieService.getMoviesWithFilter(everyItem(filter), firstRows(4));
      var forwardTitles = forwardAll.rows().stream().map(pi -> pi.item().getTitle()).toList();

      var lastItem = forwardAll.rows().getLast();
      var backwardPage =
          movieService.getMoviesWithFilter(
              everyItem(filter), rowsFrom(3, PaginationDirection.REVERSE, lastItem));
      var backwardTitles = backwardPage.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(backwardTitles).containsExactlyElementsOf(forwardTitles.subList(0, 3));
    }

    @Test
    @DisplayName("Should return empty connection when no movies exist")
    void shouldReturnEmptyConnectionWhenNoMoviesExist() {
      var result =
          movieService.getMoviesWithFilter(everyItem(MediaFilter.builder().build()), firstRows(10));

      assertThat(result.rows()).isEmpty();
      assertThat(result.hasNextPage()).isFalse();
      assertThat(result.hasPreviousPage()).isFalse();
    }

    @Test
    @DisplayName("Should paginate forward when sorted by release date")
    void shouldPaginateForwardWhenSortedByReleaseDate() {
      movieRepository.save(
          Movie.builder().title("First").releaseDate(LocalDate.of(2000, 1, 1)).build());
      movieRepository.save(
          Movie.builder().title("Second").releaseDate(LocalDate.of(2010, 1, 1)).build());
      movieRepository.save(
          Movie.builder().title("Third").releaseDate(LocalDate.of(2020, 1, 1)).build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.RELEASE_DATE)
              .sortDirection(SortDirection.ASC)
              .build();

      var firstPage = movieService.getMoviesWithFilter(everyItem(filter), firstRows(1));
      assertThat(firstPage.rows().getFirst().item().getTitle()).isEqualTo("First");
      assertThat(firstPage.hasNextPage()).isTrue();

      var lastItem = firstPage.rows().getLast();
      var secondPage =
          movieService.getMoviesWithFilter(
              everyItem(filter), rowsFrom(1, PaginationDirection.FORWARD, lastItem));
      assertThat(secondPage.rows().getFirst().item().getTitle()).isEqualTo("Second");
    }
  }

  @Nested
  @DisplayName("Filter Dimensions")
  class FilterDimensions {

    @Test
    @DisplayName("Should include title above z in HASH filter when sortBy is RELEASE_DATE")
    void shouldIncludeTitleAboveZInHashFilterWhenSortByIsReleaseDate() {
      var libraryId = UUID.randomUUID();
      var library = Library.builder().id(libraryId).name("Movies").build();
      movieRepository.save(
          movieBuilder("Ωmega Movie")
              .releaseDate(LocalDate.of(2024, 1, 1))
              .library(library)
              .build());
      movieRepository.save(
          movieBuilder("123 Numbers")
              .releaseDate(LocalDate.of(2023, 6, 15))
              .library(library)
              .build());
      movieRepository.save(
          movieBuilder("Alpha Movie")
              .releaseDate(LocalDate.of(2022, 3, 10))
              .library(library)
              .build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.RELEASE_DATE)
              .sortDirection(SortDirection.ASC)
              .libraryId(libraryId)
              .startLetter(AlphabetLetter.HASH)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactlyInAnyOrder("123 Numbers", "Ωmega Movie");
    }

    @Test
    @DisplayName("Should filter by start letter as equality when sort is not TITLE")
    void shouldFilterByStartLetterAsEqualityWhenSortIsNotTitle() {
      var libraryId = UUID.randomUUID();
      var library = Library.builder().id(libraryId).name("Movies").build();
      movieRepository.save(movieBuilder("Alpha").library(library).build());
      movieRepository.save(movieBuilder("Avengers").library(library).build());
      movieRepository.save(movieBuilder("Batman").library(library).build());
      movieRepository.save(movieBuilder("Cherry").library(library).build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.ADDED)
              .sortDirection(SortDirection.ASC)
              .libraryId(libraryId)
              .startLetter(AlphabetLetter.A)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactlyInAnyOrder("Alpha", "Avengers");
    }

    @Test
    @DisplayName("Should filter by start letter as range when sort is TITLE")
    void shouldFilterByStartLetterAsRangeWhenSortIsTitle() {
      var libraryId = UUID.randomUUID();
      var library = Library.builder().id(libraryId).name("Movies").build();
      movieRepository.save(movieBuilder("Alpha").library(library).build());
      movieRepository.save(movieBuilder("Avengers").library(library).build());
      movieRepository.save(movieBuilder("Batman").library(library).build());
      movieRepository.save(movieBuilder("Cherry").library(library).build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.TITLE)
              .sortDirection(SortDirection.ASC)
              .libraryId(libraryId)
              .startLetter(AlphabetLetter.A)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Alpha", "Avengers", "Batman", "Cherry");
    }

    @Test
    @DisplayName("Should report previous page when letter jump has titles above the anchor")
    void shouldReportPreviousPageWhenLetterJumpHasTitlesAboveAnchor() {
      var libraryId = UUID.randomUUID();
      var library = Library.builder().id(libraryId).name("Movies").build();
      movieRepository.save(
          Movie.builder().title("Alpha").titleSort("Alpha").library(library).build());
      movieRepository.save(
          Movie.builder().title("Batman").titleSort("Batman").library(library).build());
      movieRepository.save(
          Movie.builder().title("Cherry").titleSort("Cherry").library(library).build());

      var filter =
          MediaFilter.builder()
              .sortBy(OrderMediaBy.TITLE)
              .sortDirection(SortDirection.ASC)
              .libraryId(libraryId)
              .startLetter(AlphabetLetter.B)
              .build();

      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Batman", "Cherry");
      assertThat(result.hasPreviousPage()).isTrue();
    }

    @Test
    @DisplayName("Should filter by single genre when genreIds has one ID")
    void shouldFilterBySingleGenreWhenGenreIdsHasOneId() {
      var genreAction = Genre.builder().name("Action").sourceId("action").build();
      genreAction.setId(UUID.randomUUID());
      var genreComedy = Genre.builder().name("Comedy").sourceId("comedy").build();
      genreComedy.setId(UUID.randomUUID());

      movieRepository.save(
          Movie.builder().title("Action Movie").genres(Set.of(genreAction)).build());
      movieRepository.save(
          Movie.builder().title("Comedy Movie").genres(Set.of(genreComedy)).build());
      movieRepository.save(
          Movie.builder().title("Action Comedy").genres(Set.of(genreAction, genreComedy)).build());

      var filter = MediaFilter.builder().genreIds(List.of(genreAction.getId())).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactlyInAnyOrder("Action Movie", "Action Comedy");
    }

    @Test
    @DisplayName("Should filter by multiple genres when genreIds has multiple IDs")
    void shouldFilterByMultipleGenresWhenGenreIdsHasMultipleIds() {
      var genreAction = Genre.builder().name("Action").sourceId("action").build();
      genreAction.setId(UUID.randomUUID());
      var genreComedy = Genre.builder().name("Comedy").sourceId("comedy").build();
      genreComedy.setId(UUID.randomUUID());
      var genreDrama = Genre.builder().name("Drama").sourceId("drama").build();
      genreDrama.setId(UUID.randomUUID());

      movieRepository.save(
          Movie.builder().title("Action Movie").genres(Set.of(genreAction)).build());
      movieRepository.save(
          Movie.builder().title("Comedy Movie").genres(Set.of(genreComedy)).build());
      movieRepository.save(Movie.builder().title("Drama Movie").genres(Set.of(genreDrama)).build());

      var filter =
          MediaFilter.builder().genreIds(List.of(genreAction.getId(), genreComedy.getId())).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactlyInAnyOrder("Action Movie", "Comedy Movie");
    }

    @Test
    @DisplayName("Should return all movies when genreIds is empty")
    void shouldReturnAllMoviesWhenGenreIdsIsEmpty() {
      movieRepository.save(Movie.builder().title("Movie A").build());
      movieRepository.save(Movie.builder().title("Movie B").build());

      var filter = MediaFilter.builder().genreIds(List.of()).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      assertThat(result.rows()).hasSize(2);
    }

    @Test
    @DisplayName("Should filter by single year when years has one value")
    void shouldFilterBySingleYearWhenYearsHasOneValue() {
      movieRepository.save(
          Movie.builder().title("Old Movie").releaseDate(LocalDate.of(2000, 6, 15)).build());
      movieRepository.save(
          Movie.builder().title("New Movie").releaseDate(LocalDate.of(2024, 3, 10)).build());
      movieRepository.save(
          Movie.builder().title("Mid Movie").releaseDate(LocalDate.of(2010, 11, 1)).build());

      var filter = MediaFilter.builder().years(List.of(2024)).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("New Movie");
    }

    @Test
    @DisplayName("Should filter by multiple years when years has multiple values")
    void shouldFilterByMultipleYearsWhenYearsHasMultipleValues() {
      movieRepository.save(
          Movie.builder().title("Year 2000").releaseDate(LocalDate.of(2000, 1, 1)).build());
      movieRepository.save(
          Movie.builder().title("Year 2010").releaseDate(LocalDate.of(2010, 6, 15)).build());
      movieRepository.save(
          Movie.builder().title("Year 2020").releaseDate(LocalDate.of(2020, 12, 25)).build());

      var filter = MediaFilter.builder().years(List.of(2000, 2020)).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactlyInAnyOrder("Year 2000", "Year 2020");
    }

    @Test
    @DisplayName("Should exclude null release date when filtering by year")
    void shouldExcludeNullReleaseDateWhenFilteringByYear() {
      movieRepository.save(
          Movie.builder().title("Dated").releaseDate(LocalDate.of(2024, 1, 1)).build());
      movieRepository.save(Movie.builder().title("Undated").build());

      var filter = MediaFilter.builder().years(List.of(2024)).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Dated");
    }

    @Test
    @DisplayName("Should filter by single content rating when contentRatings has one value")
    void shouldFilterBySingleContentRatingWhenContentRatingsHasOneValue() {
      movieRepository.save(
          Movie.builder()
              .title("PG-13 Movie")
              .contentRating(new ContentRating("MPAA", "PG-13", "US"))
              .build());
      movieRepository.save(
          Movie.builder()
              .title("R Movie")
              .contentRating(new ContentRating("MPAA", "R", "US"))
              .build());

      var filter = MediaFilter.builder().contentRatings(List.of("PG-13")).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("PG-13 Movie");
    }

    @Test
    @DisplayName(
        "Should filter by multiple content ratings when contentRatings has multiple values")
    void shouldFilterByMultipleContentRatingsWhenContentRatingsHasMultipleValues() {
      movieRepository.save(
          Movie.builder()
              .title("PG Movie")
              .contentRating(new ContentRating("MPAA", "PG", "US"))
              .build());
      movieRepository.save(
          Movie.builder()
              .title("R Movie")
              .contentRating(new ContentRating("MPAA", "R", "US"))
              .build());
      movieRepository.save(
          Movie.builder()
              .title("G Movie")
              .contentRating(new ContentRating("MPAA", "G", "US"))
              .build());

      var filter = MediaFilter.builder().contentRatings(List.of("PG", "R")).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactlyInAnyOrder("PG Movie", "R Movie");
    }

    @Test
    @DisplayName("Should filter by single studio when studioIds has one ID")
    void shouldFilterBySingleStudioWhenStudioIdsHasOneId() {
      var studioA = Company.builder().name("Studio A").build();
      studioA.setId(UUID.randomUUID());
      var studioB = Company.builder().name("Studio B").build();
      studioB.setId(UUID.randomUUID());

      movieRepository.save(
          Movie.builder().title("Studio A Movie").studios(Set.of(studioA)).build());
      movieRepository.save(
          Movie.builder().title("Studio B Movie").studios(Set.of(studioB)).build());

      var filter = MediaFilter.builder().studioIds(List.of(studioA.getId())).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Studio A Movie");
    }

    @Test
    @DisplayName("Should filter by multiple studios when studioIds has multiple IDs")
    void shouldFilterByMultipleStudiosWhenStudioIdsHasMultipleIds() {
      var studioA = Company.builder().name("Studio A").build();
      studioA.setId(UUID.randomUUID());
      var studioB = Company.builder().name("Studio B").build();
      studioB.setId(UUID.randomUUID());
      var studioC = Company.builder().name("Studio C").build();
      studioC.setId(UUID.randomUUID());

      movieRepository.save(
          Movie.builder().title("Studio A Movie").studios(Set.of(studioA)).build());
      movieRepository.save(
          Movie.builder().title("Studio B Movie").studios(Set.of(studioB)).build());
      movieRepository.save(
          Movie.builder().title("Studio C Movie").studios(Set.of(studioC)).build());

      var filter =
          MediaFilter.builder().studioIds(List.of(studioA.getId(), studioB.getId())).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactlyInAnyOrder("Studio A Movie", "Studio B Movie");
    }

    @Test
    @DisplayName("Should filter by single director when directorIds has one ID")
    void shouldFilterBySingleDirectorWhenDirectorIdsHasOneId() {
      var directorA = Person.builder().name("Director A").build();
      directorA.setId(UUID.randomUUID());
      var directorB = Person.builder().name("Director B").build();
      directorB.setId(UUID.randomUUID());

      movieRepository.save(
          Movie.builder().title("Director A Movie").directors(List.of(directorA)).build());
      movieRepository.save(
          Movie.builder().title("Director B Movie").directors(List.of(directorB)).build());

      var filter = MediaFilter.builder().directorIds(List.of(directorA.getId())).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Director A Movie");
    }

    @Test
    @DisplayName("Should filter by multiple directors when directorIds has multiple IDs")
    void shouldFilterByMultipleDirectorsWhenDirectorIdsHasMultipleIds() {
      var dirA = Person.builder().name("Dir A").build();
      dirA.setId(UUID.randomUUID());
      var dirB = Person.builder().name("Dir B").build();
      dirB.setId(UUID.randomUUID());
      var dirC = Person.builder().name("Dir C").build();
      dirC.setId(UUID.randomUUID());

      movieRepository.save(Movie.builder().title("Movie A").directors(List.of(dirA)).build());
      movieRepository.save(Movie.builder().title("Movie B").directors(List.of(dirB)).build());
      movieRepository.save(Movie.builder().title("Movie C").directors(List.of(dirC)).build());

      var filter = MediaFilter.builder().directorIds(List.of(dirA.getId(), dirB.getId())).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactlyInAnyOrder("Movie A", "Movie B");
    }

    @Test
    @DisplayName("Should filter by single cast member when castMemberIds has one ID")
    void shouldFilterBySingleCastMemberWhenCastMemberIdsHasOneId() {
      var actorA = Person.builder().name("Actor A").build();
      actorA.setId(UUID.randomUUID());
      var actorB = Person.builder().name("Actor B").build();
      actorB.setId(UUID.randomUUID());

      movieRepository.save(Movie.builder().title("Actor A Movie").cast(List.of(actorA)).build());
      movieRepository.save(Movie.builder().title("Actor B Movie").cast(List.of(actorB)).build());

      var filter = MediaFilter.builder().castMemberIds(List.of(actorA.getId())).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Actor A Movie");
    }

    @Test
    @DisplayName("Should filter by multiple cast members when castMemberIds has multiple IDs")
    void shouldFilterByMultipleCastMembersWhenCastMemberIdsHasMultipleIds() {
      var actorA = Person.builder().name("Actor A").build();
      actorA.setId(UUID.randomUUID());
      var actorB = Person.builder().name("Actor B").build();
      actorB.setId(UUID.randomUUID());
      var actorC = Person.builder().name("Actor C").build();
      actorC.setId(UUID.randomUUID());

      movieRepository.save(Movie.builder().title("Movie A").cast(List.of(actorA)).build());
      movieRepository.save(Movie.builder().title("Movie B").cast(List.of(actorB)).build());
      movieRepository.save(Movie.builder().title("Movie C").cast(List.of(actorC)).build());

      var filter =
          MediaFilter.builder().castMemberIds(List.of(actorA.getId(), actorB.getId())).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactlyInAnyOrder("Movie A", "Movie B");
    }

    @Test
    @DisplayName("Should return only unmatched movies when unmatched is true")
    void shouldReturnOnlyUnmatchedWhenUnmatchedTrue() {
      movieRepository.save(Movie.builder().title("Unmatched Movie").build());
      movieRepository.save(
          Movie.builder()
              .title("Matched Movie")
              .externalIds(
                  Set.of(
                      ExternalIdentifier.builder()
                          .externalSourceType(ExternalSourceType.TMDB)
                          .externalId("12345")
                          .build()))
              .build());

      var filter = MediaFilter.builder().unmatched(true).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));
      var titles = result.rows().stream().map(pi -> pi.item().getTitle()).toList();

      assertThat(titles).containsExactly("Unmatched Movie");
    }

    @Test
    @DisplayName("Should return all movies when unmatched is null")
    void shouldReturnAllWhenUnmatchedNull() {
      movieRepository.save(Movie.builder().title("Movie A").build());
      movieRepository.save(Movie.builder().title("Movie B").build());

      var filter = MediaFilter.builder().unmatched(null).build();
      var result = movieService.getMoviesWithFilter(everyItem(filter), firstRows(10));

      assertThat(result.rows()).hasSize(2);
    }
  }

  @Nested
  @DisplayName("Metadata Lifecycle")
  class MetadataLifecycle {

    @Test
    @DisplayName("Should fetch required artwork for saved movie when creating movie")
    void shouldFetchRequiredArtworkForSavedMovieWhenCreatingMovie() {
      var movie =
          Movie.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Inception")
              .build();
      var imageSources = List.<ImageSource>of(new TmdbImageSource(ImageType.POSTER, "/poster.jpg"));
      var metadataResult = new MetadataResult<>(movie, imageSources, Map.of(), Map.of());

      var saved = movieService.createMovieWithAssociations(metadataResult, mediaFile(), artworkRun);

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().saved(1).unavailable(1).build());
      assertThat(imageRepository.findByEntityIdAndEntityType(saved.getId(), ImageEntityType.MOVIE))
          .extracting(Image::getImageType)
          .containsOnly(ImageType.POSTER);
    }

    @Test
    @DisplayName("Should report unavailable artwork when creating movie without image sources")
    void shouldReportUnavailableArtworkWhenCreatingMovieWithoutImageSources() {
      var movie =
          Movie.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Inception")
              .build();
      var metadataResult = new MetadataResult<>(movie, List.of(), Map.of(), Map.of());

      movieService.createMovieWithAssociations(metadataResult, mediaFile(), artworkRun);

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().unavailable(2).build());
      assertThat(imageDownloader.getDownloadCount()).isZero();
    }

    @Test
    @DisplayName("Should overwrite scalar fields when refreshing movie metadata")
    void shouldOverwriteScalarFieldsWhenRefreshingMovieMetadata() {
      var existing =
          movieRepository.save(
              Movie.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Old Title")
                  .originalTitle("Old Original")
                  .titleSort("old title")
                  .tagline("Old tagline")
                  .summary("Old summary")
                  .runtime(90)
                  .contentRating(new ContentRating("MPAA", "PG", "US"))
                  .releaseDate(LocalDate.of(2000, 1, 1))
                  .build());

      var fresh =
          Movie.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("New Title")
              .originalTitle("New Original")
              .titleSort("new title")
              .tagline("New tagline")
              .summary("New summary")
              .runtime(148)
              .contentRating(new ContentRating("MPAA", "PG-13", "US"))
              .releaseDate(LocalDate.of(2010, 7, 16))
              .build();
      var metadataResult = new MetadataResult<>(fresh, List.of(), Map.of(), Map.of());

      var result = movieService.refreshMovieMetadata(existing, metadataResult, artworkRun);

      assertThat(result.getTitle()).isEqualTo("New Title");
      assertThat(result.getOriginalTitle()).isEqualTo("New Original");
      assertThat(result.getTitleSort()).isEqualTo("new title");
      assertThat(result.getTagline()).isEqualTo("New tagline");
      assertThat(result.getSummary()).isEqualTo("New summary");
      assertThat(result.getRuntime()).isEqualTo(148);
      assertThat(result.getContentRating().value()).isEqualTo("PG-13");
      assertThat(result.getReleaseDate()).isEqualTo(LocalDate.of(2010, 7, 16));
      assertThat(result.getId()).isEqualTo(existing.getId());

      var persisted = movieRepository.findById(result.getId()).orElseThrow();
      assertThat(persisted.getTitle()).isEqualTo("New Title");
    }

    @Test
    @DisplayName("Should overwrite existing fields with null when fresh metadata has null fields")
    void shouldOverwriteExistingFieldsWithNullWhenFreshMetadataHasNullFields() {
      var existing =
          movieRepository.save(
              Movie.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Inception")
                  .tagline("Old tagline")
                  .summary("Old summary")
                  .contentRating(new ContentRating("MPAA", "PG", "US"))
                  .build());

      var fresh =
          Movie.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Inception")
              .titleSort("inception")
              .build();
      var metadataResult = new MetadataResult<>(fresh, List.of(), Map.of(), Map.of());

      var result = movieService.refreshMovieMetadata(existing, metadataResult, artworkRun);

      assertThat(result.getTagline()).isNull();
      assertThat(result.getSummary()).isNull();
      assertThat(result.getContentRating()).isNull();
    }

    @Test
    @DisplayName("Should update associations when refreshing movie metadata")
    void shouldUpdateAssociationsWhenRefreshingMovieMetadata() {
      var existing =
          movieRepository.save(
              Movie.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Inception")
                  .build());

      var fresh =
          Movie.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Inception")
              .cast(List.of(Person.builder().name("Leonardo DiCaprio").sourceId("6193").build()))
              .directors(
                  List.of(Person.builder().name("Christopher Nolan").sourceId("525").build()))
              .genres(Set.of(Genre.builder().name("Sci-Fi").sourceId("878").build()))
              .studios(Set.of(Company.builder().name("Warner Bros.").sourceId("174").build()))
              .build();
      var metadataResult = MetadataFixture.<Movie>metadataResultBuilder().entity(fresh).build();

      var result = movieService.refreshMovieMetadata(existing, metadataResult, artworkRun);

      assertThat(result.getCast()).extracting(Person::getName).containsExactly("Leonardo DiCaprio");
      assertThat(result.getDirectors())
          .extracting(Person::getName)
          .containsExactly("Christopher Nolan");
      assertThat(result.getGenres()).extracting(Genre::getName).containsExactly("Sci-Fi");
      assertThat(result.getStudios()).extracting(Company::getName).containsExactly("Warner Bros.");
    }

    @Test
    @DisplayName("Should fetch required artwork for existing movie when refreshing metadata")
    void shouldFetchRequiredArtworkForExistingMovieWhenRefreshingMetadata() {
      var existing =
          movieRepository.save(
              Movie.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Inception")
                  .build());
      var imageSources = List.<ImageSource>of(new TmdbImageSource(ImageType.POSTER, "/poster.jpg"));
      var fresh =
          Movie.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Inception")
              .build();
      var metadataResult = new MetadataResult<>(fresh, imageSources, Map.of(), Map.of());

      movieService.refreshMovieMetadata(existing, metadataResult, artworkRun);

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().saved(1).unavailable(1).build());
      assertThat(
              imageRepository.findByEntityIdAndEntityType(existing.getId(), ImageEntityType.MOVIE))
          .extracting(Image::getImageType)
          .containsOnly(ImageType.POSTER);
    }

    @Test
    @DisplayName("Should replace stored artwork when refresh run forces refresh")
    void shouldReplaceStoredArtworkWhenRefreshRunForcesRefresh() {
      var existing =
          movieRepository.save(
              Movie.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Inception")
                  .build());
      var stored = seedImage(existing.getId());
      var imageSources = List.<ImageSource>of(new TmdbImageSource(ImageType.POSTER, "/poster.jpg"));
      var metadataResult =
          new MetadataResult<>(
              Movie.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Inception")
                  .build(),
              imageSources,
              Map.of(),
              Map.of());

      var forcedRun =
          artworkRequestService.openLibraryOperationRun(
              "refresh", ImageRefreshMode.FORCE_REFRESH, UUID.randomUUID());

      movieService.refreshMovieMetadata(existing, metadataResult, forcedRun);

      assertThat(closeAndAwait(forcedRun).counts().saved()).isOne();
      assertThat(
              imageRepository.findByEntityIdAndEntityType(existing.getId(), ImageEntityType.MOVIE))
          .extracting(Image::getId)
          .isNotEmpty()
          .doesNotContain(stored.getId());
    }

    @Test
    @DisplayName(
        "Should report unavailable artwork when refreshing movie metadata with empty sources")
    void shouldReportUnavailableArtworkWhenRefreshingMovieMetadataWithEmptySources() {
      var existing =
          movieRepository.save(
              Movie.builder()
                  .library(LibraryFixtureCreator.buildFakeLibraryWithId())
                  .title("Inception")
                  .build());
      var fresh =
          Movie.builder()
              .library(LibraryFixtureCreator.buildFakeLibraryWithId())
              .title("Inception")
              .build();
      var metadataResult = new MetadataResult<>(fresh, List.of(), Map.of(), Map.of());

      movieService.refreshMovieMetadata(existing, metadataResult, artworkRun);

      assertThat(awaitArtwork().counts())
          .isEqualTo(FinishedImageCounts.builder().unavailable(2).build());
    }
  }

  private ArtworkRunSummary awaitArtwork() {
    return closeAndAwait(artworkRun);
  }

  private ArtworkRunSummary closeAndAwait(ArtworkRun run) {
    return artwork.closeAndAwait(run);
  }

  private static MediaFile mediaFile() {
    return MediaFile.builder()
        .filename("inception.mkv")
        .filepathUri("/movies/inception.mkv")
        .size(1000L)
        .build();
  }

  private static Movie.MovieBuilder<?, ?> movieBuilder(String title) {
    return Movie.builder().title(title).titleSort(title);
  }

  private Image seedImage(UUID entityId) {
    return imageRepository.save(
        Image.builder()
            .entityId(entityId)
            .entityType(ImageEntityType.MOVIE)
            .imageType(ImageType.POSTER)
            .variant(ImageSize.SMALL)
            .width(185)
            .height(278)
            .path("movie/" + entityId + "/poster/small.jpg")
            .build());
  }
}
