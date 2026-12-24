package com.streamarr.server.services.library;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.fakes.FakeDeletedItemRepository;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.services.AddedTimes;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Episode Arrivals Tests")
class EpisodeArrivalsTest {

  private final FakeMediaFileRepository files = new FakeMediaFileRepository();
  private final FakeEpisodeRepository episodes = new FakeEpisodeRepository(files);
  private final MutableClock clock = new MutableClock();
  private final EpisodeArrivals arrivals =
      EpisodeArrivals.builder()
          .episodes(episodes)
          .files(files)
          .events(_ -> {})
          .clock(clock)
          .addedTimes(new AddedTimes(new FakeDeletedItemRepository(), clock))
          .build();

  @Test
  @DisplayName(
      "Should mark each episode as gone when more lose their files than one query can bind")
  void shouldMarkEachEpisodeAsGoneWhenMoreLoseTheirFilesThanOneQueryCanBind() {
    var library = LibraryFixtureCreator.buildFakeSeriesLibrary();
    var series = Series.builder().id(UUID.randomUUID()).library(library).build();
    var season = Season.builder().id(UUID.randomUUID()).library(library).series(series).build();
    var missing =
        IntStream.rangeClosed(1, 65_536)
            .mapToObj(number ->
                episodes.save(
                    Episode.builder()
                        .library(library)
                        .season(season)
                        .episodeNumber(number)
                        .build()))
            .map(episode -> files.save(MediaFile.builder().mediaId(episode.getId()).build()))
            .toList();

    var removed = arrivals.remove(missing);

    assertThat(removed).hasSameSizeAs(missing);
    assertThat(files.findAll()).isEmpty();
    assertThat(episodes.findAll())
        .extracting(Episode::getLostFilesAt)
        .containsOnly(clock.instant());
  }
}
