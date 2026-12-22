package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.services.streaming.SegmentStore.PreparedSegment;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.UUID;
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
  private static final byte[] EARLIER = "moof mdat of the ended stream session".getBytes();
  private static final byte[] LATER = "moof mdat after the restart".getBytes();

  @TempDir Path segmentFolder;

  private final UUID sessionId = UUID.randomUUID();

  private static Stream<Named<Function<Path, SegmentStore>>> stores() {
    return Stream.of(
        Named.of("the store on disk", LocalSegmentStore::new),
        Named.of("the fake", _ -> new FakeSegmentStore()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  @DisplayName(
      "Should store nothing when a segment prepared before its stream session's deletion is"
          + " published after it")
  void shouldStoreNothingWhenASegmentPreparedBeforeItsSessionsDeletionIsPublishedAfterIt(
      Function<Path, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder);
    try (var late = prepared(store, EARLIER)) {
      store.deleteSession(sessionId);

      assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    }

    assertThat(store.segmentExists(sessionId, MEDIA_SEGMENT)).isFalse();
    assertThat(store.openSegment(sessionId, MEDIA_SEGMENT)).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  @DisplayName(
      "Should store only the restarted stream session's segment when an upload from before the"
          + " restart is published first")
  void shouldStoreOnlyTheRestartedSessionsSegmentWhenAnUploadFromBeforeItIsPublishedFirst(
      Function<Path, SegmentStore> newStore) {
    var store = newStore.apply(segmentFolder);
    try (var late = prepared(store, EARLIER)) {
      store.deleteSession(sessionId);
      try (var current = prepared(store, LATER)) {
        assertThat(late.publish()).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
        assertThat(store.segmentExists(sessionId, MEDIA_SEGMENT)).isFalse();

        assertThat(current.publish()).isEqualTo(SegmentPublication.PUBLISHED);
      }
    }

    assertThat(StoredSegments.bytes(store, sessionId, MEDIA_SEGMENT)).isEqualTo(LATER);
  }

  private PreparedSegment prepared(SegmentStore store, byte[] data) {
    var prepared = store.prepareSegment(sessionId, MEDIA_SEGMENT);
    prepared.append(ByteBuffer.wrap(data));
    return prepared;
  }
}
