package com.streamarr.server.controllers;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.defaultIdentityBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultVariantBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static com.streamarr.server.fixtures.StreamSessionFixture.withActiveVariantHandles;
import static com.streamarr.server.support.HlsPlaylistLines.streamUrlQuery;
import static com.streamarr.server.support.StreamPaths.STREAM_SESSION;
import static com.streamarr.server.support.StreamPaths.resourceOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.handler;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.PgsDocument;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleFont;
import com.streamarr.server.domain.subtitle.SubtitleFontFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleFontOutcome;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.StreamSessionStartsLaterException;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeStreamingService;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.JobAttemptCompletionFixture;
import com.streamarr.server.fixtures.StreamSessionFolders;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.RemoteTranscodeProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.FileBackedStoredSegment;
import com.streamarr.server.services.streaming.MissingStreamSessions;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.directplay.DirectPlayMetrics;
import com.streamarr.server.services.streaming.directplay.DirectPlaySourceService;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.subtitle.SubtitleLayerFiles;
import com.streamarr.server.services.streaming.subtitle.SubtitleSegments;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import org.apache.catalina.Globals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@Tag("UnitTest")
@DisplayName("Stream Controller Tests")
class StreamControllerTest {

  private static final UUID SESSION_ID = UUID.randomUUID();
  // Tells a 404 that the controller answers from one for a path that matches no route.
  private static final ResultMatcher ANSWERED_BY_THE_CONTROLLER =
      handler().handlerType(StreamController.class);
  private static final String VALIDATED_TOKEN = "validated-context-token";
  private static final String SPOOFED_PARAM = "spoofed<script>-param";
  // Bytes outside ASCII cannot match a multipart answer's part headers.
  private static final byte[] SEGMENT_BYTES = {(byte) 0xA1, (byte) 0xB2, (byte) 0xC3, (byte) 0xD4};
  private static final int ASS_TRACK = 0;
  private static final int SUBRIP_TRACK = 1;
  private static final int PGS_TRACK = 3;
  private static final int PGS_TRACK_POSITION = 4;
  private static final int FONT_STREAM = 7;
  // CRLF line ends and text outside ASCII, which an original document must keep as written.
  private static final String ASS_DOCUMENT = "[Script Info]\r\nTitle: Café at Noon\r\n";
  private static final String SUBRIP_DOCUMENT =
      "1\n00:00:01,000 --> 00:00:02,000\nBonjour à tous\n";
  // A SUP document's magic, then bytes that are not UTF-8, which a text read would change.
  private static final byte[] SUP_BYTES = {0x50, 0x47, 0x00, 0x00, (byte) 0x8C, (byte) 0xA0, 0x16};
  // Bytes that are not UTF-8, which a text read would change.
  private static final byte[] FONT_BYTES = {0x4F, 0x54, 0x54, 0x4F, (byte) 0xFF, (byte) 0xFE, 0x00};

  private MockMvc mockMvc;
  private final AtomicReference<UUID> boundStreamSession = new AtomicReference<>(SESSION_ID);
  private FakeStreamingService streamingService;
  private FakeSegmentStore segmentStore;
  private FakeRuntimeStreamSessionRegistry runtimeRegistry;
  private FakeTranscodeExecutor transcodeExecutor;
  private StreamingProperties properties;
  private HlsPlaylistService playlistService;
  private StreamController controller;
  private SimpleMeterRegistry meterRegistry;
  private DirectPlayMetrics directPlayMetrics;
  // Every stream session is present unless a test makes the restart start it later.
  private volatile boolean restartsLater;
  // Starts nothing, as for signed decisions that do not verify, unless a test sets it.
  private Runnable restart = () -> {};
  private final MissingStreamSessions missingStreamSessions =
      (streamSessionId, _, _) -> {
        if (restartsLater) {
          throw new StreamSessionStartsLaterException();
        }

        if (streamingService.findSession(streamSessionId).isEmpty()) {
          restart.run();
        }

        return streamingService.findSession(streamSessionId).isPresent();
      };
  private StreamingRig rig;

  @TempDir private Path mediaRoot;
  @TempDir private Path subtitleRoot;
  private final FakeServerSettingsRepository serverSettings = new FakeServerSettingsRepository();
  private RememberingDocumentStore layerFileStore;

  @BeforeEach
  void setUp() {
    runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    streamingService = new FakeStreamingService(runtimeRegistry);
    segmentStore = new FakeSegmentStore();
    transcodeExecutor = new FakeTranscodeExecutor();
    properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(6))
            .sessionTimeout(Duration.ofSeconds(60))
            .producerStallThreshold(Duration.ofMillis(200))
            .build();
    playlistService = new HlsPlaylistService(properties, UploadBudgetFixture.OFF);
    boundStreamSession.set(SESSION_ID);
    meterRegistry = new SimpleMeterRegistry();
    directPlayMetrics = new DirectPlayMetrics(meterRegistry);
    layerFileStore =
        new RememberingDocumentStore(
            new SubtitleProperties(subtitleRoot.toString(), Duration.ofHours(1)), serverSettings);
    rig = rigOver(segmentStore);
    controller =
        new StreamController(
            streamingService,
            playlistService,
            rig.coordinator(),
            new FakeAuthorizationService(this::boundIdentity, VALIDATED_TOKEN),
            directPlaySources(),
            directPlayMetrics,
            subtitleSegments(),
            new SubtitleLayerFiles(layerFileStore),
            missingStreamSessions);
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
  }

  private DirectPlaySourceService directPlaySources() {
    return new DirectPlaySourceService(
        new RemoteTranscodeProperties(UUID.randomUUID(), mediaRoot.toString()),
        directPlayMetrics,
        rig.lifecycle());
  }

  private SubtitleSegments subtitleSegments() {
    return new SubtitleSegments(subtitleDocuments(), properties);
  }

  private SubtitleDocumentStore subtitleDocuments() {
    return new SubtitleDocumentStore(
        new SubtitleProperties(subtitleRoot.toString(), Duration.ofHours(1)), serverSettings);
  }

  private StreamingRig rigOver(SegmentStore store) {
    return StreamingRigFixture.streamingRigBuilder()
        .segmentStore(store)
        .transcodeExecutor(transcodeExecutor)
        .properties(properties)
        .runtimeRegistry(runtimeRegistry)
        .heldRequests(transcodeExecutor.heldSegmentRequests())
        .meterRegistry(meterRegistry)
        .build();
  }

  @Test
  @DisplayName("Should return multivariant playlist with correct content type when session exists")
  void shouldReturnMultivariantPlaylistWithCorrectContentTypeWhenSessionExists() throws Exception {
    streamingService.setSession(buildSession());

    var result =
        mockMvc
            .perform(
                get(STREAM_SESSION + "/multivariant.m3u8", SESSION_ID).param("t", "unit-token"))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("application/vnd.apple.mpegurl");
    assertThat(result.getResponse().getContentAsString()).contains("#EXTM3U");
    assertThat(result.getResponse().getContentAsString()).contains("#EXT-X-STREAM-INF:");
  }

  @Test
  @DisplayName(
      "Should return 404 for the retired master playlist alias when handling a playback request")
  void shouldReturn404ForTheRetiredMasterPlaylistAliasWhenHandlingPlaybackRequest()
      throws Exception {
    streamingService.setSession(buildSession());

    mockMvc
        .perform(get(STREAM_SESSION + "/master.m3u8", SESSION_ID).param("t", "unit-token"))
        .andExpect(status().isNotFound());
  }

  @ParameterizedTest
  @ValueSource(strings = {"multivariant.m3u8", "stream.m3u8"})
  @DisplayName(
      "Should embed the validated token in playlists when the request parameter is spoofed")
  void shouldEmbedValidatedTokenInPlaylistsWhenRequestParameterIsSpoofed(String path)
      throws Exception {
    streamingService.setSession(buildSession());

    var result =
        mockMvc
            .perform(get(STREAM_SESSION + "/" + path, SESSION_ID).param("t", SPOOFED_PARAM))
            .andExpect(status().isOk())
            .andReturn();

    assertPlaylistEmbedsValidatedToken(result.getResponse().getContentAsString());
  }

  @Test
  @DisplayName(
      "Should embed the validated token in variant playlists when the request parameter is spoofed")
  void shouldEmbedValidatedTokenInVariantPlaylistsWhenRequestParameterIsSpoofed() throws Exception {
    streamingService.setSession(buildAbrSession());

    var result =
        mockMvc
            .perform(
                get(STREAM_SESSION + "/{variantLabel}/stream.m3u8", SESSION_ID, "720p")
                    .param("t", SPOOFED_PARAM))
            .andExpect(status().isOk())
            .andReturn();

    assertPlaylistEmbedsValidatedToken(result.getResponse().getContentAsString());
  }

  private static void assertPlaylistEmbedsValidatedToken(String body) {
    assertThat(body).contains("&t=" + VALIDATED_TOKEN);
    assertThat(body).doesNotContain(SPOOFED_PARAM);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "multivariant.m3u8",
        "stream.m3u8",
        "segment0.m4s",
        "init.mp4",
        "720p/stream.m3u8",
        "source.mp4",
        "subtitles/0/stream.m3u8",
        "subtitles/0/segment0.vtt",
        "subtitles/0/original",
        "fonts/7",
        "audio/2/stream.m3u8",
        "audio/2/init.mp4",
        "audio/2/segment0.m4s"
      })
  @DisplayName("Should reject stream request when token is bound to another stream session")
  void shouldRejectStreamRequestWhenTokenIsBoundToAnotherStreamSession(String path) {
    streamingService.setSession(buildSession());
    boundStreamSession.set(UUID.randomUUID());

    assertThatThrownBy(() ->
            mockMvc.perform(get(STREAM_SESSION + "/" + path, SESSION_ID).param("t", "unit-token")))
        .hasCauseInstanceOf(AccessDeniedException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "multivariant.m3u8",
        "stream.m3u8",
        "segment0.m4s",
        "init.mp4",
        "720p/stream.m3u8",
        "720p/init.mp4",
        "720p/segment0.m4s",
        "subtitles/0/stream.m3u8",
        "subtitles/0/segment0.vtt",
        "subtitles/0/original",
        "fonts/7",
        "audio/2/stream.m3u8",
        "audio/2/init.mp4",
        "audio/2/segment0.m4s"
      })
  @DisplayName("Should return 404 when session not found")
  void shouldReturn404WhenSessionNotFound(String path) throws Exception {
    var missingId = UUID.randomUUID();
    boundStreamSession.set(missingId);
    mockMvc
        .perform(get(STREAM_SESSION + "/" + path, missingId).param("t", "unit-token"))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName("Should return media playlist with correct content type when session exists")
  void shouldReturnMediaPlaylistWithCorrectContentTypeWhenSessionExists() throws Exception {
    streamingService.setSession(buildSession());

    var result =
        mockMvc
            .perform(get(STREAM_SESSION + "/stream.m3u8", SESSION_ID).param("t", "unit-token"))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("application/vnd.apple.mpegurl");
    assertThat(result.getResponse().getContentAsString()).contains("#EXTM3U");
    assertThat(result.getResponse().getContentAsString()).contains("#EXT-X-TARGETDURATION:");
    assertThat(result.getResponse().getContentAsString()).contains("#EXT-X-ENDLIST");
  }

  @ParameterizedTest
  @ValueSource(strings = {"segment0.ts", "720p/segment0.ts"})
  @DisplayName("Should return 404 when a segment is requested as MPEG-TS")
  void shouldReturn404WhenSegmentIsRequestedAsMpegTs(String segmentName) throws Exception {
    streamingService.setSession(buildAbrSession());
    segmentStore.addSegment(reg(SESSION_ID), segmentName, new byte[] {0x47, 0x00, 0x11, 0x10});

    mockMvc
        .perform(get(STREAM_SESSION + "/" + segmentName, SESSION_ID))
        .andExpect(status().isNotFound());
  }

  @Test
  @DisplayName("Should serve m4s segment with correct content type when segment is available")
  void shouldServeM4sSegmentWithCorrectContentTypeWhenSegmentIsAvailable() throws Exception {
    streamingService.setSession(buildSession());
    var segmentData = new byte[] {0x00, 0x00, 0x00, 0x1C};
    segmentStore.addSegment(reg(SESSION_ID), "segment0.m4s", segmentData);

    var result =
        mockMvc
            .perform(get(STREAM_SESSION + "/segment0.m4s", SESSION_ID))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("video/mp4");
    assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(segmentData);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("segmentAnswers")
  @DisplayName("Should close the opened segment when its answer ends")
  void shouldCloseOpenedSegmentWhenItsAnswerEnds(SegmentAnswer expected) throws Exception {
    streamingService.setSession(buildSession());
    segmentStore.addSegment(reg(SESSION_ID), "segment0.m4s", SEGMENT_BYTES);
    var request = get(STREAM_SESSION + "/segment0.m4s", SESSION_ID);
    if (expected.range() != null) {
      request.header(HttpHeaders.RANGE, expected.range());
    }

    var answer = mockMvc.perform(request).andReturn().getResponse();

    assertThat(answer.getStatus()).isEqualTo(expected.status());
    assertThat(expected.servedRanges())
        .allSatisfy(served -> assertThat(answer.getContentAsByteArray()).containsSequence(served));
    assertThat(segmentStore.openSegmentCount()).isZero();
  }

  private static Stream<SegmentAnswer> segmentAnswers() {
    return Stream.of(
        SegmentAnswer.builder().status(200).servedRanges(List.of(SEGMENT_BYTES)).build(),
        SegmentAnswer.builder()
            .range("bytes=1-2")
            .status(206)
            .servedRanges(List.of(new byte[] {(byte) 0xB2, (byte) 0xC3}))
            .build(),
        SegmentAnswer.builder()
            .range("bytes=0-0,2-3")
            .status(206)
            .servedRanges(List.of(new byte[] {(byte) 0xA1}, new byte[] {(byte) 0xC3, (byte) 0xD4}))
            .build(),
        SegmentAnswer.builder().range("bytes=9-").status(416).servedRanges(List.of()).build());
  }

  // The bytes of each range that the answer's body must hold.
  @Builder
  private record SegmentAnswer(String range, int status, List<byte[]> servedRanges) {

    @Override
    public String toString() {
      return "Range " + range + " answers " + status;
    }
  }

  @Test
  @DisplayName("Should return 404 when the runtime session has ended and the segment is missing")
  void shouldReturn404WhenTheRuntimeSessionHasEndedAndTheSegmentIsMissing() throws Exception {
    var session = buildSession();
    streamingService.setSession(session);
    streamingService.beforeNextAccess(() ->
        runtimeRegistry.afterNextLookUp(() -> runtimeRegistry.remove(session.getRegistration())));

    mockMvc
        .perform(get(STREAM_SESSION + "/segment0.m4s", SESSION_ID))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName(
      "Should return 404 without disturbing the producer when the segment name matches no naming"
          + " scheme")
  void shouldReturn404WithoutDisturbingTheProducerWhenTheSegmentNameMatchesNoNamingScheme()
      throws Exception {
    var session = buildSession();
    streamingService.setSession(session);
    var handle =
        transcodeExecutor.start(
            TranscodeRequest.builder()
                .registration(reg(SESSION_ID))
                .sourcePath(session.getSourcePath())
                .transcodeDecision(session.getTranscodeDecision())
                .encoderPreset(Optional.of(EncoderPreset.FASTER))
                .build());
    session.setHandle(handle);

    mockMvc
        .perform(get(STREAM_SESSION + "/foo.m4s", SESSION_ID))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);

    assertThat(transcodeExecutor.getStoppedVariants()).isEmpty();
    assertThat(transcodeExecutor.isRunning(reg(SESSION_ID), StreamSession.defaultVariant()))
        .isTrue();
  }

  @Test
  @DisplayName("Should return 503 when delivery is cancelled by server shutdown")
  void shouldReturn503WhenDeliveryIsCancelledByServerShutdown() throws Exception {
    var session = buildSession();
    streamingService.setSession(session);
    session.setHandle(mintHandle(1L, TranscodeStatus.ACTIVE));

    var response = new AtomicReference<ResponseEntity<Resource>>();
    var worker =
        new Thread(() -> {
          // A pre-set interrupt makes the first delivery wait observe the shutdown signal.
          Thread.currentThread().interrupt();
          response.set(controller.getSegment(SESSION_ID, "segment1.m4s"));
        });
    worker.start();
    worker.join(Duration.ofSeconds(2).toMillis());

    assertThat(response.get()).isNotNull();
    assertThat(response.get().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
  }

  @Test
  @DisplayName("Should return 404 when the segment index does not fit the naming scheme")
  void shouldReturn404WhenTheSegmentIndexDoesNotFitTheNamingScheme() throws Exception {
    var session = buildSession();
    streamingService.setSession(session);
    session.setHandle(mintHandle(1L, TranscodeStatus.ACTIVE));

    mockMvc
        .perform(get(STREAM_SESSION + "/segment99999999999999999999.m4s", SESSION_ID))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "multivariant.m3u8",
        "stream.m3u8",
        "720p/stream.m3u8",
        "init.mp4",
        "segment0.m4s",
        "720p/init.mp4",
        "720p/segment0.m4s",
        "source.mp4"
      })
  @DisplayName("Should answer 503 when no playback authority decision is made")
  void shouldAnswer503WhenNoPlaybackAuthorityDecisionIsMade(String path) throws Exception {
    streamingService.setSession(buildSession());
    streamingService.failAccess(SESSION_ID, new AuthorizationUnavailableException());

    mockMvc
        .perform(get(STREAM_SESSION + "/" + path, SESSION_ID).param("t", "unit-token"))
        .andExpect(status().isServiceUnavailable());
  }

  @ParameterizedTest
  @ValueSource(strings = {"multivariant.m3u8", "source.mp4", "subtitles/0/original", "fonts/7"})
  @DisplayName(
      "Should serve the restarted stream session when the earlier one ends after its look-up")
  void shouldServeTheRestartedStreamSessionWhenTheEarlierOneEndsAfterItsLookUp(String path)
      throws Exception {
    restart = () -> startSessionServing(path);
    restart.run();
    streamingService.beforeNextAccess(this::endTheRunningStart);

    mockMvc.perform(get(STREAM_SESSION + "/" + path, SESSION_ID)).andExpect(status().isOk());
  }

  private void startSessionServing(String path) {
    if (path.startsWith("source")) {
      startDirectPlay();
      return;
    }

    startSessionServingOriginalsAndAFont(StreamDelivery.HLS, Optional.of("font/otf"));
  }

  @Test
  @DisplayName(
      "Should answer 404 when the stream session that replaced the looked-up one refuses the"
          + " request and a later one would serve it")
  void shouldAnswer404WhenTheReplacingStreamSessionRefusesAndALaterOneWouldServe()
      throws Exception {
    startSessionServing("multivariant.m3u8");
    streamingService.beforeNextAccess(() -> {
      endTheRunningStart();
      startDirectPlay();
      streamingService.beforeNextAccess(() -> {
        endTheRunningStart();
        startSessionServing("multivariant.m3u8");
      });
    });

    mockMvc
        .perform(get(STREAM_SESSION + "/multivariant.m3u8", SESSION_ID))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  private void endTheRunningStart() {
    streamingService.endStreamSession(runtimeRegistry.registrationOf(SESSION_ID));
  }

  @Test
  @DisplayName(
      "Should answer 404 when the missing stream session may not start again and a second try"
          + " would start it")
  void shouldAnswer404WhenTheMissingStreamSessionMayNotStartAgainAndASecondTryWouldStartIt()
      throws Exception {
    restart = () -> restart = () -> startSessionServing("multivariant.m3u8");

    mockMvc
        .perform(get(STREAM_SESSION + "/multivariant.m3u8", SESSION_ID))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName(
      "Should answer 404 when the restarted stream session ends before its access too and a third"
          + " start would serve the request")
  void shouldAnswer404WhenTheRestartedStreamSessionEndsBeforeItsAccessToo() throws Exception {
    restart = () -> startSessionServing("multivariant.m3u8");
    restart.run();
    streamingService.beforeNextAccess(() -> {
      endTheRunningStart();
      streamingService.beforeNextAccess(this::endTheRunningStart);
    });

    mockMvc
        .perform(get(STREAM_SESSION + "/multivariant.m3u8", SESSION_ID))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "multivariant.m3u8",
        "720p/segment0.m4s",
        "subtitles/0/original",
        "fonts/3",
        "source.mp4"
      })
  @DisplayName("Should answer an empty 503 when the missing stream session cannot start yet")
  void shouldAnswerAnEmpty503WhenTheMissingStreamSessionCannotStartYet(String path)
      throws Exception {
    restartsLater = true;

    var result =
        mockMvc
            .perform(get(STREAM_SESSION + "/" + path, SESSION_ID))
            .andExpect(status().isServiceUnavailable())
            .andExpect(ANSWERED_BY_THE_CONTROLLER)
            .andReturn();

    assertThat(result.getResponse().getContentLength()).isZero();
  }

  @Test
  @DisplayName("Should return 503 with no body when recovery is exhausted")
  void shouldReturn503WithNoBodyWhenRecoveryExhausted() throws Exception {
    var session = buildSession();
    streamingService.setSession(session);
    session.setHandle(mintHandle(1L, TranscodeStatus.FAILED));
    transcodeExecutor.refuseTarget(ExecutionTargetId.LOCAL);

    var result =
        mockMvc
            .perform(get(STREAM_SESSION + "/segment0.m4s", SESSION_ID))
            .andExpect(status().isServiceUnavailable())
            .andReturn();

    assertThat(result.getResponse().getContentLength()).isZero();
    assertThat(result.getResponse().getHeader("Retry-After")).isNull();
  }

  @Test
  @DisplayName("Should serve the initialization segment when the session exists")
  void shouldServeInitializationSegmentWhenSessionExists() throws Exception {
    streamingService.setSession(buildSession());
    var initData = new byte[] {0x00, 0x00, 0x00, 0x20, 0x66, 0x74, 0x79, 0x70};
    segmentStore.addSegment(reg(SESSION_ID), "init.mp4", initData);

    var result =
        mockMvc
            .perform(get(STREAM_SESSION + "/init.mp4", SESSION_ID))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("video/mp4");
    assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(initData);
  }

  private StreamSession buildSession() {
    return defaultSessionBuilder().registration(reg(SESSION_ID)).build();
  }

  private StreamSession buildRenditionsSession() {
    var renditions =
        SessionAudioDelivery.Renditions.builder()
            .defaultTrackStreamIndex(1)
            .renditions(
                List.of(
                    new AudioRendition(1, AudioDecision.stereoAac()),
                    new AudioRendition(2, AudioDecision.stereoAac())))
            .replacementAudioTrackStreamIndexes(List.of())
            .build();
    return defaultSessionBuilder()
        .registration(reg(SESSION_ID))
        .transcodeDecision(
            fullTranscodeDecision("h264").toBuilder().audioDelivery(renditions).build())
        .build();
  }

  @Test
  @DisplayName(
      "Should serve an audio rendition's initialization and media segments when the stream session"
          + " delivers that rendition")
  void shouldServeAnAudioRenditionsSegmentsWhenTheStreamSessionDeliversThatRendition()
      throws Exception {
    streamingService.setSession(buildRenditionsSession());
    var initialization = new byte[] {0x66, 0x74, 0x79, 0x70};
    segmentStore.addSegment(reg(SESSION_ID), "audio/2/init.mp4", initialization);
    segmentStore.addSegment(reg(SESSION_ID), "audio/2/segment0.m4s", SEGMENT_BYTES);

    var init =
        mockMvc
            .perform(get(STREAM_SESSION + "/audio/{streamIndex}/init.mp4", SESSION_ID, 2))
            .andExpect(status().isOk())
            .andReturn();
    var media =
        mockMvc
            .perform(get(STREAM_SESSION + "/audio/{streamIndex}/segment0.m4s", SESSION_ID, 2))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(init.getResponse().getContentAsByteArray()).isEqualTo(initialization);
    assertThat(media.getResponse().getContentAsByteArray()).isEqualTo(SEGMENT_BYTES);
  }

  @Test
  @DisplayName(
      "Should answer not found for an audio rendition's segment when the stream session multiplexes"
          + " its audio")
  void shouldAnswerNotFoundForAnAudioRenditionsSegmentWhenTheStreamSessionMultiplexesItsAudio()
      throws Exception {
    streamingService.setSession(buildAbrSession());
    segmentStore.addSegment(reg(SESSION_ID), "audio/2/segment0.m4s", SEGMENT_BYTES);

    mockMvc
        .perform(get(STREAM_SESSION + "/audio/{streamIndex}/segment0.m4s", SESSION_ID, 2))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName(
      "Should answer not found for an audio rendition's segment when the stream is not one of the"
          + " stream session's audio renditions")
  void shouldAnswerNotFoundForAnAudioRenditionsSegmentWhenTheStreamIsNotOneOfTheRenditions()
      throws Exception {
    streamingService.setSession(buildRenditionsSession());
    segmentStore.addSegment(reg(SESSION_ID), "audio/3/init.mp4", SEGMENT_BYTES);

    mockMvc
        .perform(get(STREAM_SESSION + "/audio/{streamIndex}/init.mp4", SESSION_ID, 3))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName(
      "Should serve an audio rendition's media playlist with the validated token when the stream"
          + " session delivers that rendition")
  void shouldServeAnAudioRenditionsMediaPlaylistWithTheValidatedTokenWhenTheSessionDeliversIt()
      throws Exception {
    var session = buildRenditionsSession();
    streamingService.setSession(session);

    var result =
        mockMvc
            .perform(
                get(STREAM_SESSION + "/audio/{streamIndex}/stream.m3u8", SESSION_ID, 2)
                    .param("t", SPOOFED_PARAM))
            .andExpect(status().isOk())
            .andReturn();

    var body = result.getResponse().getContentAsString();
    assertThat(result.getResponse().getContentType()).isEqualTo("application/vnd.apple.mpegurl");
    assertThat(body)
        .contains("#EXT-X-MAP:URI=\"init.mp4?" + streamUrlQuery(session, VALIDATED_TOKEN) + "\"");
    assertPlaylistEmbedsValidatedToken(body);
  }

  @Test
  @DisplayName(
      "Should answer not found for an audio rendition's media playlist when the stream session"
          + " multiplexes its audio")
  void shouldAnswerNotFoundForAnAudioRenditionsMediaPlaylistWhenTheSessionMultiplexesItsAudio()
      throws Exception {
    streamingService.setSession(buildAbrSession());

    mockMvc
        .perform(get(STREAM_SESSION + "/audio/{streamIndex}/stream.m3u8", SESSION_ID, 2))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName(
      "Should answer not found for an audio rendition's media playlist when the stream is not one"
          + " of the stream session's audio renditions")
  void shouldAnswerNotFoundForAnAudioRenditionsMediaPlaylistWhenTheStreamIsNotOneOfTheRenditions()
      throws Exception {
    streamingService.setSession(buildRenditionsSession());

    mockMvc
        .perform(get(STREAM_SESSION + "/audio/{streamIndex}/stream.m3u8", SESSION_ID, 3))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName(
      "Should answer not found and count the answer for an audio rendition's segment when the"
          + " completed job attempt passed it over")
  void shouldAnswerNotFoundForAnAudioRenditionsSegmentWhenTheCompletedAttemptPassedItOver()
      throws Exception {
    var session = buildRenditionsSession();
    streamingService.setSession(session);
    rig.lifecycle().startListedVariant(session, firstListedVariant(session));
    JobAttemptCompletionFixture.runningAttemptCompletion()
        .rig(rig)
        .runtimeRegistry(runtimeRegistry)
        .transcodeExecutor(transcodeExecutor)
        .sessionId(SESSION_ID)
        .complete();

    mockMvc
        .perform(get(STREAM_SESSION + "/audio/{streamIndex}/segment3.m4s", SESSION_ID, 2))
        .andExpect(status().isNotFound());

    assertThat(
            meterRegistry
                .get("streamarr.streaming.segment_requests_answered_without_segment")
                .tag("cause", "passed_over")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  // --- Variant routing tests ---

  private StreamSession buildAbrSession() {
    var session =
        defaultSessionBuilder()
            .registration(reg(SESSION_ID))
            .mediaProbe(defaultProbeBuilder().videoCodec("hevc").bitrate(8_000_000).build())
            .transcodeDecision(fullTranscodeDecision("h264"))
            .variants(
                List.of(
                    defaultVariantBuilder()
                        .width(1920)
                        .height(1080)
                        .videoBitrate(5_000_000L)
                        .label("1080p")
                        .build(),
                    defaultVariantBuilder()
                        .width(1280)
                        .height(720)
                        .videoBitrate(3_000_000L)
                        .label("720p")
                        .build()))
            .build();
    return withActiveVariantHandles(session);
  }

  @Test
  @DisplayName(
      "Should serve the subtitle playlist with the validated token when the session has the"
          + " rendition")
  void shouldServeTheSubtitlePlaylistWithTheValidatedTokenWhenTheSessionHasTheRendition()
      throws Exception {
    var session = buildSubtitledSession();
    streamingService.setSession(session);

    var result =
        mockMvc
            .perform(
                get(STREAM_SESSION + "/subtitles/{trackNumber}/stream.m3u8", SESSION_ID, 0)
                    .param("t", SPOOFED_PARAM))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("application/vnd.apple.mpegurl");
    assertThat(result.getResponse().getContentAsString())
        .contains("segment0.vtt?" + streamUrlQuery(session, VALIDATED_TOKEN))
        .doesNotContain(SPOOFED_PARAM, "#EXT-X-MAP");
  }

  @Test
  @DisplayName("Should serve a WebVTT segment as UTF-8 text when the session has the rendition")
  void shouldServeAWebVttSegmentAsUtf8TextWhenTheSessionHasTheRendition() throws Exception {
    streamingService.setSession(buildSubtitledSession());

    var result =
        mockMvc
            .perform(
                get(STREAM_SESSION + "/subtitles/{trackNumber}/segment0.vtt", SESSION_ID, 0)
                    .param("t", "unit-token"))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("text/vtt;charset=UTF-8");
    assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
        .startsWith("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n")
        .contains("Bonjour à tous");
  }

  // The default media lasts 120 minutes, so it has 1,200 segments of 6 s.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "subtitles/1/stream.m3u8",
        "subtitles/1/segment0.vtt",
        "subtitles/0/segment1200.vtt"
      })
  @DisplayName(
      "Should return 404 when the session serves no such subtitle rendition or WebVTT segment")
  void shouldReturn404WhenTheSessionServesNoSuchSubtitleRenditionOrWebVttSegment(String path)
      throws Exception {
    streamingService.setSession(buildSubtitledSession());

    mockMvc
        .perform(get(STREAM_SESSION + "/" + path, SESSION_ID).param("t", "unit-token"))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  // No route matches these paths, so no handler answers them.
  @ParameterizedTest
  @ValueSource(strings = {"subtitles/0/segment0.srt", "fonts/seven"})
  @DisplayName("Should return 404 when the path names a resource in a form that no route serves")
  void shouldReturn404WhenThePathNamesAResourceInAFormThatNoRouteServes(String path)
      throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.HLS, Optional.of("font/otf"));

    mockMvc
        .perform(get(STREAM_SESSION + "/" + path, SESSION_ID).param("t", "unit-token"))
        .andExpect(status().isNotFound());
  }

  @ParameterizedTest
  @ValueSource(strings = {"subtitles/0/stream.m3u8", "subtitles/0/segment0.vtt"})
  @DisplayName("Should return 404 for a subtitle route when the session plays directly")
  void shouldReturn404ForASubtitleRouteWhenTheSessionPlaysDirectly(String path) throws Exception {
    streamingService.setSession(
        directPlaySessionBuilder()
            .registration(reg(SESSION_ID))
            .subtitles(StreamSessionSubtitles.of(UUID.randomUUID(), List.of(subtitleRendition())))
            .build());

    mockMvc
        .perform(get(STREAM_SESSION + "/" + path, SESSION_ID).param("t", "unit-token"))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  // An HLS stream session with a rendition of track 0, whose WebVTT document is stored.
  private StreamSession buildSubtitledSession() {
    var attemptId = UUID.randomUUID();
    var session =
        defaultSessionBuilder()
            .registration(reg(SESSION_ID))
            .subtitles(StreamSessionSubtitles.of(attemptId, List.of(subtitleRendition())))
            .build();
    var folder = new SubtitleAttemptFolder(session.getMediaFileId(), attemptId);
    try (var output =
        subtitleDocuments().create(folder, new SubtitleAttemptFile.WebVttDocument(0))) {
      output.write(
          "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nBonjour à tous\n"
              .getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    return session;
  }

  private static SubtitleRendition subtitleRendition() {
    return SubtitleRendition.builder()
        .trackNumber(0)
        .name(new RenditionName("French", Set.of()))
        .languageTag(Optional.of("fr"))
        .build();
  }

  @ParameterizedTest(name = "{0} session, track {1} as {2}")
  @CsvSource({
    "HLS, 0, text/x-ssa; charset=utf-8",
    "HLS, 1, application/x-subrip; charset=utf-8",
    "DIRECT_PLAY, 0, text/x-ssa; charset=utf-8",
    "DIRECT_PLAY, 1, application/x-subrip; charset=utf-8"
  })
  @DisplayName(
      "Should serve a track's original document as UTF-8 text of its format when the stream"
          + " session serves it")
  void shouldServeATracksOriginalDocumentAsUtf8TextOfItsFormatWhenTheStreamSessionServesIt(
      StreamDelivery delivery, int trackNumber, String mediaType) throws Exception {
    startSessionServingOriginalsAndAFont(delivery, Optional.of("font/otf"));

    var answer =
        mockMvc
            .perform(
                get(STREAM_SESSION + "/subtitles/{trackNumber}/original", SESSION_ID, trackNumber)
                    .param("t", "unit-token"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse();

    assertThat(MediaType.parseMediaType(answer.getContentType()))
        .isEqualTo(MediaType.parseMediaType(mediaType));
    assertThat(answer.getContentAsString(StandardCharsets.UTF_8))
        .isEqualTo(List.of(ASS_DOCUMENT, SUBRIP_DOCUMENT).get(trackNumber));
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should serve a PGS track's SUP document byte for byte as application/octet-stream with its"
          + " length when the stream session serves it")
  void shouldServeAPgsTracksSupDocumentByteForByteAsOctetStreamWithItsLengthWhenTheSessionServesIt(
      StreamDelivery delivery) throws Exception {
    startSessionServingOriginalsAndAFont(delivery, Optional.of("font/otf"));

    var answer = mockMvc.perform(supRequest()).andExpect(status().isOk()).andReturn().getResponse();

    assertThat(answer.getContentType()).isEqualTo("application/octet-stream");
    assertThat(answer.getContentAsByteArray()).isEqualTo(SUP_BYTES);
    assertThat(answer.getHeader(HttpHeaders.CONTENT_LENGTH))
        .isEqualTo(String.valueOf(SUP_BYTES.length));
  }

  @Test
  @DisplayName(
      "Should answer with exactly the range's bytes when a client requests one range of a PGS"
          + " track's SUP document")
  void shouldAnswerWithExactlyTheRangesBytesWhenAClientRequestsOneRangeOfAPgsTracksSupDocument()
      throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.HLS, Optional.of("font/otf"));

    var answer =
        mockMvc
            .perform(supRequest().header(HttpHeaders.RANGE, "bytes=4-5"))
            .andExpect(status().isPartialContent())
            .andReturn()
            .getResponse();

    assertThat(answer.getContentType()).isEqualTo("application/octet-stream");
    assertThat(answer.getHeader(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 4-5/7");
    assertThat(answer.getContentAsByteArray()).containsExactly(0x8C, 0xA0);
  }

  @ParameterizedTest
  @EnumSource(StreamDelivery.class)
  @DisplayName(
      "Should serve a font byte for byte with its length when the stream session serves the font")
  void shouldServeAFontByteForByteWithItsLengthWhenTheStreamSessionServesTheFont(
      StreamDelivery delivery) throws Exception {
    startSessionServingOriginalsAndAFont(delivery, Optional.of("font/otf"));

    var answer =
        mockMvc.perform(fontRequest()).andExpect(status().isOk()).andReturn().getResponse();

    assertThat(answer.getContentType()).isEqualTo("font/otf");
    assertThat(answer.getContentAsByteArray()).isEqualTo(FONT_BYTES);
    assertThat(answer.getHeader(HttpHeaders.CONTENT_LENGTH))
        .isEqualTo(String.valueOf(FONT_BYTES.length));
  }

  @ParameterizedTest(name = "[{0}] answers {1}")
  @CsvSource(
      delimiter = '|',
      value = {
        "font/ttf | font/ttf",
        "FONT/OTF | font/otf",
        "font/collection | font/collection",
        "font/example | font/example",
        "application/x-truetype-font | application/x-truetype-font",
        "application/vnd.ms-opentype | application/vnd.ms-opentype",
        "application/font-woff | application/font-woff",
        "application/vnd.ms-fontobject | application/vnd.ms-fontobject",
        "font/sfnt; outlines=TTF | font/sfnt;outlines=TTF",
        "font/collection; outlines=\"TTF, CFF\" | font/collection;outlines=\"TTF, CFF\"",
        " | application/octet-stream",
        "text/html | application/octet-stream",
        "application/pdf | application/octet-stream",
        "font/example+xml | application/octet-stream",
        "application/font+xml | application/octet-stream",
        "application/xhtml+xml | application/octet-stream",
        "image/svg+xml | application/octet-stream",
        "font/* | application/octet-stream",
        "not a media type | application/octet-stream"
      })
  @DisplayName(
      "Should answer a font with the media type that the media file states only when that type"
          + " names a font")
  void shouldAnswerAFontWithTheMediaTypeThatTheMediaFileStatesOnlyWhenThatTypeNamesAFont(
      String stated, String answered) throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.HLS, Optional.ofNullable(stated));

    var answer =
        mockMvc.perform(fontRequest()).andExpect(status().isOk()).andReturn().getResponse();

    assertThat(answer.getContentType()).isEqualTo(answered);
    assertThat(answer.getContentAsByteArray()).isEqualTo(FONT_BYTES);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("statedMediaTypesThatNoHeaderMayCarry")
  @DisplayName(
      "Should answer a font as application/octet-stream when its stated media type holds a"
          + " character that no header may carry")
  void shouldAnswerAFontAsOctetStreamWhenItsStatedMediaTypeHoldsACharacterNoHeaderMayCarry(
      String stated) throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.HLS, Optional.of(stated));

    var answer =
        mockMvc.perform(fontRequest()).andExpect(status().isOk()).andReturn().getResponse();

    assertThat(answer.getContentType()).isEqualTo("application/octet-stream");
    assertThat(answer.getContentAsByteArray()).isEqualTo(FONT_BYTES);
  }

  // Each is a valid media type with a quoted parameter, so only the character refuses it.
  private static Stream<Named<String>> statedMediaTypesThatNoHeaderMayCarry() {
    return Stream.of(
        named("a line break", "font/otf; name=\"example\r\nX-Example: injected\""),
        named("a letter outside ASCII", "font/otf; name=\"Caf\u00E9\""),
        named("the delete character", "font/otf; name=\"example\u007F\""));
  }

  @Test
  @DisplayName("Should answer one requested range of a font with exactly that range's bytes")
  void shouldAnswerOneRequestedRangeOfAFontWithExactlyThatRangesBytes() throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.DIRECT_PLAY, Optional.of("font/otf"));

    var answer =
        mockMvc
            .perform(fontRequest().header(HttpHeaders.RANGE, "bytes=4-5"))
            .andExpect(status().isPartialContent())
            .andReturn()
            .getResponse();

    assertThat(answer.getContentType()).isEqualTo("font/otf");
    assertThat(answer.getHeader(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 4-5/7");
    assertThat(answer.getHeader(HttpHeaders.CONTENT_LENGTH)).isEqualTo("2");
    assertThat(answer.getContentAsByteArray()).containsExactly(0xFF, 0xFE);
  }

  @Test
  @DisplayName(
      "Should serve the end of a font without reading the font whole when the font is larger than"
          + " a byte array can hold")
  void shouldServeTheEndOfAFontWithoutReadingItWholeWhenTheFontIsLargerThanAByteArrayCanHold()
      throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.HLS, Optional.of("font/otf"));
    var length = Integer.MAX_VALUE + 8L;
    growStoredFontTo(length);

    var answer =
        mockMvc
            .perform(fontRequest().header(HttpHeaders.RANGE, "bytes=" + (length - 2) + "-"))
            .andExpect(status().isPartialContent())
            .andReturn()
            .getResponse();

    assertThat(answer.getHeader(HttpHeaders.CONTENT_RANGE))
        .isEqualTo("bytes %d-%d/%d".formatted(length - 2, length - 1, length));
    assertThat(answer.getContentAsByteArray()).containsExactly(0xFE, 0x00);
  }

  // Writes the font's bytes at the end of a sparse file, so the file takes almost no disk space.
  private void growStoredFontTo(long length) throws IOException {
    try (var files = Files.walk(subtitleRoot);
        var font = FileChannel.open(storedFontIn(files), StandardOpenOption.WRITE)) {
      font.write(ByteBuffer.wrap(FONT_BYTES), length - FONT_BYTES.length);
    }
  }

  private static Path storedFontIn(Stream<Path> files) {
    return files.filter(file -> file.endsWith("font-" + FONT_STREAM)).findFirst().orElseThrow();
  }

  @Test
  @DisplayName("Should answer several requested ranges of a font as one part for each range")
  void shouldAnswerSeveralRequestedRangesOfAFontAsOnePartForEachRange() throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.DIRECT_PLAY, Optional.of("font/otf"));

    var answer =
        mockMvc
            .perform(fontRequest().header(HttpHeaders.RANGE, "bytes=0-0,5-6"))
            .andExpect(status().isPartialContent())
            .andReturn()
            .getResponse();

    assertThat(rangePartsOf(answer))
        .containsExactly(
            new RangePart("font/otf", "bytes 0-0/7", "4f"),
            new RangePart("font/otf", "bytes 5-6/7", "fe00"));
  }

  // One part of a multipart/byteranges answer, with its bytes in hex.
  private record RangePart(String contentType, String contentRange, String bytes) {}

  private static List<RangePart> rangePartsOf(MockHttpServletResponse answer) {
    var boundary = MediaType.parseMediaType(answer.getContentType()).getParameter("boundary");
    var body = new String(answer.getContentAsByteArray(), StandardCharsets.ISO_8859_1);
    var sections = body.split(Pattern.quote("\r\n--" + boundary), -1);
    assertThat(sections[0]).isEmpty();
    assertThat(sections[sections.length - 1]).isEqualTo("--");

    return Arrays.stream(sections, 1, sections.length - 1)
        .map(StreamControllerTest::rangePartOf)
        .toList();
  }

  private static RangePart rangePartOf(String section) {
    var headersAndBytes = section.split("\r\n\r\n", 2);
    var headers =
        headersAndBytes[0]
            .lines()
            .filter(line -> !line.isEmpty())
            .map(line -> line.split(": ", 2))
            .collect(Collectors.toMap(header -> header[0], header -> header[1]));
    var bytes = headersAndBytes[1].getBytes(StandardCharsets.ISO_8859_1);

    return new RangePart(
        headers.get(HttpHeaders.CONTENT_TYPE),
        headers.get(HttpHeaders.CONTENT_RANGE),
        HexFormat.of().formatHex(bytes));
  }

  @ParameterizedTest(name = "Range {0}")
  @NullSource
  @ValueSource(strings = {"bytes=4-5", "bytes=0-0,5-6", "bytes=7-"})
  @DisplayName("Should close the font when its answer ends")
  void shouldCloseTheFontWhenItsAnswerEnds(String range) throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.DIRECT_PLAY, Optional.of("font/otf"));
    var request = fontRequest();
    if (range != null) {
      request.header(HttpHeaders.RANGE, range);
    }

    mockMvc.perform(request);

    assertThat(layerFileStore.openedFiles()).isNotEmpty().noneMatch(FileChannel::isOpen);
  }

  @ParameterizedTest(name = "HEAD {0}")
  @MethodSource("layerFiles")
  @DisplayName(
      "Should answer HEAD with the file's headers alone and close the file when the stream session"
          + " serves the file")
  void shouldAnswerHeadWithTheFilesHeadersAloneAndCloseTheFileWhenTheStreamSessionServesTheFile(
      LayerFile file) throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.HLS, Optional.of("font/otf"));

    var answer =
        mockMvc.perform(headRequest(file)).andExpect(status().isOk()).andReturn().getResponse();

    assertThat(MediaType.parseMediaType(answer.getContentType()))
        .isEqualTo(MediaType.parseMediaType(file.mediaType()));
    assertThat(answer.getHeader(HttpHeaders.CONTENT_LENGTH))
        .isEqualTo(String.valueOf(file.length()));
    assertThat(answer.getHeader(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
    assertThat(answer.getContentAsByteArray()).isEmpty();
    assertThat(layerFileStore.openedFiles()).isNotEmpty().noneMatch(FileChannel::isOpen);
  }

  @ParameterizedTest(name = "HEAD {0} with Range {1}")
  @MethodSource("layerFilesWithRanges")
  @DisplayName("Should ignore the range when a font or an original document is requested with HEAD")
  void shouldIgnoreTheRangeWhenAFontOrAnOriginalDocumentIsRequestedWithHead(
      LayerFile file, String range) throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.HLS, Optional.of("font/otf"));

    var answer =
        mockMvc
            .perform(headRequest(file).header(HttpHeaders.RANGE, range))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse();

    assertThat(answer.getHeader(HttpHeaders.CONTENT_LENGTH))
        .isEqualTo(String.valueOf(file.length()));
    assertThat(answer.getHeader(HttpHeaders.CONTENT_RANGE)).isNull();
    assertThat(answer.getContentAsByteArray()).isEmpty();
  }

  private static Stream<LayerFile> layerFiles() {
    return Stream.of(
        new LayerFile("fonts/" + FONT_STREAM, "font/otf", FONT_BYTES.length),
        new LayerFile(
            "subtitles/" + PGS_TRACK + "/original", "application/octet-stream", SUP_BYTES.length),
        new LayerFile(
            "subtitles/" + ASS_TRACK + "/original",
            "text/x-ssa; charset=utf-8",
            ASS_DOCUMENT.getBytes(StandardCharsets.UTF_8).length));
  }

  // One range inside each file and one that starts past the end of each.
  private static Stream<Arguments> layerFilesWithRanges() {
    return layerFiles()
        .flatMap(file -> Stream.of("bytes=0-1", "bytes=99-").map(range -> arguments(file, range)));
  }

  // A file that the session of startSessionServingOriginalsAndAFont serves, with its headers.
  private record LayerFile(String path, String mediaType, int length) {

    @Override
    public String toString() {
      return path;
    }
  }

  private static MockHttpServletRequestBuilder headRequest(LayerFile file) {
    return request(HttpMethod.HEAD, STREAM_SESSION + "/" + file.path(), SESSION_ID)
        .param("t", "unit-token");
  }

  @Test
  @DisplayName("Should answer 416 with the font's length and no body when the range starts past it")
  void shouldAnswer416WithTheFontsLengthAndNoBodyWhenTheRangeStartsPastIt() throws Exception {
    startSessionServingOriginalsAndAFont(StreamDelivery.HLS, Optional.of("font/otf"));

    var answer =
        mockMvc
            .perform(fontRequest().header(HttpHeaders.RANGE, "bytes=7-"))
            .andExpect(status().isRequestedRangeNotSatisfiable())
            .andReturn()
            .getResponse();

    assertThat(answer.getHeader(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */7");
    assertThat(answer.getContentAsByteArray()).isEmpty();
  }

  @ParameterizedTest(name = "{0} session, {1}")
  @CsvSource({
    "HLS, subtitles/2/original",
    "HLS, subtitles/9/original",
    "HLS, fonts/8",
    "HLS, fonts/9",
    "DIRECT_PLAY, subtitles/2/original",
    "DIRECT_PLAY, subtitles/9/original",
    "DIRECT_PLAY, fonts/8",
    "DIRECT_PLAY, fonts/9"
  })
  @DisplayName(
      "Should return 404 when the stream session serves no original document of the track or no"
          + " font at the attachment index")
  void shouldReturn404WhenTheSessionServesNoOriginalDocumentOfTheTrackOrNoFontAtTheIndex(
      StreamDelivery delivery, String path) throws Exception {
    startSessionServingOriginalsAndAFont(delivery, Optional.of("font/otf"));

    mockMvc
        .perform(get(STREAM_SESSION + "/" + path, SESSION_ID).param("t", "unit-token"))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @ParameterizedTest(name = "{0} session, {1}")
  @CsvSource({
    "HLS, subtitles/0/original",
    "HLS, fonts/7",
    "DIRECT_PLAY, subtitles/0/original",
    "DIRECT_PLAY, fonts/7"
  })
  @DisplayName(
      "Should return 404 for an original document and a font when the stream session names no"
          + " subtitle extraction attempt")
  void shouldReturn404ForAnOriginalDocumentAndAFontWhenTheSessionNamesNoExtractionAttempt(
      StreamDelivery delivery, String path) throws Exception {
    streamingService.setSession(sessionBuilderOf(delivery).registration(reg(SESSION_ID)).build());

    mockMvc
        .perform(get(STREAM_SESSION + "/" + path, SESSION_ID).param("t", "unit-token"))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  private static MockHttpServletRequestBuilder supRequest() {
    return get(STREAM_SESSION + "/subtitles/{trackNumber}/original", SESSION_ID, PGS_TRACK)
        .param("t", "unit-token");
  }

  private static MockHttpServletRequestBuilder fontRequest() {
    return get(STREAM_SESSION + "/fonts/{attachmentIndex}", SESSION_ID, FONT_STREAM)
        .param("t", "unit-token");
  }

  // The session's attempt wrote an ASS original document for track 0, a SubRip one for track 1 and
  // a SUP one for PGS track 3. Track 2 has none. Attachment stream 7 is a font; font 8 failed.
  private void startSessionServingOriginalsAndAFont(
      StreamDelivery delivery, Optional<String> fontMediaType) {
    var attemptId = UUID.randomUUID();
    var tracks =
        List.of(
            textTrack(ASS_TRACK, Optional.of(OriginalDocumentFormat.ASS)),
            textTrack(SUBRIP_TRACK, Optional.of(OriginalDocumentFormat.SUBRIP)),
            textTrack(2, Optional.empty()));
    var fonts =
        List.of(
            SubtitleFont.builder()
                .streamIndex(FONT_STREAM)
                .fileName(Optional.of("Example Serif Bold.otf"))
                .mediaType(fontMediaType)
                .outcome(new SubtitleFontOutcome.Delivered(FONT_BYTES.length))
                .build(),
            SubtitleFont.builder()
                .streamIndex(8)
                .outcome(new SubtitleFontOutcome.Failed(SubtitleFontFailureReason.UNREADABLE))
                .build());
    var session =
        sessionBuilderOf(delivery)
            .registration(StreamSessionRegistration.forStartOf(SESSION_ID))
            .subtitles(
                StreamSessionSubtitles.of(attemptId, tracks)
                    .withFonts(fonts)
                    .withPgsDocuments(List.of(new PgsDocument(PGS_TRACK, PGS_TRACK_POSITION))))
            .build();
    var folder = new SubtitleAttemptFolder(session.getMediaFileId(), attemptId);
    writeAttemptFile(
        folder,
        new SubtitleAttemptFile.OriginalDocument(ASS_TRACK, OriginalDocumentFormat.ASS),
        ASS_DOCUMENT.getBytes(StandardCharsets.UTF_8));
    writeAttemptFile(
        folder,
        new SubtitleAttemptFile.OriginalDocument(SUBRIP_TRACK, OriginalDocumentFormat.SUBRIP),
        SUBRIP_DOCUMENT.getBytes(StandardCharsets.UTF_8));
    writeAttemptFile(
        folder,
        new SubtitleAttemptFile.OriginalDocument(PGS_TRACK, OriginalDocumentFormat.PGS),
        SUP_BYTES);
    writeAttemptFile(folder, new SubtitleAttemptFile.Font(FONT_STREAM), FONT_BYTES);
    writeAttemptFile(folder, new SubtitleAttemptFile.Font(8), new byte[] {1});
    streamingService.setSession(session);
  }

  private static StreamSession.StreamSessionBuilder sessionBuilderOf(StreamDelivery delivery) {
    return switch (delivery) {
      case HLS -> defaultSessionBuilder();
      case DIRECT_PLAY -> directPlaySessionBuilder();
    };
  }

  private static SubtitleRendition textTrack(
      int trackNumber, Optional<OriginalDocumentFormat> originalDocument) {
    return SubtitleRendition.builder()
        .trackNumber(trackNumber)
        .name(new RenditionName("Track " + trackNumber, Set.of()))
        .originalDocument(originalDocument)
        .languageTag(Optional.empty())
        .build();
  }

  private void writeAttemptFile(
      SubtitleAttemptFolder folder, SubtitleAttemptFile file, byte[] bytes) {
    try (var output = layerFileStore.create(folder, file)) {
      output.write(bytes);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  @DisplayName("Should serve variant media playlist when variant exists")
  void shouldServeVariantMediaPlaylistWhenVariantExists() throws Exception {
    streamingService.setSession(buildAbrSession());

    var result =
        mockMvc
            .perform(
                get(STREAM_SESSION + "/{variantLabel}/stream.m3u8", SESSION_ID, "720p")
                    .param("t", "unit-token"))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("application/vnd.apple.mpegurl");
    assertThat(result.getResponse().getContentAsString()).contains("#EXTM3U");
    assertThat(result.getResponse().getContentAsString()).contains("#EXT-X-TARGETDURATION:");
  }

  @Test
  @DisplayName("Should return 404 for variant playlist when variant not found")
  void shouldReturn404ForVariantPlaylistWhenVariantNotFound() throws Exception {
    streamingService.setSession(buildAbrSession());

    mockMvc
        .perform(
            get(STREAM_SESSION + "/{variantLabel}/stream.m3u8", SESSION_ID, "360p")
                .param("t", "unit-token"))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName("Should serve variant segment when variant and segment exist")
  void shouldServeVariantSegmentWhenVariantAndSegmentExist() throws Exception {
    streamingService.setSession(buildAbrSession());
    var segmentData = new byte[] {0x47, 0x00, 0x11, 0x10};
    segmentStore.addSegment(reg(SESSION_ID), "720p/segment0.m4s", segmentData);

    var result =
        mockMvc
            .perform(get(STREAM_SESSION + "/{variantLabel}/segment0.m4s", SESSION_ID, "720p"))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("video/mp4");
    assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(segmentData);
  }

  @Test
  @DisplayName("Should return 404 for variant segment when variant not found")
  void shouldReturn404ForVariantSegmentWhenVariantNotFound() throws Exception {
    streamingService.setSession(buildAbrSession());

    mockMvc
        .perform(get(STREAM_SESSION + "/{variantLabel}/segment0.m4s", SESSION_ID, "360p"))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName("Should serve default variant segment when using original URL")
  void shouldServeDefaultVariantSegmentWhenUsingOriginalUrl() throws Exception {
    streamingService.setSession(buildSession());
    var segmentData = new byte[] {0x47};
    segmentStore.addSegment(reg(SESSION_ID), "segment0.m4s", segmentData);

    var result =
        mockMvc
            .perform(get(STREAM_SESSION + "/segment0.m4s", SESSION_ID))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(segmentData);
  }

  @Test
  @DisplayName(
      "Should serve a fixed quality's segments at the URLs that its playlists advertise when the"
          + " worker uploaded them")
  void shouldServeFixedQualitysSegmentsAtUrlsThatItsPlaylistsAdvertiseWhenWorkerUploadedThem()
      throws Exception {
    streamingService.setSession(buildFixedQualitySession());
    var initData = new byte[] {0x00, 0x00, 0x00, 0x20};
    var segmentData = new byte[] {0x47, 0x00};
    // The names under which the worker's uploads store the default variant's segments.
    segmentStore.addSegment(reg(SESSION_ID), "init.mp4", initData);
    segmentStore.addSegment(reg(SESSION_ID), "segment0.m4s", segmentData);
    var multivariantUri = URI.create(resourceOf(SESSION_ID, "multivariant.m3u8"));

    var mediaPlaylistUri = multivariantUri.resolve(firstUriLine(fetchText(multivariantUri)));
    var mediaPlaylist = fetchText(mediaPlaylistUri);
    var initUri = mediaPlaylistUri.resolve(mapUri(mediaPlaylist));
    var segmentUri = mediaPlaylistUri.resolve(firstUriLine(mediaPlaylist));

    assertThat(fetchBytes(initUri)).isEqualTo(initData);
    assertThat(fetchBytes(segmentUri)).isEqualTo(segmentData);
  }

  // A fixed quality encodes one variant, the default variant, as its whole ladder.
  private StreamSession buildFixedQualitySession() {
    var session =
        defaultSessionBuilder()
            .registration(reg(SESSION_ID))
            .mediaProbe(defaultProbeBuilder().videoCodec("hevc").bitrate(8_000_000).build())
            .transcodeDecision(fullTranscodeDecision("h264"))
            .variants(
                List.of(
                    defaultVariantBuilder()
                        .width(1920)
                        .height(1080)
                        .videoBitrate(8_000_000L)
                        .label(StreamSession.defaultVariant())
                        .build()))
            .build();
    return withActiveVariantHandles(session);
  }

  private String fetchText(URI uri) throws Exception {
    return mockMvc
        .perform(get(uri))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private byte[] fetchBytes(URI uri) throws Exception {
    return mockMvc
        .perform(get(uri))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsByteArray();
  }

  private static String firstUriLine(String playlist) {
    return playlist.lines().filter(line -> !line.startsWith("#")).findFirst().orElseThrow();
  }

  private static String mapUri(String playlist) {
    var prefix = "#EXT-X-MAP:URI=\"";
    var line = playlist.lines().filter(l -> l.startsWith(prefix)).findFirst().orElseThrow();
    return line.substring(prefix.length(), line.length() - 1);
  }

  @Test
  @DisplayName("Should return 400 when segment name contains path traversal")
  void shouldReturn400WhenSegmentNameContainsPathTraversal() throws Exception {
    streamingService.setSession(buildSession());

    mockMvc
        .perform(get(STREAM_SESSION + "/{segmentName}", SESSION_ID, "..segment0.m4s"))
        .andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("Should serve the variant initialization segment when the variant exists")
  void shouldServeVariantInitializationSegmentWhenVariantExists() throws Exception {
    var session = buildAbrSession();
    streamingService.setSession(session);
    var initData = new byte[] {0x00, 0x00, 0x00, 0x20};
    segmentStore.addSegment(reg(SESSION_ID), "1080p/init.mp4", initData);

    var result =
        mockMvc
            .perform(get(STREAM_SESSION + "/{variantLabel}/init.mp4", SESSION_ID, "1080p"))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("video/mp4");
    assertThat(result.getResponse().getContentLength()).isEqualTo(initData.length);
    assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(initData);
  }

  @Test
  @DisplayName(
      "Should return 404 for the variant initialization segment when the variant is not found")
  void shouldReturn404ForVariantInitializationSegmentWhenVariantNotFound() throws Exception {
    streamingService.setSession(buildAbrSession());

    mockMvc
        .perform(get(STREAM_SESSION + "/{variantLabel}/init.mp4", SESSION_ID, "360p"))
        .andExpect(status().isNotFound())
        .andExpect(ANSWERED_BY_THE_CONTROLLER);
  }

  @Test
  @DisplayName("Should return 400 when variant label contains path traversal")
  void shouldReturn400WhenVariantLabelContainsPathTraversal() throws Exception {
    streamingService.setSession(buildAbrSession());

    mockMvc
        .perform(get(STREAM_SESSION + "/{variantLabel}/segment0.m4s", SESSION_ID, "..720p"))
        .andExpect(status().isBadRequest());
  }

  @ParameterizedTest(name = "{0} {1} with range [{2}] answers {3}")
  @CsvSource({
    "GET, source.mp4, , 200",
    "GET, source.mp4, bytes=0-1, 206",
    "GET, source.mp4, bytes=3-, 416",
    "GET, source.mov, , 404",
    "HEAD, source.mp4, , 200",
    "HEAD, source.mov, , 404"
  })
  @DisplayName("Should count each direct-play answer by its status when a request is answered")
  void shouldCountEachDirectPlayAnswerByItsStatusWhenRequestIsAnswered(
      String method, String resource, String range, int expectedStatus) throws Exception {
    startDirectPlay();
    var request =
        request(HttpMethod.valueOf(method), STREAM_SESSION + "/{resource}", SESSION_ID, resource)
            .param("t", "unit-token");
    if (range != null) {
      request.header(HttpHeaders.RANGE, range);
    }

    mockMvc.perform(request).andExpect(status().is(expectedStatus));

    assertThat(
            meterRegistry
                .get("streamarr.streaming.direct_play_requests")
                .tag("status", String.valueOf(expectedStatus))
                .counter()
                .count())
        .isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"GET", "HEAD"})
  @DisplayName("Should keep a direct play suspended when a request names another file extension")
  void shouldKeepADirectPlaySuspendedWhenARequestNamesAnotherFileExtension(String method)
      throws Exception {
    startDirectPlay();
    var directPlay = runtimeRegistry.findById(SESSION_ID).orElseThrow();
    directPlay.suspend();

    mockMvc
        .perform(
            request(HttpMethod.valueOf(method), STREAM_SESSION + "/source.mov", SESSION_ID)
                .param("t", "unit-token"))
        .andExpect(status().isNotFound());

    assertThat(directPlay.waitsForItsPlayer()).isTrue();
  }

  @Test
  @DisplayName("Should count the served bytes and close the source when the answer ends")
  void shouldCountTheServedBytesAndCloseTheSourceWhenTheAnswerEnds() throws Exception {
    startDirectPlay();

    mockMvc
        .perform(get(STREAM_SESSION + "/source.mp4", SESSION_ID).param("t", "unit-token"))
        .andExpect(status().isOk());

    assertThat(meterRegistry.get("streamarr.streaming.direct_play_bytes_served").counter().count())
        .isEqualTo(3);
    assertThat(meterRegistry.get("streamarr.streaming.direct_play_open_responses").gauge().value())
        .isZero();
  }

  private void startDirectPlay() {
    streamingService.addSession(
        directPlaySessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(SESSION_ID))
            .sourcePath(writeSource())
            .build());
  }

  private Path writeSource() {
    try {
      return Files.write(mediaRoot.resolve("movie.mp4"), new byte[] {1, 2, 3});
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  @DisplayName("Should hand the whole segment file to Tomcat when the connection supports sendfile")
  void shouldHandWholeSegmentFileToTomcatWhenConnectionSupportsSendfile(@TempDir Path segmentFolder)
      throws Exception {
    var store = storeSegmentLocally(segmentFolder, new byte[] {1, 2, 3, 4, 5});

    var result =
        overStore(store)
            .perform(segmentRequest().requestAttr(Globals.SENDFILE_SUPPORTED_ATTR, true))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("video/mp4");
    assertThat(result.getResponse().getHeader(HttpHeaders.CONTENT_LENGTH)).isEqualTo("5");
    assertThat(result.getResponse().getContentAsByteArray()).isEmpty();
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILENAME_ATTR))
        .isEqualTo(StreamSessionFolders.onlyIn(segmentFolder).resolve("segment0.m4s").toString());
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILE_START_ATTR)).isEqualTo(0L);
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILE_END_ATTR)).isEqualTo(5L);
  }

  @Test
  @DisplayName("Should hand one byte range of the segment file to Tomcat when a range is requested")
  void shouldHandOneByteRangeOfSegmentFileToTomcatWhenRangeIsRequested(@TempDir Path segmentFolder)
      throws Exception {
    var store = storeSegmentLocally(segmentFolder, new byte[] {1, 2, 3, 4, 5});

    var result =
        overStore(store)
            .perform(
                segmentRequest()
                    .header(HttpHeaders.RANGE, "bytes=1-3")
                    .requestAttr(Globals.SENDFILE_SUPPORTED_ATTR, true))
            .andExpect(status().isPartialContent())
            .andReturn();

    assertThat(result.getResponse().getHeader(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 1-3/5");
    assertThat(result.getResponse().getHeader(HttpHeaders.CONTENT_LENGTH)).isEqualTo("3");
    assertThat(result.getResponse().getContentAsByteArray()).isEmpty();
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILE_START_ATTR)).isEqualTo(1L);
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILE_END_ATTR)).isEqualTo(4L);
  }

  @Test
  @DisplayName("Should write the segment itself when the connection does not support sendfile")
  void shouldWriteSegmentItselfWhenConnectionDoesNotSupportSendfile(@TempDir Path segmentFolder)
      throws Exception {
    var segmentData = new byte[] {1, 2, 3, 4, 5};
    var store = storeSegmentLocally(segmentFolder, segmentData);

    var result = overStore(store).perform(segmentRequest()).andExpect(status().isOk()).andReturn();

    assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(segmentData);
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILENAME_ATTR)).isNull();
  }

  @Test
  @DisplayName("Should write the ranges itself when several byte ranges are requested")
  void shouldWriteRangesItselfWhenSeveralByteRangesAreRequested(@TempDir Path segmentFolder)
      throws Exception {
    var store = storeSegmentLocally(segmentFolder, new byte[] {1, 2, 3, 4, 5});

    var result =
        overStore(store)
            .perform(
                segmentRequest()
                    .header(HttpHeaders.RANGE, "bytes=0-0,2-2")
                    .requestAttr(Globals.SENDFILE_SUPPORTED_ATTR, true))
            .andExpect(status().isPartialContent())
            .andReturn();

    assertThat(result.getResponse().getContentType()).startsWith("multipart/byteranges");
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILENAME_ATTR)).isNull();
  }

  @Test
  @DisplayName("Should send no segment file when the segment is requested with HEAD")
  void shouldSendNoSegmentFileWhenSegmentIsRequestedWithHead(@TempDir Path segmentFolder)
      throws Exception {
    var store = storeSegmentLocally(segmentFolder, new byte[] {1, 2, 3, 4, 5});

    var result =
        overStore(store)
            .perform(
                request(HttpMethod.HEAD, STREAM_SESSION + "/segment0.m4s", SESSION_ID)
                    .requestAttr(Globals.SENDFILE_SUPPORTED_ATTR, true))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILENAME_ATTR)).isNull();
  }

  @Test
  @DisplayName("Should write the empty segment itself when the stored segment has no bytes")
  void shouldWriteEmptySegmentItselfWhenStoredSegmentHasNoBytes(@TempDir Path segmentFolder)
      throws Exception {
    var store = storeSegmentLocally(segmentFolder, new byte[0]);

    var result =
        overStore(store)
            .perform(segmentRequest().requestAttr(Globals.SENDFILE_SUPPORTED_ATTR, true))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILENAME_ATTR)).isNull();
  }

  @Test
  @DisplayName("Should answer 416 without a body when the requested range starts past the segment")
  void shouldAnswer416WithoutBodyWhenRequestedRangeStartsPastSegment(@TempDir Path segmentFolder)
      throws Exception {
    var store = storeSegmentLocally(segmentFolder, new byte[] {1, 2, 3, 4, 5});

    var result =
        overStore(store)
            .perform(
                segmentRequest()
                    .header(HttpHeaders.RANGE, "bytes=9-")
                    .requestAttr(Globals.SENDFILE_SUPPORTED_ATTR, true))
            .andExpect(status().isRequestedRangeNotSatisfiable())
            .andReturn();

    assertThat(result.getResponse().getHeader(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */5");
    assertThat(result.getResponse().getContentAsByteArray()).isEmpty();
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILENAME_ATTR)).isNull();
  }

  @Test
  @DisplayName("Should commit the answer's headers when the segment is handed to Tomcat")
  void shouldCommitAnswersHeadersWhenSegmentIsHandedToTomcat(@TempDir Path segmentFolder)
      throws Exception {
    var store = storeSegmentLocally(segmentFolder, new byte[] {1, 2, 3, 4, 5});

    var result =
        overStore(store)
            .perform(segmentRequest().requestAttr(Globals.SENDFILE_SUPPORTED_ATTR, true))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILENAME_ATTR)).isNotNull();
    assertThat(result.getResponse().isCommitted()).isTrue();
  }

  @Test
  @DisplayName("Should close the opened segment when the segment is handed to Tomcat")
  void shouldCloseOpenedSegmentWhenSegmentIsHandedToTomcat(@TempDir Path segmentFolder)
      throws Exception {
    var store =
        new OpenCountingStore(storeSegmentLocally(segmentFolder, new byte[] {1, 2, 3, 4, 5}));

    var result =
        overStore(store)
            .perform(segmentRequest().requestAttr(Globals.SENDFILE_SUPPORTED_ATTR, true))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILENAME_ATTR)).isNotNull();
    assertThat(store.openSegmentCount()).isZero();
  }

  // RFC 9110 section 14.1.2: a range without a last position runs to the representation's end.
  @Test
  @DisplayName("Should hand the rest of the segment to Tomcat when a range has no last position")
  void shouldHandRestOfSegmentToTomcatWhenRangeHasNoLastPosition(@TempDir Path segmentFolder)
      throws Exception {
    var store = storeSegmentLocally(segmentFolder, new byte[] {1, 2, 3, 4, 5});

    var result =
        overStore(store)
            .perform(
                segmentRequest()
                    .header(HttpHeaders.RANGE, "bytes=3-")
                    .requestAttr(Globals.SENDFILE_SUPPORTED_ATTR, true))
            .andExpect(status().isPartialContent())
            .andReturn();

    assertThat(result.getResponse().getHeader(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 3-4/5");
    assertThat(result.getResponse().getHeader(HttpHeaders.CONTENT_LENGTH)).isEqualTo("2");
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILE_START_ATTR)).isEqualTo(3L);
    assertThat(result.getRequest().getAttribute(Globals.SENDFILE_FILE_END_ATTR)).isEqualTo(5L);
  }

  private static MockHttpServletRequestBuilder segmentRequest() {
    return get(STREAM_SESSION + "/segment0.m4s", SESSION_ID);
  }

  private LocalSegmentStore storeSegmentLocally(Path segmentFolder, byte[] segmentData) {
    streamingService.setSession(buildSession());
    var store = new LocalSegmentStore(segmentFolder);
    store.acceptSegmentsOf(reg(SESSION_ID));
    store.storeSegment(reg(SESSION_ID), "segment0.m4s", segmentData);
    return store;
  }

  private MockMvc overStore(SegmentStore store) {
    return MockMvcBuilders.standaloneSetup(
            new StreamController(
                streamingService,
                playlistService,
                rigOver(store).coordinator(),
                new FakeAuthorizationService(this::boundIdentity, VALIDATED_TOKEN),
                directPlaySources(),
                directPlayMetrics,
                subtitleSegments(),
                new SubtitleLayerFiles(layerFileStore),
                missingStreamSessions))
        .build();
  }

  private AuthenticatedIdentity boundIdentity() {
    return defaultIdentityBuilder().streamSessionId(boundStreamSession.get()).build();
  }

  /** A subtitle document store that remembers each file that it opened for a subtitle layer. */
  private static final class RememberingDocumentStore extends SubtitleDocumentStore {

    private final List<FileChannel> opened = new CopyOnWriteArrayList<>();

    private RememberingDocumentStore(
        SubtitleProperties properties, FakeServerSettingsRepository serverSettings) {
      super(properties, serverSettings);
    }

    private List<FileChannel> openedFiles() {
      return List.copyOf(opened);
    }

    @Override
    public Optional<FileChannel> openFile(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
      var channel = super.openFile(folder, file);
      channel.ifPresent(opened::add);
      return channel;
    }
  }

  /** Opens segments through a local segment store and counts the ones not closed yet. */
  private static final class OpenCountingStore implements SegmentStore {

    private final LocalSegmentStore store;
    private final Set<StoredSegment> openSegments = ConcurrentHashMap.newKeySet();

    private OpenCountingStore(LocalSegmentStore store) {
      this.store = store;
    }

    private int openSegmentCount() {
      return openSegments.size();
    }

    @Override
    public Optional<StoredSegment> openSegment(
        StreamSessionRegistration registration, String segmentName) {
      return store.openSegment(registration, segmentName).map(this::counted);
    }

    // A local segment store opens file-backed segments; the counted one stays file-backed, so
    // the controller still hands it to Tomcat.
    private StoredSegment counted(StoredSegment opened) {
      var file = (FileBackedStoredSegment) opened;
      var counted =
          new FileBackedStoredSegment() {
            @Override
            public Path path() {
              return file.path();
            }

            @Override
            public long length() {
              return file.length();
            }

            @Override
            public InputStream newInputStream() {
              return file.newInputStream();
            }

            @Override
            public void close() {
              file.close();
              openSegments.remove(this);
            }
          };
      openSegments.add(counted);
      return counted;
    }

    @Override
    public boolean segmentExists(StreamSessionRegistration registration, String segmentName) {
      return store.segmentExists(registration, segmentName);
    }

    @Override
    public void acceptSegmentsOf(StreamSessionRegistration registration) {
      store.acceptSegmentsOf(registration);
    }

    @Override
    public PreparedSegment prepareSegment(
        StreamSessionRegistration registration, String segmentName) {
      return store.prepareSegment(registration, segmentName);
    }

    @Override
    public void deleteSegmentsOf(StreamSessionRegistration registration) {
      store.deleteSegmentsOf(registration);
    }
  }
}
