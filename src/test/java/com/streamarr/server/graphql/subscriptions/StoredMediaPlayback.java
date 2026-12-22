package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.support.AuthTestSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.function.ThrowingConsumer;

/** Starts playback of media files that it stores, and on close removes everything it created. */
@Builder
final class StoredMediaPlayback implements AutoCloseable {

  private final LibraryRepository libraries;
  private final MediaFileRepository mediaFiles;
  private final PlaybackSessionService playbackSessions;
  private final AuthTestSupport auth;
  private final List<UUID> libraryIds = new ArrayList<>();
  private final List<UUID> mediaFileIds = new ArrayList<>();

  Library library() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    libraryIds.add(library.getId());
    return library;
  }

  StartedPlayback startedPlayback(AuthTestSupport.TestIdentity viewer, Library library) {
    var file =
        mediaFiles.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename(UUID.randomUUID() + ".mkv")
                .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                .build());
    mediaFileIds.add(file.getId());
    var started =
        acceptedPlayback(
            playbackSessions.start(
                startPlaybackBuilder()
                    .identity(auth.profileIdentityOf(viewer))
                    .mediaFileId(file.getId())
                    .build()));
    return new StartedPlayback(
        started.playbackSessionId(),
        started.currentFormatAttempt().streamSessionId(),
        file.getId());
  }

  /** Deletes the library and its media files, as another server instance's removal commits. */
  void deleteRows(Library library) {
    mediaFiles.deleteAll(mediaFiles.findByLibraryId(library.getId()));
    libraries.deleteById(library.getId());
  }

  @Override
  public void close() {
    assertAll(
        "removing the stored media playback",
        () -> playbackSessions.closeMediaFiles(Set.copyOf(mediaFileIds)),
        () -> assertAll("deleting its media files", each(mediaFileIds, mediaFiles::deleteById)),
        () -> assertAll("deleting its libraries", each(libraryIds, libraries::deleteById)));
  }

  private static Stream<Executable> each(List<UUID> ids, ThrowingConsumer<UUID> step) {
    return ids.stream().map(id -> () -> step.accept(id));
  }

  record StartedPlayback(UUID playbackSessionId, UUID streamSessionId, UUID mediaFileId) {}
}
