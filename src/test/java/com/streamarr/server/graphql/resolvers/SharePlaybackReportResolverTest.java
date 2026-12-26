package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProfileFixture.defaultProfileBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.netflix.graphql.dgs.DgsQueryExecutor;
import com.netflix.graphql.dgs.test.EnableDgsTest;
import com.streamarr.server.domain.playbackreport.PlayerFigures;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PictureSize;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudio;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudioOutput;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerBrowser;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerChannelLayout;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerDisplay;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerScreen;
import com.streamarr.server.domain.playbackreport.PlayerFigures.QualityStep;
import com.streamarr.server.domain.playbackreport.PlayerHdrMode;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakePlaybackReportRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.graphql.StreamarrDataFetcherExceptionHandler;
import com.streamarr.server.services.playbackreport.PlaybackReportNotifications;
import com.streamarr.server.services.playbackreport.PlaybackReportService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@EnableDgsTest
@SpringBootTest(
    classes = {
      PlaybackReportResolver.class,
      JacksonAutoConfiguration.class,
      StreamarrDataFetcherExceptionHandler.class,
      SharePlaybackReportResolverTest.FakePlaybackReports.class
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@DisplayName("Share Playback Report Resolver Tests")
class SharePlaybackReportResolverTest {

  private static final StartPlaybackSessionCommand START = startPlaybackBuilder().build();
  private static final String SHARE =
      """
      mutation($input: SharePlaybackReportInput!) {
        sharePlaybackReport(input: $input) {
          playbackReportId
          userErrors {
            __typename
            ... on MutationError { message }
            ... on InputMutationError { inputPath }
            ... on PlaybackReportNoteTooLongError { maximumLength }
          }
        }
      }
      """;

  @Autowired private DgsQueryExecutor executor;
  @Autowired private ObjectMapper mapper;
  @Autowired private FakePlaybackReportRepository repository;
  @Autowired private PlaybackSessionSnapshot playing;

  @TestConfiguration
  static class FakePlaybackReports {

    @Bean
    FakeAuthorizationService authorizationService() {
      return new FakeAuthorizationService(START.identity());
    }

    @Bean
    FakePlaybackReportRepository playbackReportRepository() {
      return new FakePlaybackReportRepository();
    }

    @Bean
    PlaybackSessionService playbackSessionService() {
      return playbackServiceBuilder(new FakeCreatingStreamingService()).build();
    }

    @Bean
    PlaybackSessionSnapshot playing(PlaybackSessionService playbackSessionService) {
      return acceptedPlayback(playbackSessionService.start(START));
    }

    @Bean
    PlaybackReportService playbackReportService(
        FakeAuthorizationService authorizationService,
        PlaybackSessionService playbackSessionService,
        FakePlaybackReportRepository repository) {
      var profiles = new FakeProfileRepository();
      profiles.save(defaultProfileBuilder().id(START.identity().profileId()).build());
      return new PlaybackReportService(
          authorizationService,
          profiles,
          playbackSessionService,
          repository,
          new PlaybackReportNotifications(
              new FakeUserAccountRepository(), profiles, repository, new CapturingEventPublisher()),
          Clock.systemUTC(),
          new CapturingEventPublisher());
    }
  }

  @Test
  @DisplayName("Should store every input figure and the note when a viewer shares a report")
  void shouldStoreEveryInputFigureAndTheNoteWhenAViewerSharesAReport() {
    var figures =
        mapper.readTree(
            """
            {
              "qualityStep": {"number": 2, "count": 3, "height": 1080, "bitrate": 8000000},
              "observedBitrate": 212000000.5, "bufferSeconds": 24.5, "droppedFrames": 4, "stalls": 1,
              "resolution": {"width": 1920, "height": 1081}, "videoCodec": "hvc1", "hdrMode": "HDR10",
              "audio": {
                "codec": "ec-3", "channels": 8, "dolbyAtmos": true,
                "channelLayout": {"floorChannels": 5, "lowFrequencyChannels": 1, "heightChannels": 2}
              },
              "display": {
                "width": 3840, "height": 2160, "hdrMode": "DOLBY_VISION", "refreshRate": 23.976,
                "dynamicRangeMatched": true, "frameRateMatched": false, "matchContentEnabled": true
              },
              "audioOutput": {"route": "HDMI", "channels": 6},
              "screen": {"width": 1728, "height": 1117, "pixelRatio": 2.0, "hdr": true},
              "browser": {"name": "Safari", "version": "18.4"}
            }
            """);

    var payload = share(Map.of("note", "Picture freezes.", "player", figures));

    assertThat(payload.path("userErrors").size()).as("%s", payload).isZero();
    var stored = storedReport(payload);
    assertThat(stored.note()).contains("Picture freezes.");
    assertThat(stored.streamSessionId())
        .isEqualTo(playing.currentFormatAttempt().streamSessionId());
    assertThat(stored.player())
        .isEqualTo(
            PlayerFigures.builder()
                .qualityStep(
                    Optional.of(
                        QualityStep.builder()
                            .number(2)
                            .count(3)
                            .height(OptionalInt.of(1080))
                            .bitrate(8_000_000)
                            .build()))
                .observedBitrate(OptionalDouble.of(212_000_000.5))
                .bufferSeconds(OptionalDouble.of(24.5))
                .droppedFrames(OptionalInt.of(4))
                .stalls(OptionalInt.of(1))
                .resolution(Optional.of(new PictureSize(1920, 1081)))
                .videoCodec(Optional.of("hvc1"))
                .hdrMode(Optional.of(PlayerHdrMode.HDR10))
                .audio(
                    Optional.of(
                        PlayerAudio.builder()
                            .codec("ec-3")
                            .channels(OptionalInt.of(8))
                            .channelLayout(Optional.of(new PlayerChannelLayout(5, 1, 2)))
                            .dolbyAtmos(Optional.of(true))
                            .build()))
                .display(
                    Optional.of(
                        PlayerDisplay.builder()
                            .width(OptionalInt.of(3840))
                            .height(OptionalInt.of(2160))
                            .hdrMode(Optional.of(PlayerHdrMode.DOLBY_VISION))
                            .refreshRate(OptionalDouble.of(23.976))
                            .dynamicRangeMatched(Optional.of(true))
                            .frameRateMatched(Optional.of(false))
                            .matchContentEnabled(Optional.of(true))
                            .build()))
                .audioOutput(Optional.of(new PlayerAudioOutput("HDMI", OptionalInt.of(6))))
                .screen(
                    Optional.of(
                        PlayerScreen.builder()
                            .width(1728)
                            .height(1117)
                            .pixelRatio(2)
                            .hdr(true)
                            .build()))
                .browser(Optional.of(new PlayerBrowser("Safari", "18.4")))
                .build());
  }

  @Test
  @DisplayName("Should store no figure when the client leaves every one out")
  void shouldStoreNoFigureWhenTheClientLeavesEveryOneOut() {
    var payload =
        share(
            Map.of(
                "player",
                Map.of(
                    "qualityStep", Map.of("number", 1, "count", 1, "bitrate", 1),
                    "audio", Map.of("codec", "aac"),
                    "display", Map.of(),
                    "audioOutput", Map.of("route", "HDMI"))));

    var player = storedReport(payload).player();
    assertThat(player.qualityStep().orElseThrow().height()).isEmpty();
    assertThat(player.audio().orElseThrow().channels()).isEmpty();
    assertThat(player.audio().orElseThrow().channelLayout()).isEmpty();
    assertThat(player.audio().orElseThrow().dolbyAtmos()).isEmpty();
    assertThat(player.audioOutput().orElseThrow().channels()).isEmpty();
    assertThat(player.droppedFrames()).isEmpty();
    assertThat(player.bufferSeconds()).isEmpty();
    assertThat(player.screen()).isEmpty();
  }

  @Test
  @DisplayName("Should name each malformed ID when a client sends several")
  void shouldNameEachMalformedIdWhenAClientSendsSeveral() {
    var payload =
        share(
            Map.of(
                "playbackSessionId", "no-id",
                "streamSessionId", "no-id",
                "submissionId", "no-id",
                "player", Map.of()));

    assertThat(payload.path("playbackReportId").isNull()).isTrue();
    assertThat(payload.path("userErrors"))
        .extracting(
            error -> error.path("__typename").asString(),
            error -> error.path("inputPath").toString())
        .containsExactly(
            tuple("InvalidIdError", "[\"playbackSessionId\"]"),
            tuple("InvalidIdError", "[\"streamSessionId\"]"),
            tuple("InvalidIdError", "[\"submissionId\"]"));
  }

  @Test
  @DisplayName("Should return the same report ID when the client resends a submission")
  void shouldReturnTheSameReportIdWhenTheClientResendsASubmission() {
    Map<String, Object> input =
        Map.of("submissionId", UUID.randomUUID().toString(), "player", Map.of());

    var first = share(input).path("playbackReportId").asString();
    var resent = share(input).path("playbackReportId").asString();

    assertThat(resent).isEqualTo(first);
  }

  @Test
  @DisplayName("Should name the note and each figure when all are out of range")
  void shouldNameTheNoteAndEachFigureWhenAllAreOutOfRange() {
    var figures =
        mapper.readTree(
            """
            {
              "qualityStep": {"number": 0, "count": 3, "bitrate": 1},
              "observedBitrate": -1, "bufferSeconds": -1, "droppedFrames": -1, "stalls": -1,
              "resolution": {"width": 0, "height": 1}, "videoCodec": "",
              "audio": {"codec": ""}, "display": {"width": 1}, "audioOutput": {"route": ""},
              "screen": {"width": 0, "height": 1, "pixelRatio": 1, "hdr": false},
              "browser": {"name": "", "version": "1"}
            }
            """);

    var payload = share(Map.of("note", "a".repeat(281), "player", figures));

    var errors = payload.path("userErrors");
    assertThat(errors.path(0).path("__typename").asString())
        .isEqualTo("PlaybackReportNoteTooLongError");
    assertThat(errors.path(0).path("maximumLength").asInt()).isEqualTo(280);
    assertThat(errors.path(0).path("message").asString())
        .isEqualTo("Shorten the note to 280 characters.");
    assertThat(errors)
        .extracting(error -> error.path("inputPath").toString())
        .containsExactly(
            "[\"note\"]",
            "[\"player\",\"qualityStep\"]",
            "[\"player\",\"observedBitrate\"]",
            "[\"player\",\"bufferSeconds\"]",
            "[\"player\",\"droppedFrames\"]",
            "[\"player\",\"stalls\"]",
            "[\"player\",\"resolution\"]",
            "[\"player\",\"videoCodec\"]",
            "[\"player\",\"audio\"]",
            "[\"player\",\"display\"]",
            "[\"player\",\"audioOutput\"]",
            "[\"player\",\"screen\"]",
            "[\"player\",\"browser\"]");
    assertThat(errors.path(1).path("__typename").asString()).isEqualTo("PlayerFigureInvalidError");
  }

  @Test
  @DisplayName("Should return the closed error when the viewer owns no such playback session")
  void shouldReturnTheClosedErrorWhenTheViewerOwnsNoSuchPlaybackSession() {
    var payload =
        share(Map.of("playbackSessionId", UUID.randomUUID().toString(), "player", Map.of()));

    assertThat(payload.at("/userErrors/0/__typename").asString())
        .isEqualTo("PlaybackSessionClosedError");
    assertThat(payload.at("/userErrors/0/message").asString())
        .isEqualTo(
            "This playback has ended, so the report can't be shared. Play the video again to share a"
                + " new one.");
  }

  @Test
  @DisplayName("Should say that the limit is reached when the Profile shared twenty reports today")
  void shouldSayThatTheLimitIsReachedWhenTheProfileSharedTwentyReportsToday() {
    IntStream.range(0, 20)
        .forEach(_ ->
            repository.save(newReportBuilder().profileId(START.identity().profileId()).build()));

    var payload = share(Map.of("player", Map.of()));

    assertThat(payload.path("playbackReportId").isNull()).isTrue();
    assertThat(payload.at("/userErrors/0/__typename").asString())
        .isEqualTo("PlaybackReportLimitReachedError");
    assertThat(payload.at("/userErrors/0/message").asString())
        .isEqualTo(
            "This Profile has shared twenty playback reports in the last 24 hours. Try again later.");
  }

  private StoredPlaybackReport storedReport(JsonNode payload) {
    var id = payload.path("playbackReportId").asString();
    return repository.findById(UUID.fromString(id)).orElseThrow();
  }

  /** Shares a report about the current format attempt, with {@code fields} in place of its own. */
  private JsonNode share(Map<String, Object> fields) {
    var input = new HashMap<String, Object>();
    input.put("playbackSessionId", playing.playbackSessionId().toString());
    input.put("streamSessionId", playing.currentFormatAttempt().streamSessionId().toString());
    input.put("submissionId", UUID.randomUUID().toString());
    input.putAll(fields);
    Map<String, Object> variables = Map.of("input", mapper.convertValue(input, Map.class));
    var response =
        mapper.<JsonNode>valueToTree(executor.execute(SHARE, variables).toSpecification());
    assertThat(response.has("errors")).as("%s", response).isFalse();
    return response.at("/data/sharePlaybackReport");
  }
}
