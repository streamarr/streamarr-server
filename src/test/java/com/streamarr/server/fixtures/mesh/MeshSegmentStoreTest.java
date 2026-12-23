package com.streamarr.server.fixtures.mesh;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Mesh Segment Store Tests")
class MeshSegmentStoreTest {

  @Test
  @DisplayName(
      "Should return the initialization and first segments when later segments arrive before it")
  void shouldReturnInitializationAndFirstSegmentsWhenLaterSegmentsArriveBeforeIt()
      throws Exception {
    var store = new MeshSegmentStore();
    var sessionId = UUID.randomUUID();
    store.storeSegment(reg(sessionId), "init.mp4", "init ".getBytes(StandardCharsets.UTF_8));
    store.storeSegment(reg(sessionId), "segment1.m4s", "later".getBytes(StandardCharsets.UTF_8));
    store.storeSegment(reg(sessionId), "segment0.m4s", "first".getBytes(StandardCharsets.UTF_8));

    assertThat(store.awaitFirstDecodableMedia(reg(sessionId)))
        .isEqualTo("init first".getBytes(StandardCharsets.UTF_8));
  }

  @Test
  @DisplayName(
      "Should discard the completed segment when its stream session's segments are deleted")
  void shouldDiscardTheCompletedSegmentWhenItsSessionsSegmentsAreDeleted() throws Exception {
    var store = new MeshSegmentStore();
    var sessionId = UUID.randomUUID();
    store.storeSegment(reg(sessionId), "init.mp4", "init ".getBytes(StandardCharsets.UTF_8));
    store.storeSegment(reg(sessionId), "segment0.m4s", "old".getBytes(StandardCharsets.UTF_8));
    store.deleteSegmentsOf(reg(sessionId));
    var restarted = StreamSessionRegistration.forStartOf(sessionId);
    store.storeSegment(restarted, "init.mp4", "init ".getBytes(StandardCharsets.UTF_8));
    store.storeSegment(restarted, "segment0.m4s", "next".getBytes(StandardCharsets.UTF_8));

    assertThat(store.awaitFirstDecodableMedia(restarted))
        .isEqualTo("init next".getBytes(StandardCharsets.UTF_8));
  }
}
