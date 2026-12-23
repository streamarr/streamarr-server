package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.HlsStreamingServiceFixture.hlsStreamingServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fakes.PausingMutexFactory;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A start of a stream session stores segments from its registration until its end (ADR 0129). */
@Tag("UnitTest")
@DisplayName("Segment Storage Of A Start Tests")
class SegmentStorageOfAStartTest {

  private static final String MEDIA_SEGMENT = "segment0.m4s";
  private static final byte[] EARLIER = "moof mdat of the ended start".getBytes();
  private static final byte[] LATER = "moof mdat after the restart".getBytes();

  @TempDir Path segmentFolder;

  private final PausingMutexFactory mutexes = new PausingMutexFactory();
  private final UUID streamSessionId = UUID.randomUUID();
  private LocalSegmentStore store;
  private HlsStreamingService streaming;

  @BeforeEach
  void setUp() {
    store = new LocalSegmentStore(segmentFolder);
    var properties = StreamingProperties.builder().build();
    var registry = new FakeRuntimeStreamSessionRegistry();
    var workers = new FakeTranscodeExecutor();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(registry)
            .sessionMutex(mutexes)
            .build();
    streaming =
        hlsStreamingServiceBuilder()
            .transcodeExecutor(workers)
            .segmentStore(store)
            .properties(properties)
            .runtimeRegistry(registry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .build();
  }

  @Test
  @DisplayName(
      "Should store only the restart's segment when an upload of the ended start and one of the"
          + " restart arrive after the restart")
  void shouldStoreOnlyTheRestartsSegmentWhenUploadsOfBothStartsArriveAfterTheRestart() {
    var ended = started();
    streaming.destroySession(streamSessionId);
    var restarted = started();

    assertThat(upload(ended, EARLIER)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);
    assertThat(upload(restarted, LATER)).isEqualTo(SegmentPublication.PUBLISHED);

    assertThat(StoredSegments.bytes(store, restarted.getRegistration(), MEDIA_SEGMENT))
        .isEqualTo(LATER);
  }

  @Test
  @DisplayName(
      "Should store nothing when the stream session ended right after its start registered it")
  void shouldStoreNothingWhenTheStreamSessionEndedRightAfterItsStartRegisteredIt() {
    mutexes.afterThisThreadsNextUnlock(() -> streaming.destroySession(streamSessionId));
    var ended = started();

    assertThat(upload(ended, EARLIER)).isEqualTo(SegmentPublication.STREAM_SESSION_ENDED);

    assertThat(segmentFolder).isEmptyDirectory();
  }

  private StreamSession started() {
    var session =
        defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(streamSessionId))
            .build();
    assertThat(streaming.startAgain(session)).isTrue();
    return session;
  }

  private SegmentPublication upload(StreamSession session, byte[] data) {
    return store.storeSegment(session.getRegistration(), MEDIA_SEGMENT, data);
  }
}
