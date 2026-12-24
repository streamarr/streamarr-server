package com.streamarr.server.repositories.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("IntegrationTest")
@DisplayName("Media File Repository Integration Tests")
class MediaFileRepositoryIT extends AbstractIntegrationTest {

  @Autowired private MediaFileRepository files;
  @Autowired private MovieRepository movies;
  @Autowired private LibraryRepository libraries;

  @Test
  @DisplayName("Should find the items that have files among more items than one query can bind")
  void shouldFindTheItemsThatHaveFilesAmongMoreItemsThanOneQueryCanBind() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var movie =
        movies.saveAndFlush(
            Movie.builder().title("Sunrise").titleSort("Sunrise").library(library).build());
    files.saveAndFlush(
        MediaFile.builder()
            .libraryId(library.getId())
            .mediaId(movie.getId())
            .filepathUri("file:///Sunrise.mkv")
            .filename("Sunrise.mkv")
            .status(MediaFileStatus.MATCHED)
            .build());
    // PostgreSQL's protocol binds at most 65,535 parameters to one query.
    var items =
        Stream.concat(Stream.generate(UUID::randomUUID).limit(65_535), Stream.of(movie.getId()))
            .toList();

    assertThat(files.findDistinctMediaIdsByMediaIdIn(items)).containsExactly(movie.getId());
  }
}
