package com.streamarr.server.services.streaming.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.SegmentStore.PreparedSegment;
import com.streamarr.server.support.BoundedTask;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
  private static final String VARIANT_FOLDER = "720p";
  private static final String MEDIA_SEGMENT = "720p/segment0.m4s";
  private static final String NEXT_MEDIA_SEGMENT = "720p/segment1.m4s";
  private static final byte[] EARLIER = "moof mdat of the ended stream session".getBytes();
  private static final byte[] LATER = "moof mdat after the restart".getBytes();

  private final UUID sessionId = UUID.randomUUID();
  private final HeldEntry heldEntry = new HeldEntry();
  private FileSystem volume;
  private LocalSegmentStore store;

  @BeforeEach
  void setUp() {
    volume = Jimfs.newFileSystem(Configuration.unix());
    store =
        new LocalSegmentStore(
            ThrowingFileSystemWrapper.runningBeforeEachNewEntry(volume, heldEntry)
                .getPath("/segments"));
  }

  @AfterEach
  void tearDown() throws IOException {
    volume.close();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"segment0.m4s", MEDIA_SEGMENT, "720p/init.mp4", "audio/2/segment0.m4s"})
  @DisplayName(
      "Should leave no folder when a segment prepared before its stream session's deletion is"
          + " published after it")
  void shouldLeaveNoFolderWhenASegmentPreparedBeforeItsSessionsDeletionIsPublishedAfterIt(
      String segmentName) {
    try (var late = prepared(segmentName, EARLIER)) {
      store.deleteSession(sessionId);

      assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(sessionFolder()).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should leave no folder when a segment prepared before the store's shutdown is published"
          + " after it")
  void shouldLeaveNoFolderWhenASegmentPreparedBeforeTheStoresShutdownIsPublishedAfterIt() {
    storeMediaSegment();
    try (var late = prepared(NEXT_MEDIA_SEGMENT, EARLIER)) {
      store.shutdown();

      assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(sessionFolder()).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should store the restarted stream session's segment when an upload from before the restart"
          + " is published first")
  void shouldStoreTheRestartedSessionsSegmentWhenAnUploadFromBeforeTheRestartIsPublishedFirst() {
    try (var late = prepared(MEDIA_SEGMENT, EARLIER)) {
      store.deleteSession(sessionId);
      try (var current = prepared(MEDIA_SEGMENT, LATER)) {
        assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);

        assertThat(current.publish()).isEqualTo(SegmentPublication.PUBLISHED);
      }
    }

    assertThat(StoredSegments.bytes(store, sessionId, MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  @Test
  @DisplayName(
      "Should refuse the segment and leave no folder when its stream session is deleted while the"
          + " segment's file moves into place")
  void shouldRefuseTheSegmentAndLeaveNoFolderWhenItsSessionIsDeletedWhileItsFileMovesIntoPlace()
      throws Exception {
    heldEntry.hold(entry(MEDIA_SEGMENT));
    try (var publication = BoundedTask.start(this::storeMediaSegment)) {
      heldEntry.awaitHeld();
      try (var deletion = BoundedTask.start(() -> store.deleteSession(sessionId))) {
        await().atMost(BOUND).until(() -> deletion.isDone() || deletion.isWaiting());
        heldEntry.release();
        deletion.await(BOUND);
      }

      assertThat(publication.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(sessionFolder()).doesNotExist();
  }

  // A server shutdown ends within a fixed budget, so a stuck disk must not hold up the end of a
  // stream session at this point (ADR 0072).
  @Test
  @DisplayName(
      "Should delete the stream session's folder within a bound when the move of a segment's file"
          + " never ends")
  void shouldDeleteTheSessionsFolderWithinABoundWhenTheMoveOfASegmentsFileNeverEnds()
      throws Exception {
    heldEntry.hold(entry(MEDIA_SEGMENT));
    try (var publication = BoundedTask.start(this::storeMediaSegment)) {
      heldEntry.awaitHeld();

      deleteSessionWithinItsBound();

      assertThat(publication.isDone()).isFalse();
      assertThat(sessionFolder()).doesNotExist();
    }
  }

  @Test
  @DisplayName(
      "Should keep only the restarted stream session's segment when an earlier upload's file moves"
          + " after the restart")
  void shouldKeepOnlyTheRestartedSessionsSegmentWhenAnEarlierUploadsFileMovesAfterTheRestart()
      throws Exception {
    heldEntry.hold(entry(MEDIA_SEGMENT));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      heldEntry.awaitHeld();
      deleteSessionWithinItsBound();
      store.storeSegment(sessionId, NEXT_MEDIA_SEGMENT, LATER);

      heldEntry.release();

      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(store.segmentExists(sessionId, MEDIA_SEGMENT)).isFalse();
    assertThat(StoredSegments.bytes(store, sessionId, NEXT_MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  @Test
  @DisplayName(
      "Should store the restarted stream session's segment when the move of an earlier upload of"
          + " the same segment ends after the restart")
  void shouldStoreTheRestartedSessionsSegmentWhenTheMoveOfAnEarlierUploadOfItEndsAfterTheRestart()
      throws Exception {
    heldEntry.hold(entry(MEDIA_SEGMENT));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      heldEntry.awaitHeld();
      deleteSessionWithinItsBound();
      try (var current =
          BoundedTask.start(() -> store.storeSegment(sessionId, MEDIA_SEGMENT, LATER))) {
        await()
            .atMost(BOUND)
            .until(() -> Files.exists(entry(VARIANT_FOLDER)) && current.isWaiting());

        heldEntry.release();

        assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
        assertThat(current.await(BOUND)).isEqualTo(SegmentPublication.PUBLISHED);
      }
    }

    assertThat(StoredSegments.bytes(store, sessionId, MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  @Test
  @DisplayName(
      "Should keep the restarted stream session's segment when an earlier upload finds it already"
          + " stored")
  void shouldKeepTheRestartedSessionsSegmentWhenAnEarlierUploadFindsItAlreadyStored()
      throws Exception {
    store.storeSegment(sessionId, NEXT_MEDIA_SEGMENT, EARLIER);
    heldEntry.hold(entry(VARIANT_FOLDER));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      heldEntry.awaitHeld();
      deleteSessionWithinItsBound();
      store.storeSegment(sessionId, MEDIA_SEGMENT, LATER);

      heldEntry.release();

      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(StoredSegments.bytes(store, sessionId, MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  // The deletion cannot remove a folder that a file moves into meanwhile, so it leaves the folder.
  @Test
  @DisplayName(
      "Should leave no folder when a segment's file moves into a folder that its stream session's"
          + " deletion left")
  void shouldLeaveNoFolderWhenASegmentsFileMovesIntoAFolderThatItsSessionsDeletionLeft()
      throws Exception {
    heldEntry.hold(entry(MEDIA_SEGMENT));
    try (var late = BoundedTask.start(this::storeMediaSegment)) {
      heldEntry.awaitHeld();
      deleteSessionWithinItsBound();
      Files.createDirectories(entry(VARIANT_FOLDER));

      heldEntry.release();

      assertThat(late.await(BOUND)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(sessionFolder()).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should store another segment of the stream session when the move of one segment's file has"
          + " not ended")
  void shouldStoreAnotherSegmentOfTheSessionWhenTheMoveOfOneSegmentsFileHasNotEnded()
      throws Exception {
    heldEntry.hold(entry(MEDIA_SEGMENT));
    try (var publication = BoundedTask.start(this::storeMediaSegment)) {
      heldEntry.awaitHeld();

      BoundedTask.runWithin(BOUND, () -> store.storeSegment(sessionId, NEXT_MEDIA_SEGMENT, LATER));

      assertThat(publication.isDone()).isFalse();
      assertThat(StoredSegments.bytes(store, sessionId, NEXT_MEDIA_SEGMENT)).isEqualTo(LATER);
    }
  }

  private SegmentPublication storeMediaSegment() {
    return store.storeSegment(sessionId, MEDIA_SEGMENT, EARLIER);
  }

  private PreparedSegment prepared(String segmentName, byte[] data) {
    var prepared = store.prepareSegment(sessionId, segmentName);
    prepared.append(ByteBuffer.wrap(data));
    return prepared;
  }

  private void deleteSessionWithinItsBound() throws Exception {
    BoundedTask.runWithin(BOUND, () -> store.deleteSession(sessionId));
  }

  private Path sessionFolder() {
    return volume.getPath("/segments", sessionId.toString());
  }

  private Path entry(String name) {
    return sessionFolder().resolve(name);
  }

  /** Holds the next upload that creates one entry of the folder until the test releases it. */
  private static final class HeldEntry implements Consumer<Path> {

    private final AtomicReference<Path> next = new AtomicReference<>();
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    void hold(Path entry) {
      next.set(entry);
    }

    void awaitHeld() throws InterruptedException {
      assertThat(held.await(BOUND.toSeconds(), TimeUnit.SECONDS))
          .as("an upload is about to create the held entry")
          .isTrue();
    }

    void release() {
      released.countDown();
    }

    @Override
    public void accept(Path entry) {
      if (!entry.equals(next.get())) {
        return;
      }

      next.set(null);

      held.countDown();
      try {
        released.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
