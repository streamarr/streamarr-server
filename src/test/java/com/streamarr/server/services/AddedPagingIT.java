package com.streamarr.server.services;

import static com.streamarr.server.fixtures.PaginationFixture.firstRows;
import static com.streamarr.server.fixtures.PaginationFixture.rowsAfter;
import static com.streamarr.server.fixtures.PaginationFixture.rowsBefore;
import static com.streamarr.server.fixtures.VisibleItemsFixture.everyItem;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.pagination.MediaFilter;
import com.streamarr.server.domain.pagination.OrderMediaBy;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

@Transactional
@Tag("IntegrationTest")
@DisplayName("Added Paging Tests")
class AddedPagingIT extends AbstractIntegrationTest {
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private MovieService service;
  @Autowired private SeriesService seriesService;
  @Autowired private SeriesRepository series;

  @Test
  @DisplayName("Should page by title and id in both directions when added times tie")
  void shouldPageByTitleAndIdInBothDirectionsWhenAddedTimesTie() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var recent = Instant.parse("2026-01-01T00:00:00Z");
    var zulu = movie(library, "Zulu", recent);
    var twins =
        Stream.of(movie(library, "apple", recent), movie(library, "Apple", recent))
            .sorted(Comparator.comparing(movie -> movie.getId().toString()))
            .toList();
    var oldest = movie(library, "Aardvark", recent.minusSeconds(1));
    var filter =
        MediaFilter.builder()
            .libraryId(library.getId())
            .sortBy(OrderMediaBy.ADDED)
            .sortDirection(SortDirection.DESC)
            .build();

    var first = service.getMoviesWithFilter(everyItem(filter), firstRows(1));
    assertThat(first.rows()).extracting(Row::item).containsExactly(twins.getFirst());
    var rest =
        service.getMoviesWithFilter(everyItem(filter), rowsAfter(3, first.rows().getFirst()));
    assertThat(rest.rows()).extracting(Row::item).containsExactly(twins.getLast(), zulu, oldest);
    var before = service.getMoviesWithFilter(everyItem(filter), rowsBefore(2, rest.rows().get(1)));
    assertThat(before.rows()).extracting(Row::item).containsExactlyElementsOf(twins);

    movies.delete(twins.getFirst());
    movies.flush();
    assertThat(
            service
                .getMoviesWithFilter(everyItem(filter), rowsAfter(1, first.rows().getFirst()))
                .rows())
        .extracting(Row::item)
        .containsExactly(twins.getLast());
    assertThat(
            service
                .getMoviesWithFilter(
                    everyItem(filter.toBuilder().sortDirection(SortDirection.ASC).build()),
                    firstRows(3))
                .rows())
        .extracting(Row::item)
        .containsExactly(oldest, twins.getLast(), zulu);
  }

  private Movie movie(Library library, String title, Instant arrival) {
    return movies.saveAndFlush(
        Movie.builder().title(title).titleSort(title).library(library).addedAt(arrival).build());
  }

  @Test
  @DisplayName("Should page undated series last when using either Added direction")
  void shouldPageUndatedSeriesLastWhenUsingEitherAddedDirection() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var dated =
        series.saveAndFlush(
            Series.builder()
                .library(library)
                .titleSort("Zulu")
                .addedAt(Instant.parse("2018-01-01T00:00:00Z"))
                .build());
    var beta = series.saveAndFlush(Series.builder().library(library).titleSort("Beta").build());
    var alpha = series.saveAndFlush(Series.builder().library(library).titleSort("Alpha").build());
    for (var direction : SortDirection.values()) {
      var filter =
          MediaFilter.builder()
              .libraryId(library.getId())
              .sortBy(OrderMediaBy.ADDED)
              .sortDirection(direction)
              .build();
      var page = seriesService.getSeriesWithFilter(everyItem(filter), firstRows(2));
      assertThat(page.rows())
          .extracting(row -> row.item().getId())
          .containsExactly(dated.getId(), alpha.getId());
      var last =
          seriesService.getSeriesWithFilter(everyItem(filter), rowsAfter(1, page.rows().getLast()));
      assertThat(last.rows()).extracting(row -> row.item().getId()).containsExactly(beta.getId());
      assertThat(
              seriesService
                  .getSeriesWithFilter(everyItem(filter), rowsBefore(2, last.rows().getFirst()))
                  .rows())
          .extracting(row -> row.item().getId())
          .containsExactly(dated.getId(), alpha.getId());
    }
  }

  @Test
  @DisplayName("Should page missing titles as empty when dated and undated series tie")
  void shouldPageMissingTitlesAsEmptyWhenDatedAndUndatedSeriesTie() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
    var time = Instant.parse("2001-01-01T00:00:00Z");
    var named =
        series.saveAndFlush(
            Series.builder().library(library).titleSort("Alpha").addedAt(time).build());
    var dated = unnamedSeries(library, time);
    var empty = unnamedSeries(library, null);
    var last = series.saveAndFlush(Series.builder().library(library).titleSort("Beta").build());
    for (var direction : SortDirection.values()) {
      var filter =
          MediaFilter.builder()
              .libraryId(library.getId())
              .sortBy(OrderMediaBy.ADDED)
              .sortDirection(direction)
              .build();
      var first = seriesService.getSeriesWithFilter(everyItem(filter), firstRows(1));
      assertThat(first.rows()).extracting(Row::item).containsExactly(dated.getFirst());
      var middle =
          seriesService.getSeriesWithFilter(
              everyItem(filter), rowsAfter(3, first.rows().getFirst()));
      assertThat(middle.rows())
          .extracting(Row::item)
          .containsExactly(dated.getLast(), named, empty.getFirst());
      var end =
          seriesService.getSeriesWithFilter(
              everyItem(filter), rowsAfter(2, middle.rows().getLast()));
      assertThat(end.rows()).extracting(Row::item).containsExactly(empty.getLast(), last);
      var before =
          seriesService.getSeriesWithFilter(
              everyItem(filter), rowsBefore(4, end.rows().getFirst()));
      assertThat(before.rows())
          .extracting(Row::item)
          .containsExactly(dated.getFirst(), dated.getLast(), named, empty.getFirst());
    }
  }

  private List<Series> unnamedSeries(Library library, Instant added) {
    return Stream.of(null, "")
        .map(title ->
            series.saveAndFlush(
                Series.builder().library(library).titleSort(title).addedAt(added).build()))
        .sorted(Comparator.comparing(show -> show.getId().toString()))
        .toList();
  }
}
