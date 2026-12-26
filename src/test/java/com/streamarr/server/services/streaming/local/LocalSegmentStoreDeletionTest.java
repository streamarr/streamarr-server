package com.streamarr.server.services.streaming.local;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StoredSegments.acceptedStreamSessionIn;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper.Hooks;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamSessionFolders;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.SegmentStore.PreparedSegment;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.BoundedTask;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Local Segment Store Deletion Tests")
class LocalSegmentStoreDeletionTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String MEDIA_SEGMENT = "720p/segment0.m4s";
  private static final String NEXT_MEDIA_SEGMENT = "720p/segment1.m4s";
  private static final String INITIALIZATION_SEGMENT = "720p/init.mp4";
  private static final String RENDITION_SEGMENT = "audio/2/segment0.m4s";
  private static final byte[] EARLIER = "moof mdat of the ended stream session".getBytes();
  private static final byte[] LATER = "moof mdat after the restart".getBytes();
  private static final byte[] DIFFERENT = "ftyp moov of another encoder".getBytes();

  private final UUID sessionId = UUID.randomUUID();
  private final StreamSessionRegistration restarted =
      StreamSessionRegistration.forStartOf(sessionId);
  private final Hold newEntries = new Hold();
  private final Hold moves = new Hold();
  private final Hold folderOpens = new Hold();
  private final Hold deletes = new Hold();
  private final Hold reads = new Hold();
  private final AtomicReference<String> undeletable = new AtomicReference<>();
  private final List<Path> attemptedEntries = new CopyOnWriteArrayList<>();
  private final List<FileChannel> openedSegments = new CopyOnWriteArrayList<>();
  private FileSystem volume;
  private Path segmentFolder;
  private LocalSegmentStore store;

  @BeforeEach
  void setUp() {
    volume = Jimfs.newFileSystem(Configuration.unix());
    segmentFolder = volume.getPath("/segments");
    var hooks =
        Hooks.builder()
            .beforeAccessCheck(reads::reach)
            .beforeFileOpens(reads::reach)
            .afterFileOpens(openedSegments::add)
            .beforeNewEntry(this::beforeNewEntry)
            .afterMove(moves::reach)
            .beforeListedFolderOpens(folderOpens::reach)
            .beforeDelete(this::beforeDelete)
            .build();
    store =
        new LocalSegmentStore(
            ThrowingFileSystemWrapper.withHooks(volume, hooks).getPath("/segments"));
    store.acceptSegmentsOf(reg(sessionId));
  }

  @AfterEach
  void tearDown() throws IOException {
    volume.close();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"segment0.m4s", MEDIA_SEGMENT, INITIALIZATION_SEGMENT, RENDITION_SEGMENT})
  @DisplayName(
      "Should create no folder when a segment prepared before the deletion of its stream session's"
          + " segments is published after it")
  void shouldCreateNoFolderWhenASegmentPreparedBeforeTheDeletionIsPublishedAfterIt(
      String segmentName) {
    try (var late = prepared(segmentName)) {
      store.deleteSegmentsOf(reg(sessionId));

      assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(attemptedEntries).noneMatch(entry -> segmentFolder.equals(entry.getParent()));
    assertThat(segmentFolder).isEmptyDirectory();
  }

  @Test
  @DisplayName(
      "Should leave no folder when a stream session's first segment is published after the store's"
          + " shutdown")
  void shouldLeaveNoFolderWhenAStreamSessionsFirstSegmentIsPublishedAfterTheStoresShutdown() {
    try (var late = prepared(MEDIA_SEGMENT)) {
      store.shutdown();

      assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(segmentFolder).isEmptyDirectory();
  }

  @Test
  @DisplayName(
      "Should delete the stream session's folder and refuse the segment when the move of the"
          + " segment's file has not ended")
  void shouldDeleteTheSessionsFolderAndRefuseTheSegmentWhenTheMoveOfItsFileHasNotEnded()
      throws Exception {
    newEntries.hold(path -> path.endsWith(MEDIA_SEGMENT));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      newEntries.awaitReached();
      var endedFolder = StreamSessionFolders.onlyIn(segmentFolder);

      deleteSegmentsWithinTheBound();

      assertThat(late.isDone()).isFalse();
      assertThat(endedFolder).doesNotExist();
      newEntries.release();
      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(segmentFolder).isEmptyDirectory();
  }

  // The upload finds the stream session running and then stops until the deletion has returned.
  @Test
  @DisplayName(
      "Should leave no folder and store the restarted stream session's segment when an earlier"
          + " upload creates its folder after the deletion")
  void shouldLeaveNoFolderAndStoreTheRestartedSessionsSegmentWhenAnEarlierUploadCreatesItsFolder()
      throws Exception {
    newEntries.hold(path -> segmentFolder.equals(path.getParent()));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      newEntries.awaitReached();

      deleteSegmentsWithinTheBound();

      newEntries.release();
      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(segmentFolder).isEmptyDirectory();
    store.acceptSegmentsOf(restarted);
    assertThat(store.storeSegment(restarted, MEDIA_SEGMENT, LATER))
        .isEqualTo(SegmentPublication.PUBLISHED);
    assertThat(StoredSegments.bytes(store, restarted, MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  // A lost worker connection ends the job attempt while its upload is still published. Another
  // upload that the server allowed before is prepared only now.
  @Test
  @DisplayName(
      "Should store nothing when another upload is prepared between the deletion and an earlier"
          + " upload's first folder")
  void shouldStoreNothingWhenAnotherUploadIsPreparedBetweenTheDeletionAndAnEarlierUploadsFolder()
      throws Exception {
    newEntries.hold(path -> segmentFolder.equals(path.getParent()));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      newEntries.awaitReached();
      deleteSegmentsWithinTheBound();
      prepared(NEXT_MEDIA_SEGMENT).close();

      newEntries.release();

      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(store.openSegment(reg(sessionId), MEDIA_SEGMENT)).isEmpty();
    assertThat(segmentFolder).isEmptyDirectory();
  }

  // A disk that stopped answering must not hold the server's shutdown for a start that ended.
  @Test
  @DisplayName(
      "Should shut down without the disk of an ended stream session when uploads of it were"
          + " prepared after its deletion")
  void shouldShutDownWithoutTheDiskOfAnEndedSessionWhenUploadsWerePreparedAfterItsDeletion()
      throws Exception {
    var running = acceptedStreamSessionIn(store);
    storeMediaSegmentOf(running);
    var runningFolder = StreamSessionFolders.onlyIn(segmentFolder);
    store.deleteSegmentsOf(reg(sessionId));
    prepared(MEDIA_SEGMENT).close();
    reads.hold(path -> segmentFolder.equals(path.getParent()) && !runningFolder.equals(path));

    BoundedTask.runWithin(BOUND, store::shutdown);

    assertThat(runningFolder).doesNotExist();
  }

  // The server ends its stream sessions one after the other within one budget (ADR 0072).
  @Test
  @DisplayName(
      "Should shut down within the bound of one deletion when the moves of several stream sessions"
          + " have not ended")
  void shouldShutDownWithinTheBoundOfOneDeletionWhenTheMovesOfSeveralSessionsHaveNotEnded()
      throws Exception {
    newEntries.hold(3, path -> path.endsWith(MEDIA_SEGMENT));
    try (var first = BoundedTask.start(() -> storeMediaSegmentOf(acceptedStreamSessionIn(store)));
        var second = BoundedTask.start(() -> storeMediaSegmentOf(acceptedStreamSessionIn(store)));
        var third = BoundedTask.start(() -> storeMediaSegmentOf(acceptedStreamSessionIn(store)))) {
      newEntries.awaitReached();
      assertThat(StreamSessionFolders.in(segmentFolder)).hasSize(3);

      BoundedTask.runWithin(BOUND, store::shutdown);

      assertThat(StreamSessionFolders.in(segmentFolder)).isEmpty();
      newEntries.release();
      assertThat(first.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
      assertThat(second.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
      assertThat(third.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }
  }

  @Test
  @DisplayName(
      "Should show no reader an earlier upload's segment when its file moves after the stream"
          + " session started again")
  void shouldShowNoReaderAnEarlierUploadsSegmentWhenItsFileMovesAfterTheStreamSessionRestarted()
      throws Exception {
    newEntries.hold(path -> path.endsWith(MEDIA_SEGMENT));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      newEntries.awaitReached();
      deleteSegmentsLeavingTheFolderOf(MEDIA_SEGMENT);
      store.acceptSegmentsOf(restarted);
      store.storeSegment(restarted, NEXT_MEDIA_SEGMENT, LATER);
      deletes.hold(path -> path.endsWith(MEDIA_SEGMENT));

      newEntries.release();
      deletes.awaitReached();

      for (var reader : List.of(reg(sessionId), restarted)) {
        assertThat(store.segmentExists(reader, MEDIA_SEGMENT)).isFalse();
        assertThat(store.openSegment(reader, MEDIA_SEGMENT)).isEmpty();
      }

      deletes.release();
      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(StoredSegments.bytes(store, restarted, NEXT_MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  @Test
  @DisplayName(
      "Should store the restarted stream session's segment at once when the move of an earlier"
          + " upload of it has not ended")
  void shouldStoreTheRestartedSessionsSegmentAtOnceWhenTheMoveOfAnEarlierUploadOfItHasNotEnded()
      throws Exception {
    newEntries.hold(path -> path.endsWith(MEDIA_SEGMENT));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      newEntries.awaitReached();
      deleteSegmentsLeavingTheFolderOf(MEDIA_SEGMENT);
      store.acceptSegmentsOf(restarted);

      BoundedTask.runWithin(BOUND, () -> store.storeSegment(restarted, MEDIA_SEGMENT, LATER));

      newEntries.release();
      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(StoredSegments.bytes(store, restarted, MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  // The deletion cannot remove a folder that a file moves into meanwhile, so it leaves the folder.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"segment0.m4s", MEDIA_SEGMENT, INITIALIZATION_SEGMENT, RENDITION_SEGMENT})
  @DisplayName(
      "Should leave no folder when a segment's file moves into a folder that the deletion of its"
          + " stream session's segments left")
  void shouldLeaveNoFolderWhenASegmentsFileMovesIntoAFolderThatTheDeletionLeft(String segmentName)
      throws Exception {
    newEntries.hold(path -> path.endsWith(segmentName));
    try (var late =
        BoundedTask.start(() -> store.storeSegment(reg(sessionId), segmentName, EARLIER))) {
      newEntries.awaitReached();
      deleteSegmentsLeavingTheFolderOf(segmentName);

      newEntries.release();

      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(segmentFolder).isEmptyDirectory();
  }

  @Test
  @DisplayName(
      "Should leave no folder when a late upload removes its own folder while the deletion"
          + " removes the stream session's folder")
  void shouldLeaveNoFolderWhenALateUploadRemovesItsOwnFolderWhileTheDeletionRemovesTheSessions()
      throws Exception {
    store.storeSegment(reg(sessionId), RENDITION_SEGMENT, EARLIER);
    newEntries.hold(path -> path.endsWith(MEDIA_SEGMENT));
    deletes.hold(path -> path.endsWith("720p"));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      newEntries.awaitReached();
      try (var deletion = BoundedTask.start(() -> store.deleteSegmentsOf(reg(sessionId)))) {
        deletes.awaitReached();
        newEntries.release();
        assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
        assertThat(StreamSessionFolders.in(segmentFolder)).hasSize(1);

        deletes.release();
        deletion.await(BOUND);
      }
    }

    assertThat(segmentFolder).isEmptyDirectory();
  }

  // The upload's file is in the folder when the deletion lists it, and gone when the deletion
  // reaches it. The other segment keeps the upload from removing the variant's folder itself.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {MEDIA_SEGMENT, RENDITION_SEGMENT})
  @DisplayName(
      "Should leave no folder when a late upload deletes its segment just before the deletion"
          + " reaches that segment")
  void shouldLeaveNoFolderWhenALateUploadDeletesItsSegmentJustBeforeTheDeletionReachesIt(
      String segmentName) throws Exception {
    store.storeSegment(reg(sessionId), segmentName.replace("segment0", "segment1"), EARLIER);
    moves.hold(path -> path.endsWith(segmentName));
    deletes.hold(path -> path.endsWith(segmentName));
    try (var late =
        BoundedTask.start(() -> store.storeSegment(reg(sessionId), segmentName, EARLIER))) {
      moves.awaitReached();
      try (var deletion = BoundedTask.start(() -> store.deleteSegmentsOf(reg(sessionId)))) {
        deletes.awaitReached();
        moves.release();
        assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);

        deletes.release();
        deletion.await(BOUND);
      }
    }

    assertThat(segmentFolder).isEmptyDirectory();
  }

  // Another program's file: the deletion tries once to remove it, and a late upload never does.
  @Test
  @DisplayName(
      "Should keep a file that the deletion could not remove when a late upload of the stream"
          + " session ends")
  void shouldKeepAFileThatTheDeletionCouldNotRemoveWhenALateUploadOfTheStreamSessionEnds()
      throws Exception {
    newEntries.hold(path -> path.endsWith(MEDIA_SEGMENT));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      newEntries.awaitReached();
      var foreignFile =
          Files.write(
              StreamSessionFolders.onlyIn(segmentFolder).resolve("movie.mkv"), "media".getBytes());
      undeletable.set("movie.mkv");
      deleteSegmentsWithinTheBound();
      undeletable.set(null);
      Files.createDirectories(foreignFile.resolveSibling(MEDIA_SEGMENT).getParent());

      newEntries.release();

      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
      assertThat(foreignFile).hasBinaryContent("media".getBytes());
      assertThat(foreignFile.resolveSibling("720p")).doesNotExist();
    }
  }

  // The deletion has already seen a folder there when the link takes its place.
  @Test
  @DisplayName(
      "Should keep a media file when a soft link to its folder takes a variant folder's place just"
          + " before the deletion opens it")
  void shouldKeepAMediaFileWhenASoftLinkTakesAVariantFoldersPlaceJustBeforeTheDeletionOpensIt()
      throws Exception {
    var library = Files.createDirectory(volume.getPath("/library"));
    var mediaFile = Files.write(library.resolve("segment0.m4s"), "media".getBytes());
    storeMediaSegment();
    folderOpens.hold(path -> path.endsWith("720p"));
    try (var deletion = BoundedTask.start(() -> store.deleteSegmentsOf(reg(sessionId)))) {
      folderOpens.awaitReached();
      var variantFolder = StreamSessionFolders.onlyIn(segmentFolder).resolve("720p");
      Files.move(variantFolder, volume.getPath("/replaced"));
      Files.createSymbolicLink(variantFolder, library);

      folderOpens.release();
      deletion.await(BOUND);
    }

    assertThat(mediaFile).hasBinaryContent("media".getBytes());
  }

  @Test
  @DisplayName(
      "Should keep a media file when a soft link to its folder takes a variant folder's place in an"
          + " ended stream session's folder")
  void shouldKeepAMediaFileWhenASoftLinkToItsFolderTakesAVariantFoldersPlaceInAnEndedFolder()
      throws Exception {
    var library = Files.createDirectory(volume.getPath("/library"));
    var mediaFile = Files.write(library.resolve("segment0.m4s"), "media".getBytes());
    newEntries.hold(path -> path.endsWith("720p"));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      newEntries.awaitReached();
      var endedFolder = StreamSessionFolders.onlyIn(segmentFolder);
      deleteSegmentsWithinTheBound();
      Files.createDirectory(endedFolder);
      Files.createSymbolicLink(endedFolder.resolve("720p"), library);

      newEntries.release();

      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
      assertThat(endedFolder.resolve("720p")).isSymbolicLink();
    }

    assertThat(mediaFile).hasBinaryContent("media".getBytes());
  }

  @Test
  @DisplayName(
      "Should show the restarted stream session no earlier segment when the deletion could not"
          + " remove it")
  void shouldShowTheRestartedSessionNoEarlierSegmentWhenTheDeletionCouldNotRemoveIt() {
    storeMediaSegment();
    var endedFolder = StreamSessionFolders.onlyIn(segmentFolder);

    restartKeepingTheFileOf("segment0.m4s");

    assertThat(endedFolder.resolve(MEDIA_SEGMENT)).exists();
    assertThat(store.segmentExists(restarted, MEDIA_SEGMENT)).isFalse();
    assertThat(store.openSegment(restarted, MEDIA_SEGMENT)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should open no earlier segment and close its file when the stream session restarts before"
          + " the file opens")
  void shouldOpenNoEarlierSegmentAndCloseItsFileWhenTheStreamSessionRestartsBeforeTheFileOpens()
      throws Exception {
    storeMediaSegment();
    reads.hold(path -> path.endsWith(MEDIA_SEGMENT));
    try (var read = BoundedTask.start(() -> store.openSegment(reg(sessionId), MEDIA_SEGMENT))) {
      reads.awaitReached();
      restartKeepingTheFileOf("segment0.m4s");

      reads.release();

      assertThat(read.await(BOUND)).isEmpty();
    }

    assertThat(openedSegments).hasSize(1).noneMatch(FileChannel::isOpen);
  }

  @Test
  @DisplayName(
      "Should report no earlier segment when the stream session restarts before the file is looked"
          + " up")
  void shouldReportNoEarlierSegmentWhenTheStreamSessionRestartsBeforeTheFileIsLookedUp()
      throws Exception {
    storeMediaSegment();
    reads.hold(path -> path.endsWith(MEDIA_SEGMENT));
    try (var read = BoundedTask.start(() -> store.segmentExists(reg(sessionId), MEDIA_SEGMENT))) {
      reads.awaitReached();
      restartKeepingTheFileOf("segment0.m4s");

      reads.release();

      assertThat(read.await(BOUND)).isFalse();
    }
  }

  // The deletion removes the published initialization segment, so the late upload compares its
  // bytes with none. They would not fit the media that the player has buffered (ADR 0037).
  @Test
  @DisplayName(
      "Should never read a different initialization segment when its upload loses to the deletion")
  void shouldNeverReadADifferentInitializationSegmentWhenItsUploadLosesToTheDeletion()
      throws Exception {
    store.storeSegment(reg(sessionId), INITIALIZATION_SEGMENT, EARLIER);
    reads.hold(2, path -> path.endsWith(INITIALIZATION_SEGMENT));
    try (var read =
            BoundedTask.start(() -> store.openSegment(reg(sessionId), INITIALIZATION_SEGMENT));
        var lookup =
            BoundedTask.start(() -> store.segmentExists(reg(sessionId), INITIALIZATION_SEGMENT))) {
      reads.awaitReached();
      newEntries.hold(path -> segmentFolder.equals(path.getParent()));
      try (var late = BoundedTask.start(this::storeDifferentInitializationSegment)) {
        letTheUploadMoveItsFileAfter(() -> store.deleteSegmentsOf(reg(sessionId)));

        reads.release();

        assertThat(read.await(BOUND)).isEmpty();
        assertThat(lookup.await(BOUND)).isFalse();
        deletes.release();
        assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
      }
    }
  }

  @Test
  @DisplayName(
      "Should never deliver a different initialization segment when its upload loses to the"
          + " cleanup")
  void shouldNeverDeliverADifferentInitializationSegmentWhenItsUploadLosesToTheCleanup()
      throws Exception {
    var server = serverWithTheStreamSession();
    store.storeSegment(reg(sessionId), INITIALIZATION_SEGMENT, EARLIER);
    reads.hold(path -> path.endsWith(INITIALIZATION_SEGMENT));
    try (var request = BoundedTask.start(server::deliverInitializationSegment)) {
      reads.awaitReached();
      newEntries.hold(path -> segmentFolder.equals(path.getParent()));
      try (var late = BoundedTask.start(this::storeDifferentInitializationSegment)) {
        letTheUploadMoveItsFileAfter(() -> server.streaming().endStreamSession(reg(sessionId)));

        assertThat(server.deliverInitializationSegment())
            .isInstanceOf(SegmentDelivery.SessionEnded.class);
        reads.release();

        assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.SessionEnded.class);
        deletes.release();
        assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
      }
    }
  }

  // The late upload finds the name taken, so it moves no file there.
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"segment0.m4s", "init.mp4"})
  @DisplayName(
      "Should keep another program's file under a segment's name when a late upload of that segment"
          + " ends")
  void shouldKeepAnotherProgramsFileUnderASegmentsNameWhenALateUploadOfThatSegmentEnds(
      String fileName) throws Exception {
    store.storeSegment(reg(sessionId), NEXT_MEDIA_SEGMENT, EARLIER);
    var variantFolder = StreamSessionFolders.onlyIn(segmentFolder).resolve("720p");
    var foreignFile = Files.write(variantFolder.resolve(fileName), "media".getBytes());
    newEntries.hold(path -> path.endsWith("720p"));
    try (var late =
        BoundedTask.start(() -> store.storeSegment(reg(sessionId), "720p/" + fileName, EARLIER))) {
      newEntries.awaitReached();
      undeletable.set(fileName);
      deleteSegmentsWithinTheBound();
      undeletable.set(null);

      newEntries.release();

      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(foreignFile).hasBinaryContent("media".getBytes());
  }

  private SegmentPublication storeMediaSegment() {
    return storeMediaSegmentOf(sessionId);
  }

  private SegmentPublication storeMediaSegmentOf(UUID id) {
    return store.storeSegment(reg(id), MEDIA_SEGMENT, EARLIER);
  }

  private SegmentPublication storeDifferentInitializationSegment() {
    return store.storeSegment(reg(sessionId), INITIALIZATION_SEGMENT, DIFFERENT);
  }

  // The upload found the stream session running and stops before its first folder. It then stops
  // again before it takes its moved file away.
  private void letTheUploadMoveItsFileAfter(BoundedTask.Action end) throws Exception {
    newEntries.awaitReached();
    BoundedTask.runWithin(BOUND, end);
    deletes.hold(path -> path.endsWith(INITIALIZATION_SEGMENT));
    newEntries.release();
    deletes.awaitReached();
  }

  private PreparedSegment prepared(String segmentName) {
    var prepared = store.prepareSegment(reg(sessionId), segmentName);
    prepared.append(ByteBuffer.wrap(EARLIER));
    return prepared;
  }

  private void deleteSegmentsWithinTheBound() throws Exception {
    BoundedTask.runWithin(BOUND, () -> store.deleteSegmentsOf(reg(sessionId)));
  }

  private void restartKeepingTheFileOf(String fileName) {
    undeletable.set(fileName);
    store.deleteSegmentsOf(reg(sessionId));
    store.acceptSegmentsOf(restarted);
    assertThat(store.storeSegment(restarted, NEXT_MEDIA_SEGMENT, LATER))
        .isEqualTo(SegmentPublication.PUBLISHED);
  }

  private void deleteSegmentsLeavingTheFolderOf(String segmentName) throws Exception {
    var endedFolder = StreamSessionFolders.onlyIn(segmentFolder);
    deleteSegmentsWithinTheBound();
    Files.createDirectories(endedFolder.resolve(segmentName).getParent());
  }

  private void beforeNewEntry(Path path) {
    attemptedEntries.add(path);
    newEntries.reach(path);
  }

  private void beforeDelete(Path path) throws IOException {
    deletes.reach(path);
    if (path.getFileName().toString().equals(undeletable.get())) {
      throw new AccessDeniedException(path.toString());
    }
  }

  private Server serverWithTheStreamSession() {
    var workers = new FakeTranscodeExecutor();
    var properties = StreamingProperties.builder().build();
    var registry = new InMemoryStreamSessionRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(registry)
            .build();
    var streaming =
        streamSessionServiceBuilder()
            .connectedWorkers(workers)
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .build();
    var session = defaultLadderSessionBuilder().registration(reg(sessionId)).build();
    assertThat(streaming.startAgain(session)).isTrue();
    return new Server(streaming, rig.coordinator(), session.getRegistration());
  }

  private record Server(
      StreamSessionService streaming,
      SegmentDeliveryCoordinator coordinator,
      StreamSessionRegistration registration) {

    private SegmentDelivery deliverInitializationSegment() {
      return coordinator.deliver(registration, "720p", INITIALIZATION_SEGMENT);
    }
  }

  /** Holds the next threads that reach a chosen path until the test releases them. */
  private static final class Hold {

    private final AtomicInteger remaining = new AtomicInteger();
    private final CountDownLatch released = new CountDownLatch(1);
    private volatile Predicate<Path> held = _ -> false;
    private volatile CountDownLatch reached = new CountDownLatch(0);

    void hold(Predicate<Path> paths) {
      hold(1, paths);
    }

    void hold(int threads, Predicate<Path> paths) {
      reached = new CountDownLatch(threads);
      remaining.set(threads);
      held = paths;
    }

    void awaitReached() throws InterruptedException {
      assertThat(reached.await(BOUND.toSeconds(), TimeUnit.SECONDS))
          .as("every held thread reached its path")
          .isTrue();
    }

    void release() {
      released.countDown();
    }

    private void reach(Path path) {
      if (!held.test(path) || remaining.getAndDecrement() <= 0) {
        return;
      }

      reached.countDown();
      try {
        released.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
