package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper.Hooks;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.services.streaming.SegmentStore.PreparedSegment;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** What every segment store promises about an upload that outlives its stream session. */
@Tag("UnitTest")
@DisplayName("Segment Store Contract Tests")
class SegmentStoreContractTest {

  private static final String MEDIA_SEGMENT = "720p/segment0.m4s";
  private static final String NEXT_MEDIA_SEGMENT = "720p/segment1.m4s";
  private static final byte[] EARLIER = "moof mdat of the ended stream session".getBytes();
  private static final byte[] LATER = "moof mdat after the restart".getBytes();

  @TempDir Path segmentFolder;

  private final UUID sessionId = UUID.randomUUID();
  private final StreamSessionRegistration restarted =
      StreamSessionRegistration.forStartOf(sessionId);
  private final AtomicReference<Runnable> interruption = new AtomicReference<>();
  private final AtomicReference<SegmentPublication> latePublication = new AtomicReference<>();

  private static Stream<Named<Function<Path, SegmentStore>>> stores() {
    return Stream.of(
        Named.of("the store on disk", LocalSegmentStore::new),
        Named.of("the fake", _ -> new FakeSegmentStore()));
  }

  // Each store runs the callback in its next read and in its first preparation, after it found the
  // stream session and before it uses a segment.
  private static Stream<Named<BiFunction<Path, Runnable, SegmentStore>>> interruptedStores() {
    return Stream.of(
        Named.of("the store on disk", SegmentStoreContractTest::interruptedStoreOnDisk),
        Named.of("the fake", (_, interrupt) -> interruptedFake(interrupt)));
  }

  private static SegmentStore interruptedStoreOnDisk(Path segmentFolder, Runnable interrupt) {
    var hooks =
        Hooks.builder()
            .beforeFileOpens(_ -> interrupt.run())
            .beforeAccessCheck(_ -> interrupt.run())
            .build();
    var volume = ThrowingFileSystemWrapper.withHooks(segmentFolder.getFileSystem(), hooks);
    return new LocalSegmentStore(volume.getPath(segmentFolder.toString()));
  }

  private static SegmentStore interruptedFake(Runnable interrupt) {
    var fake = new FakeSegmentStore();
    fake.duringNextRead(interrupt);
    fake.duringNextPreparation(interrupt);
    return fake;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  @DisplayName(
      "Should store nothing when a segment prepared before the deletion of its stream session's"
          + " segments is published after it")
  void shouldStoreNothingWhenASegmentPreparedBeforeTheDeletionIsPublishedAfterIt(
      Function<Path, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder);
    store.acceptSegmentsOf(reg(sessionId));
    try (var late = prepared(store, EARLIER)) {
      store.deleteSegmentsOf(reg(sessionId));

      assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(store.segmentExists(reg(sessionId), MEDIA_SEGMENT)).isFalse();
    assertThat(store.openSegment(reg(sessionId), MEDIA_SEGMENT)).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  @DisplayName(
      "Should store only the restarted stream session's segment when an upload from before the"
          + " restart is published first")
  void shouldStoreOnlyTheRestartedSessionsSegmentWhenAnUploadFromBeforeItIsPublishedFirst(
      Function<Path, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder);
    store.acceptSegmentsOf(reg(sessionId));
    try (var late = prepared(store, EARLIER)) {
      store.deleteSegmentsOf(reg(sessionId));
      store.acceptSegmentsOf(restarted);
      try (var current = prepared(store, restarted, LATER)) {
        assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
        assertThat(store.segmentExists(restarted, MEDIA_SEGMENT)).isFalse();

        assertThat(current.publish()).isEqualTo(SegmentPublication.PUBLISHED);
      }
    }

    assertThat(StoredSegments.bytes(store, restarted, MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("interruptedStores")
  @DisplayName(
      "Should open nothing when the stream session restarts and an earlier upload is refused"
          + " during the read")
  void shouldOpenNothingWhenTheStreamSessionRestartsAndAnEarlierUploadIsRefusedDuringTheRead(
      BiFunction<Path, Runnable, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder, this::interruptOnce);
    store.acceptSegmentsOf(reg(sessionId));
    try (var late = prepared(store, EARLIER)) {
      interruption.set(() -> restartThenPublish(store, late));

      assertThat(store.openSegment(reg(sessionId), MEDIA_SEGMENT)).isEmpty();
    }

    assertThat(latePublication).hasValue(SegmentPublication.STREAM_SESSION_ENDED);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("interruptedStores")
  @DisplayName(
      "Should report no segment when the stream session restarts and an earlier upload is refused"
          + " during the lookup")
  void shouldReportNoSegmentWhenTheStreamSessionRestartsAndAnEarlierUploadIsRefusedDuringTheLookup(
      BiFunction<Path, Runnable, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder, this::interruptOnce);
    store.acceptSegmentsOf(reg(sessionId));
    try (var late = prepared(store, EARLIER)) {
      interruption.set(() -> restartThenPublish(store, late));

      assertThat(store.segmentExists(reg(sessionId), MEDIA_SEGMENT)).isFalse();
    }

    assertThat(latePublication).hasValue(SegmentPublication.STREAM_SESSION_ENDED);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  @DisplayName(
      "Should store nothing when a segment is prepared after the deletion of its stream session's"
          + " segments")
  void shouldStoreNothingWhenASegmentIsPreparedAfterTheDeletion(
      Function<Path, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder);
    store.acceptSegmentsOf(reg(sessionId));
    store.deleteSegmentsOf(reg(sessionId));

    assertThat(store.storeSegment(reg(sessionId), MEDIA_SEGMENT, EARLIER))
        .isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);

    assertThat(store.segmentExists(reg(sessionId), MEDIA_SEGMENT)).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("interruptedStores")
  @DisplayName(
      "Should store nothing when the deletion of the stream session's segments runs while a segment"
          + " is prepared")
  void shouldStoreNothingWhenTheDeletionRunsWhileASegmentIsPrepared(
      BiFunction<Path, Runnable, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder, this::interruptOnce);
    store.acceptSegmentsOf(reg(sessionId));
    interruption.set(() -> store.deleteSegmentsOf(reg(sessionId)));

    try (var late = prepared(store, EARLIER)) {
      assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(store.segmentExists(reg(sessionId), MEDIA_SEGMENT)).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  @DisplayName(
      "Should find no segment for the earlier start when only the restarted stream session stored"
          + " one under the name")
  void shouldFindNoSegmentForTheEarlierStartWhenOnlyTheRestartStoredOneUnderTheName(
      Function<Path, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder);
    store.acceptSegmentsOf(reg(sessionId));
    store.acceptSegmentsOf(restarted);
    store.storeSegment(restarted, MEDIA_SEGMENT, LATER);

    assertThat(store.segmentExists(reg(sessionId), MEDIA_SEGMENT)).isFalse();
    assertThat(store.openSegment(reg(sessionId), MEDIA_SEGMENT)).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  @DisplayName(
      "Should keep the restarted stream session's segment when the segments of the start before it"
          + " are deleted after the restart")
  void shouldKeepTheRestartsSegmentWhenTheSegmentsOfTheStartBeforeItAreDeletedAfterTheRestart(
      Function<Path, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder);
    store.acceptSegmentsOf(reg(sessionId));
    store.storeSegment(reg(sessionId), MEDIA_SEGMENT, EARLIER);
    store.acceptSegmentsOf(restarted);
    store.storeSegment(restarted, MEDIA_SEGMENT, LATER);

    store.deleteSegmentsOf(reg(sessionId));

    assertThat(store.openSegment(reg(sessionId), MEDIA_SEGMENT)).isEmpty();
    assertThat(StoredSegments.bytes(store, restarted, MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  private void interruptOnce() {
    Optional.ofNullable(interruption.getAndSet(null)).ifPresent(Runnable::run);
  }

  private void restartThenPublish(SegmentStore store, PreparedSegment late) {
    store.deleteSegmentsOf(reg(sessionId));
    store.acceptSegmentsOf(restarted);
    store.storeSegment(restarted, NEXT_MEDIA_SEGMENT, LATER);
    latePublication.set(late.publish());
  }

  private PreparedSegment prepared(SegmentStore store, byte[] data) {
    return prepared(store, reg(sessionId), data);
  }

  private static PreparedSegment prepared(
      SegmentStore store, StreamSessionRegistration registration, byte[] data) {
    var prepared = store.prepareSegment(registration, MEDIA_SEGMENT);
    prepared.append(ByteBuffer.wrap(data));
    return prepared;
  }
}
