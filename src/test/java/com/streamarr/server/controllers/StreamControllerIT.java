package com.streamarr.server.controllers;

import static com.streamarr.server.support.StreamPaths.STREAM_SESSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.handler;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.library.StreamingSessionCleanupListener;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.support.AuthTestSupport;
import jakarta.servlet.http.Cookie;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;

@Tag("IntegrationTest")
@DisplayName("Stream Controller Integration Tests")
class StreamControllerIT extends AbstractIntegrationTest {

  private static final FakeRuntimeStreamSessionRegistry REGISTRY =
      new FakeRuntimeStreamSessionRegistry();
  private static final FakeStreamingService STUB_SERVICE = new FakeStreamingService(REGISTRY);
  private static final FakeSegmentStore FAKE_SEGMENT_STORE = new FakeSegmentStore();
  private static final FakeTranscodeExecutor FAKE_EXECUTOR = new FakeTranscodeExecutor();

  @Autowired private MockMvc mockMvc;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private StreamingSessionCleanupListener streamingSessionCleanupListener;

  private AuthTestSupport.TestIdentity identity;

  @BeforeEach
  void seedIdentity() {
    identity = authTestSupport.createIdentity();
  }

  @AfterEach
  void deleteIdentity() {
    authTestSupport.deleteIdentity(identity);
  }

  private String playbackToken(UUID streamSessionId) {
    return authTestSupport.playbackBearer(identity, streamSessionId);
  }

  @TestBean StreamingService streamingService;
  @TestBean RuntimeStreamSessionRegistry streamSessionRegistry;
  @TestBean SegmentStore segmentStore;
  @TestBean TranscodeExecutor transcodeExecutor;

  static StreamingService streamingService() {
    return STUB_SERVICE;
  }

  static RuntimeStreamSessionRegistry streamSessionRegistry() {
    return REGISTRY;
  }

  static SegmentStore segmentStore() {
    return FAKE_SEGMENT_STORE;
  }

  static TranscodeExecutor transcodeExecutor() {
    return FAKE_EXECUTOR;
  }

  @Test
  @DisplayName("Should return multivariant playlist with correct content type when session exists")
  void shouldReturnMultivariantPlaylistWithCorrectContentTypeWhenSessionExists() throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    STUB_SERVICE.addSession(session);

    var result =
        mockMvc
            .perform(
                get(STREAM_SESSION + "/multivariant.m3u8", session.getStreamSessionId())
                    .param("t", playbackToken(session.getStreamSessionId())))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("application/vnd.apple.mpegurl");
    assertThat(result.getResponse().getContentAsString()).contains("#EXTM3U");
  }

  @Test
  @DisplayName("Should return 404 for the retired master playlist alias when requested over HTTP")
  void shouldReturn404ForTheRetiredMasterPlaylistAliasWhenRequestedOverHttp() throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    STUB_SERVICE.addSession(session);

    // The pre-release master.m3u8 alias was removed deliberately: sessions are in-memory and
    // playback tokens minutes-lived, so no minted URL can outlive a deploy — nothing to alias for.
    mockMvc
        .perform(
            get(STREAM_SESSION + "/master.m3u8", session.getStreamSessionId())
                .param("t", playbackToken(session.getStreamSessionId())))
        .andExpect(status().isNotFound());
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"multivariant.m3u8", "stream.m3u8", "init.mp4", "segment0.m4s"})
  @DisplayName("Should return 404 without starting a job when an HLS request names direct play")
  void shouldReturn404WithoutStartingJobWhenHlsRequestNamesDirectPlay(String resource)
      throws Exception {
    var session = StreamSessionFixture.directPlaySessionBuilder().build();
    STUB_SERVICE.addSession(session);

    mockMvc
        .perform(
            get(STREAM_SESSION + "/{resource}", session.getStreamSessionId(), resource)
                .param("t", playbackToken(session.getStreamSessionId())))
        .andExpect(status().isNotFound())
        .andExpect(handler().handlerType(StreamController.class));

    assertThat(FAKE_EXECUTOR.getStarted()).doesNotContain(session.getStreamSessionId());
  }

  @Test
  @DisplayName("Should return 404 when a source request names an HLS session")
  void shouldReturn404WhenSourceRequestNamesHlsSession() throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    STUB_SERVICE.addSession(session);

    mockMvc
        .perform(
            get(STREAM_SESSION + "/source.mp4", session.getStreamSessionId())
                .param("t", playbackToken(session.getStreamSessionId()))
                .header("Range", "bytes=0-9"))
        .andExpect(status().isNotFound())
        .andExpect(handler().handlerType(StreamController.class));
  }

  @Test
  @DisplayName("Should return 404 when session not found")
  void shouldReturn404WhenSessionNotFound() throws Exception {
    var missingSessionId = UUID.randomUUID();
    mockMvc
        .perform(
            get(STREAM_SESSION + "/multivariant.m3u8", missingSessionId)
                .param("t", playbackToken(missingSessionId)))
        .andExpect(status().isNotFound())
        .andExpect(handler().handlerType(StreamController.class));
  }

  @Test
  @DisplayName("Should return 404 when a segment is requested as MPEG-TS")
  void shouldReturn404WhenSegmentIsRequestedAsMpegTs() throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    STUB_SERVICE.addSession(session);
    FAKE_SEGMENT_STORE.addSegment(
        session.getRegistration(), "segment0.ts", new byte[] {0x47, 0x00, 0x11, 0x10});

    mockMvc
        .perform(
            get(STREAM_SESSION + "/segment0.ts", session.getStreamSessionId())
                .param("t", playbackToken(session.getStreamSessionId())))
        .andExpect(status().isNotFound());
  }

  @Test
  @DisplayName(
      "Should return 404 for a missing segment when the stream session ends after it granted the"
          + " request")
  void shouldReturn404ForAMissingSegmentWhenTheStreamSessionEndsAfterItGrantedTheRequest()
      throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    var sessionId = session.getStreamSessionId();
    STUB_SERVICE.addSession(session);
    STUB_SERVICE.beforeNextAccess(
        () -> REGISTRY.afterNextLookUp(() -> REGISTRY.remove(session.getRegistration())));

    mockMvc
        .perform(
            get(STREAM_SESSION + "/segment99.m4s", sessionId).param("t", playbackToken(sessionId)))
        .andExpect(status().isNotFound())
        .andExpect(handler().handlerType(StreamController.class));
  }

  @Test
  @DisplayName(
      "Should return 404 for a produced segment after its media is deleted when requested over HTTP")
  void shouldReturn404ForProducedSegmentAfterItsMediaIsDeletedWhenRequestedOverHttp()
      throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    var segmentData = new byte[] {0x47, 0x00, 0x11, 0x10};
    STUB_SERVICE.addSession(session);
    FAKE_SEGMENT_STORE.addSegment(session.getRegistration(), "segment0.m4s", segmentData);
    var token = playbackToken(session.getStreamSessionId());

    mockMvc
        .perform(
            get(STREAM_SESSION + "/segment0.m4s", session.getStreamSessionId()).param("t", token))
        .andExpect(status().isOk());

    streamingSessionCleanupListener.onLibraryRemoved(
        new LibraryRemovedEvent(UUID.randomUUID(), Set.of(session.getMediaFileId())));

    mockMvc
        .perform(
            get(STREAM_SESSION + "/segment0.m4s", session.getStreamSessionId()).param("t", token))
        .andExpect(status().isNotFound());
  }

  @Test
  @DisplayName("Should answer a stored segment's bytes and length when requested over HTTP")
  void shouldAnswerStoredSegmentsBytesAndLengthWhenRequestedOverHttp() throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    var segmentData = new byte[] {0x47, 0x00, 0x11, 0x10};
    STUB_SERVICE.addSession(session);
    FAKE_SEGMENT_STORE.addSegment(session.getRegistration(), "segment0.m4s", segmentData);

    mockMvc
        .perform(
            get(STREAM_SESSION + "/segment0.m4s", session.getStreamSessionId())
                .param("t", playbackToken(session.getStreamSessionId())))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.CONTENT_TYPE, "video/mp4"))
        .andExpect(header().longValue(HttpHeaders.CONTENT_LENGTH, 4))
        .andExpect(content().bytes(segmentData));
  }

  @Test
  @DisplayName("Should answer the requested bytes of a stored segment when a range is requested")
  void shouldAnswerRequestedBytesOfStoredSegmentWhenRangeIsRequested() throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    STUB_SERVICE.addSession(session);
    FAKE_SEGMENT_STORE.addSegment(
        session.getRegistration(), "segment0.m4s", new byte[] {0x47, 0x00, 0x11, 0x10});

    mockMvc
        .perform(
            get(STREAM_SESSION + "/segment0.m4s", session.getStreamSessionId())
                .param("t", playbackToken(session.getStreamSessionId()))
                .header(HttpHeaders.RANGE, "bytes=1-2"))
        .andExpect(status().isPartialContent())
        .andExpect(header().string(HttpHeaders.CONTENT_RANGE, "bytes 1-2/4"))
        .andExpect(content().bytes(new byte[] {0x00, 0x11}));
  }

  @Test
  @DisplayName("Should reject segment request when token missing")
  void shouldRejectSegmentRequestWhenTokenMissing() throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    STUB_SERVICE.addSession(session);

    mockMvc
        .perform(get(STREAM_SESSION + "/multivariant.m3u8", session.getStreamSessionId()))
        .andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("Should reject segment request when token blank")
  void shouldRejectSegmentRequestWhenTokenBlank() throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    STUB_SERVICE.addSession(session);

    // An empty ?t= is no credential at all — it must not reach the decoder as one.
    mockMvc
        .perform(
            get(STREAM_SESSION + "/multivariant.m3u8", session.getStreamSessionId()).param("t", ""))
        .andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("Should reject playback when token session mismatches path")
  void shouldRejectPlaybackWhenTokenSessionMismatchesPath() throws Exception {
    var sessionA = StreamSessionFixture.buildActiveSession();
    var sessionB = StreamSessionFixture.buildActiveSession();
    STUB_SERVICE.addSession(sessionA);
    STUB_SERVICE.addSession(sessionB);

    // A captured URL is worth exactly one stream session — never a different one.
    mockMvc
        .perform(
            get(STREAM_SESSION + "/multivariant.m3u8", sessionB.getStreamSessionId())
                .param("t", playbackToken(sessionA.getStreamSessionId())))
        .andExpect(status().isForbidden());
  }

  @Test
  @DisplayName("Should serve segment when access cookie expired but playback token valid")
  void shouldServeSegmentWhenAccessCookieExpiredButPlaybackTokenValid() throws Exception {
    var session = StreamSessionFixture.buildActiveSession();
    var segmentData = new byte[] {0x47, 0x00, 0x11, 0x10};
    STUB_SERVICE.addSession(session);
    FAKE_SEGMENT_STORE.addSegment(session.getRegistration(), "segment0.m4s", segmentData);

    // Browsers attach the stale Path=/ access cookie to every segment fetch; stream paths must
    // ignore headers and cookies entirely or playback dies mid-movie.
    mockMvc
        .perform(
            get(STREAM_SESSION + "/segment0.m4s", session.getStreamSessionId())
                .param("t", playbackToken(session.getStreamSessionId()))
                .cookie(
                    new Cookie("streamarr_access", authTestSupport.expiredProfileBearer(identity))))
        .andExpect(status().isOk());
  }

  @Test
  @DisplayName("Should return 400 when segment name contains parent directory traversal")
  void shouldReturn400WhenSegmentNameContainsParentDirectoryTraversal() throws Exception {
    // A valid playback token gets past the token filter so the name validation itself answers.
    var sessionId = UUID.randomUUID();
    mockMvc
        .perform(
            get(STREAM_SESSION + "/{segment}", sessionId, "..secret.m4s")
                .param("t", playbackToken(sessionId)))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("Should return 400 when segment name contains backslash")
  void shouldReturn400WhenSegmentNameContainsBackslash() throws Exception {
    mockMvc
        .perform(get(STREAM_SESSION + "/{segment}", UUID.randomUUID(), "evil\\name.m4s"))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("Should return 400 when variant label contains parent directory traversal")
  void shouldReturn400WhenVariantLabelContainsParentDirectoryTraversal() throws Exception {
    mockMvc
        .perform(get(STREAM_SESSION + "/{variant}/stream.m3u8", UUID.randomUUID(), ".."))
        .andExpect(status().isBadRequest());
  }
}
