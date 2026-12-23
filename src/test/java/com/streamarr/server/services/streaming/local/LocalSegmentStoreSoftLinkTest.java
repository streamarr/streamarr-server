package com.streamarr.server.services.streaming.local;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StoredSegments.acceptedStreamSessionIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.google.common.io.MoreFiles;
import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Feature;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.exceptions.UnsupportedSegmentFolderException;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper.Hooks;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamSessionFolders;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Local Segment Store Soft Link Tests")
class LocalSegmentStoreSoftLinkTest {

  private static final byte[] MEDIA_FILE = "a media file in a library".getBytes();
  private static final byte[] UPLOAD = "moof mdat of an uploaded media segment".getBytes();
  private static final String UPLOAD_NAME = "\\.upload-\\d+\\.tmp";

  @TempDir Path segmentFolder;
  @TempDir Path outside;

  @Test
  @DisplayName(
      "Should keep a folder outside the segment folder when the directory of deleted segments links"
          + " to it")
  void shouldKeepAFolderOutsideTheSegmentFolderWhenTheDirectoryOfDeletedSegmentsLinksToIt()
      throws IOException {
    var store = new LocalSegmentStore(segmentFolder);
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "segment0.m4s", "segment".getBytes());
    var sessionDirectory = StreamSessionFolders.onlyIn(segmentFolder);
    var outsideFile = Files.write(outside.resolve("movie.mkv"), "media".getBytes());
    Files.createSymbolicLink(sessionDirectory.resolve("link"), outside);

    store.deleteSegmentsOf(reg(sessionId));

    assertThat(outsideFile).exists();
    assertThat(sessionDirectory).doesNotExist();
  }

  // Without secure directory streams, a delete cannot rule out that a soft link replaces a
  // directory while the delete runs. Windows has none.
  @Test
  @DisplayName(
      "Should refuse the segment folder when its file system cannot delete a directory without"
          + " following soft links")
  void
      shouldRefuseTheSegmentFolderWhenItsFileSystemCannotDeleteADirectoryWithoutFollowingSoftLinks()
          throws IOException {
    var withoutSecureDirectoryStreams =
        Configuration.unix().toBuilder()
            .setSupportedFeatures(Feature.LINKS, Feature.SYMBOLIC_LINKS, Feature.FILE_CHANNEL)
            .build();
    try (var fileSystem = Jimfs.newFileSystem(withoutSecureDirectoryStreams)) {
      var folder = fileSystem.getPath("/segments");

      assertThatThrownBy(() -> new LocalSegmentStore(folder))
          .isInstanceOf(UnsupportedSegmentFolderException.class)
          .hasMessageContaining("/segments");
    }
  }

  @Test
  @DisplayName("Should fail when the segment folder cannot be created")
  void shouldFailWhenTheSegmentFolderCannotBeCreated() throws IOException {
    var regularFile = Files.createFile(outside.resolve("not-a-folder"));
    var folder = regularFile.resolve("segments");

    assertThatThrownBy(() -> new LocalSegmentStore(folder))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining(folder.toString());
  }

  @Test
  @DisplayName(
      "Should write no uploaded byte to a media file when a soft link to it replaces each file in"
          + " the segment folder before the file opens again")
  void shouldWriteNoUploadedByteToAMediaFileWhenASoftLinkReplacesEachFileBeforeItOpensAgain()
      throws IOException {
    try (var volume = Jimfs.newFileSystem(Configuration.unix())) {
      var mediaFile = mediaFileIn(volume);
      var segments = volume.getPath("/segments");
      var linkingVolume =
          ThrowingFileSystemWrapper.runningBeforeEachFileOpens(
              volume, replacingEachFileDirectlyInsideWithASoftLink(segments, mediaFile));
      var store = new LocalSegmentStore(linkingVolume.getPath("/segments"));
      var sessionId = acceptedStreamSessionIn(store);

      store.storeSegment(reg(sessionId), "segment0.m4s", UPLOAD);

      assertThat(mediaFile)
          .as("the media file that the soft link points to")
          .hasBinaryContent(MEDIA_FILE);
      assertThat(StoredSegments.bytes(store, sessionId, "segment0.m4s")).isEqualTo(UPLOAD);
      assertThat(entryNames(segments))
          .as("no temporary upload file remains in the segment folder")
          .containsExactly(StreamSessionFolders.onlyIn(segments).getFileName().toString());
    }
  }

  @Test
  @DisplayName(
      "Should store the upload under another upload name when a soft link to a media file holds"
          + " the first name")
  void shouldStoreTheUploadUnderAnotherUploadNameWhenASoftLinkToAMediaFileHoldsTheFirstName()
      throws IOException {
    try (var volume = Jimfs.newFileSystem(Configuration.unix())) {
      var mediaFile = mediaFileIn(volume);
      var segments = volume.getPath("/segments");
      var linkingVolume =
          ThrowingFileSystemWrapper.runningBeforeEachFileOpens(
              volume, placingSoftLinksAtFreeNamesDirectlyInside(segments, mediaFile, 1));
      var store = new LocalSegmentStore(linkingVolume.getPath("/segments"));
      var sessionId = acceptedStreamSessionIn(store);

      store.storeSegment(reg(sessionId), "segment0.m4s", UPLOAD);

      assertThat(mediaFile)
          .as("the media file that the soft link points to")
          .hasBinaryContent(MEDIA_FILE);
      assertThat(StoredSegments.bytes(store, sessionId, "segment0.m4s")).isEqualTo(UPLOAD);
      assertThat(entryNames(segments))
          .as("the stream session's folder and the soft link that held the first upload name")
          .hasSize(2)
          .contains(StreamSessionFolders.onlyIn(segments).getFileName().toString())
          .anySatisfy(name -> assertThat(name).matches(UPLOAD_NAME));
    }
  }

  // Each upload name that the store tries is held already, so only a bounded number of tries
  // ends the preparation.
  @Test
  @Timeout(10)
  @DisplayName(
      "Should fail the preparation and write no byte to a media file when soft links to it hold"
          + " every upload name that the store tries")
  void shouldFailThePreparationWhenSoftLinksToAMediaFileHoldEveryUploadNameThatTheStoreTries()
      throws IOException {
    try (var volume = Jimfs.newFileSystem(Configuration.unix())) {
      var mediaFile = mediaFileIn(volume);
      var linkingVolume =
          ThrowingFileSystemWrapper.runningBeforeEachFileOpens(
              volume,
              placingSoftLinksAtFreeNamesDirectlyInside(
                  volume.getPath("/segments"), mediaFile, Integer.MAX_VALUE));
      var store = new LocalSegmentStore(linkingVolume.getPath("/segments"));
      var registration = reg(acceptedStreamSessionIn(store));

      assertThatThrownBy(() -> store.prepareSegment(registration, "segment0.m4s"))
          .isInstanceOf(UncheckedIOException.class);

      assertThat(mediaFile)
          .as("the media file that the soft links point to")
          .hasBinaryContent(MEDIA_FILE);
    }
  }

  @Test
  @DisplayName(
      "Should store no segment in the folder that a soft link points to when the soft link sits at"
          + " a stream session's folder")
  void shouldStoreNoSegmentInTheFolderASoftLinkPointsToWhenItSitsAtAStreamSessionsFolder()
      throws IOException {
    try (var volume = Jimfs.newFileSystem(Configuration.unix())) {
      var library = Files.createDirectory(volume.getPath("/library"));
      var segments = volume.getPath("/segments");
      var linkingVolume =
          ThrowingFileSystemWrapper.withHooks(
              volume,
              Hooks.builder()
                  .beforeNewEntry(placingASoftLinkAtEachNewEntryDirectlyInside(segments, library))
                  .build());
      var store = new LocalSegmentStore(linkingVolume.getPath("/segments"));
      var sessionId = acceptedStreamSessionIn(store);

      var failure =
          catchThrowable(() -> store.storeSegment(reg(sessionId), "720p/segment0.m4s", UPLOAD));

      assertThat(library).as("the folder that the soft link points to").isEmptyDirectory();
      assertThat(failure).isInstanceOf(UncheckedIOException.class);
      assertThat(segments)
          .as("only the soft link remains in the segment folder")
          .isDirectoryNotContaining(entry -> !Files.isSymbolicLink(entry));
      assertThat(entryNames(segments)).hasSize(1);
    }
  }

  @Test
  @DisplayName(
      "Should store no segment in the folder that a soft link points to when the soft link sits at"
          + " a variant folder")
  void shouldStoreNoSegmentInTheFolderASoftLinkPointsToWhenItSitsAtAVariantFolder()
      throws IOException {
    var store = new LocalSegmentStore(segmentFolder);
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "init.mp4", "ftyp moov".getBytes());
    var sessionFolder = StreamSessionFolders.onlyIn(segmentFolder);
    Files.createSymbolicLink(sessionFolder.resolve("720p"), outside);

    var failure =
        catchThrowable(() -> store.storeSegment(reg(sessionId), "720p/segment0.m4s", UPLOAD));

    assertThat(outside).as("the folder that the soft link points to").isEmptyDirectory();
    assertThat(failure).isInstanceOf(UncheckedIOException.class);
    assertThat(entryNames(segmentFolder))
        .as("no temporary upload file remains in the segment folder")
        .containsExactly(sessionFolder.getFileName().toString());
  }

  @Test
  @DisplayName(
      "Should store no segment in the folder that a soft link points to when the soft link sits at"
          + " the audio renditions' folder")
  void shouldStoreNoSegmentInTheFolderASoftLinkPointsToWhenItSitsAtTheAudioRenditionsFolder()
      throws IOException {
    var store = new LocalSegmentStore(segmentFolder);
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "init.mp4", "ftyp moov".getBytes());
    var sessionFolder = StreamSessionFolders.onlyIn(segmentFolder);
    Files.createSymbolicLink(sessionFolder.resolve("audio"), outside);

    var failure =
        catchThrowable(() -> store.storeSegment(reg(sessionId), "audio/2/segment0.m4s", UPLOAD));

    assertThat(outside).as("the folder that the soft link points to").isEmptyDirectory();
    assertThat(failure).isInstanceOf(UncheckedIOException.class);
    assertThat(entryNames(segmentFolder))
        .as("no temporary upload file remains in the segment folder")
        .containsExactly(sessionFolder.getFileName().toString());
  }

  @Test
  @DisplayName(
      "Should store no variant's segment in the folder that a soft link points to when the soft"
          + " link replaces a stream session's folder after the stream session stored a segment")
  void shouldStoreNoVariantSegmentInTheFolderASoftLinkPointsToWhenItReplacesAStreamSessionsFolder()
      throws IOException {
    var store = new LocalSegmentStore(segmentFolder);
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "init.mp4", "ftyp moov".getBytes());
    var sessionFolder = StreamSessionFolders.onlyIn(segmentFolder);
    MoreFiles.deleteRecursively(sessionFolder);
    Files.createSymbolicLink(sessionFolder, outside);

    var failure =
        catchThrowable(() -> store.storeSegment(reg(sessionId), "720p/segment0.m4s", UPLOAD));

    assertThat(outside).as("the folder that the soft link points to").isEmptyDirectory();
    assertThat(failure).isInstanceOf(UncheckedIOException.class);
    assertThat(entryNames(segmentFolder))
        .as("no temporary upload file remains in the segment folder")
        .containsExactly(sessionFolder.getFileName().toString());
  }

  // Stands in for a soft link that takes a file's name in the segment folder once the file exists.
  private static Consumer<Path> replacingEachFileDirectlyInsideWithASoftLink(
      Path folder, Path linkTarget) {
    return opened -> {
      if (folder.equals(opened.getParent())
          && Files.isRegularFile(opened, LinkOption.NOFOLLOW_LINKS)) {
        replaceWithSoftLink(opened, linkTarget);
      }
    };
  }

  // Stands in for other entries that already hold the first names that the store tries in the
  // segment folder.
  private static Consumer<Path> placingSoftLinksAtFreeNamesDirectlyInside(
      Path folder, Path linkTarget, int names) {
    var remaining = new AtomicInteger(names);
    return opened -> {
      if (folder.equals(opened.getParent())
          && Files.notExists(opened, LinkOption.NOFOLLOW_LINKS)
          && remaining.getAndDecrement() > 0) {
        createSoftLink(opened, linkTarget);
      }
    };
  }

  // Stands in for another entry that takes a folder's name before the store creates the folder.
  private static Consumer<Path> placingASoftLinkAtEachNewEntryDirectlyInside(
      Path folder, Path linkTarget) {
    return entry -> {
      if (folder.equals(entry.getParent())) {
        createSoftLink(entry, linkTarget);
      }
    };
  }

  private static void replaceWithSoftLink(Path file, Path linkTarget) {
    try {
      Files.delete(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    createSoftLink(file, linkTarget);
  }

  private static void createSoftLink(Path link, Path linkTarget) {
    try {
      Files.createSymbolicLink(link, linkTarget);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Path mediaFileIn(FileSystem volume) throws IOException {
    var library = Files.createDirectory(volume.getPath("/library"));
    return Files.write(library.resolve("movie.mkv"), MEDIA_FILE);
  }

  private static List<String> entryNames(Path folder) throws IOException {
    try (var entries = Files.list(folder)) {
      return entries.map(entry -> entry.getFileName().toString()).toList();
    }
  }
}
