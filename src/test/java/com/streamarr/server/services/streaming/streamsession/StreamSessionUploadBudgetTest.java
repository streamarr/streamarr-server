package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.directPlayDeclarationBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.directPlayableProbeWithAudioIn;
import static com.streamarr.server.fixtures.StreamSessionFixture.copyLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlayCommand;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.encodedSourceProbe;
import static com.streamarr.server.services.streaming.streamsession.StreamSessionServiceRig.streamingProperties;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.ServerSettings;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.KeyframeIntervalCounts;
import com.streamarr.server.domain.streaming.MeasuredStream;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamMeasurementSource;
import com.streamarr.server.domain.streaming.StreamMeasurements;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamMeasurementFixture;
import com.streamarr.server.fixtures.SubtitleProbeFixture;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playbacksession.SwitchPlaybackAudioTrackCommand;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Stream Session Upload Budget Tests")
class StreamSessionUploadBudgetTest {

  private static final List<String> THE_COPY_AND_ITS_LOWER_VARIANTS =
      List.of("stream.m3u8", "720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final FakeMediaFileContainerInfoRepository probeResults = rig.probeResults();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry = rig.runtimeRegistry();
  private final SimpleMeterRegistry meters = rig.meters();
  private final StreamSessionService service = rig.service();
  private final SegmentDeliveryCoordinator coordinator = rig.coordinator();
  private final ProducerLifecycleService producerLifecycle = rig.producerLifecycle();
  private ServerUploadBudget uploadBudget = rig.uploadBudget();

  @Test
  @DisplayName("Should list every variant when the upload budget is off")
  void shouldListEveryVariantWhenTheUploadBudgetIsOff() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should list only the variants below the first-listed variant that fit when the first-listed"
          + " variant would take the active streams over the upload budget")
  void shouldListOnlyTheVariantsThatFitWhenTheFirstListedVariantWouldTakeStreamsOverTheBudget() {
    // Streams get 80% of 8 Mb/s, 6.4 Mb/s. The active copy's 5 Mb/s average leaves 1.4 Mb/s, room
    // for 360p (0.925 Mb/s) and not for the encode's first-listed 480p (1.625 Mb/s).
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should leave out every variant that does not fit the upload budget when another stream is"
          + " active")
  void shouldLeaveOutEveryVariantThatDoesNotFitTheUploadBudgetWhenAnotherStreamIsActive() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the active copy's 5 Mb/s average: 480p (1.625 Mb/s
    // average) fits, and 720p (3.125 Mb/s) and 1080p (5.125 Mb/s) do not.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(10);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName("Should keep the lowest variant when no variant fits the upload budget")
  void shouldKeepTheLowestVariantWhenNoVariantFitsTheUploadBudget() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should list the copy, Original's only variant, when the copy does not fit the upload budget")
  void shouldListTheCopyOriginalsOnlyVariantWhenTheCopyDoesNotFitTheUploadBudget() {
    // 80% of 1 Mb/s leaves nothing beside the active copy's 5 Mb/s average, but Original lists no
    // other variant beside its copy, so the copy is the lowest variant and stays.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);

    var session =
        createSession(
            seedMediaFile().getId(),
            UUID.randomUUID(),
            StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build());

    assertThat(listedVariants(session)).containsExactly("stream.m3u8");
    assertThat(withheldVariants()).isZero();
  }

  @Test
  @DisplayName(
      "Should list only the copy's lower variants that fit when the copy would take the active"
          + " streams over the upload budget")
  void shouldListOnlyTheCopysLowerVariantsThatFitWhenTheCopyWouldTakeActiveStreamsOverTheBudget() {
    // Streams get 80% of 11 Mb/s, 8.8 Mb/s. The active copy counts at its 5 Mb/s average, which
    // leaves 3.8 Mb/s: the next copy (5 Mb/s) does not fit, and its 720p variant (3.125 Mb/s
    // average) does.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(11);

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(listedVariants(session))
        .containsExactly("720p/stream.m3u8", "480p/stream.m3u8", "360p/stream.m3u8");
  }

  // A stream URL keeps the lower variants that the server chose before it measured the copy. The
  // other copy leaves 0.6 of 5.6 Mb/s, room for this copy's 0.5 and not for the 0.8 of 360p.
  @Test
  @DisplayName(
      "Should list only the copy when it fits the upload budget and none of its lower variants do")
  void shouldListOnlyTheCopyWhenItFitsTheUploadBudgetAndNoneOfItsLowerVariantsDo() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(7);
    var session =
        copyLadderSessionBuilder()
            .mediaProbe(defaultProbeBuilder().bitrate(500_000).build())
            .build();

    assertThat(service.startAgain(session)).isTrue();

    assertThat(listedVariants(session)).containsExactly("stream.m3u8");
  }

  // The other copy leaves 1.4 of 6.4 Mb/s, room for 360p. At the lower speed it leaves 0.6 of 5.6,
  // less than the 0.8 of 360p. This copy counts at its audio alone, so it seems to fit.
  @Test
  @DisplayName(
      "Should list every variant when none of the lower variants of a copy with an unknown bitrate"
          + " fits the upload budget")
  void shouldListEveryVariantWhenNoLowerVariantOfACopyWithAnUnknownBitrateFitsTheUploadBudget() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createACopyWithAnUnknownBitrate();
    assertThat(listedVariants(session)).containsExactly("stream.m3u8", "360p/stream.m3u8");

    setInternetUploadMegabitsPerSecond(7);

    assertThat(listedVariants(session)).containsExactlyElementsOf(THE_COPY_AND_ITS_LOWER_VARIANTS);
  }

  // The other copy leaves room for 360p, but every job slot is taken.
  @Test
  @DisplayName(
      "Should list every variant when no lower variant of a copy with an unknown bitrate that fits"
          + " the upload budget can start")
  void shouldListEveryVariantWhenNoLowerVariantOfACopyWithAnUnknownBitrateCanStart() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(8);
    var session = createACopyWithAnUnknownBitrate();
    assertThat(listedVariants(session)).containsExactly("stream.m3u8", "360p/stream.m3u8");

    transcodeExecutor.limitJobSlots(0);

    assertThat(listedVariants(session)).containsExactlyElementsOf(THE_COPY_AND_ITS_LOWER_VARIANTS);
  }

  private StreamSession createACopyWithAnUnknownBitrate() {
    probeResults.setDefaultProbe(defaultProbeBuilder().bitrate(0).build());
    return createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
  }

  @Test
  @DisplayName(
      "Should count another stream session at the variant that its player requests when that is not"
          + " its first-listed variant")
  void shouldCountAnotherStreamAtItsRequestedVariantWhenThatIsNotItsFirstListedVariant() {
    // The other player downloads 360p (0.925 Mb/s), so 80% of 4 Mb/s leaves 2.275 Mb/s, room for
    // 480p (1.625 Mb/s). Counted at its first-listed 480p, the other stream session would leave
    // 1.575 Mb/s, and only 360p would stay.
    storeFirstSegmentsAsEachLadderVariantStarts();
    var other = createEncodeSession();
    assertThat(coordinator.deliver(other.getRegistration(), "360p", "360p/segment0.m4s"))
        .isInstanceOf(SegmentDelivery.Ready.class);
    setInternetUploadMegabitsPerSecond(4);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count a direct-play stream session at its probed average bitrate when the bitrate"
          + " scan has not run")
  void shouldCountADirectPlayAtItsProbedAverageBitrateWhenTheBitrateScanHasNotRun() {
    // Direct play sends the source file at its probed 5 Mb/s average, so 80% of 9 Mb/s leaves
    // 2.2 Mb/s, room for 480p (1.625 Mb/s) and not for 720p (3.125 Mb/s). Headroom would make the
    // direct play count at 6 Mb/s and leave no room for 480p.
    probeResults.setDefaultProbe(directPlayableProbe());
    accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    setInternetUploadMegabitsPerSecond(9);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count no other stream against the upload budget when the only other stream session is"
          + " suspended")
  void shouldCountNoOtherStreamAgainstTheUploadBudgetWhenTheOnlyOtherOneIsSuspended() {
    var suspended = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    // 80% of 7 Mb/s is 5.6 Mb/s, room for 480p's 1.625 Mb/s average only while the suspended
    // copy's 5 Mb/s counts nothing.
    producerLifecycle.suspendIfLastAccessedBefore(suspended.getRegistration(), Instant.MAX);
    setInternetUploadMegabitsPerSecond(7);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should list every variant for a stream session that its client reached over the local"
          + " network when the upload budget leaves less than its lowest variant")
  void shouldListEveryVariantForALocalNetworkStreamSessionWhenTheBudgetLeavesLessThanItsLowest() {
    // 80% of 1 Mb/s leaves nothing beside the active copy's 5 Mb/s average, which would leave only
    // 360p for a stream session counted against the budget.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);
    probeResults.setDefaultProbe(encodedSourceProbe());

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .networkRoute(NetworkRoute.LOCAL_NETWORK)
                    .build()));

    assertThat(listedVariants(session))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count no other stream against the upload budget when the client of the only other"
          + " stream session reached the server over the local network")
  void shouldCountNoOtherStreamAgainstTheBudgetWhenTheOnlyOtherClientUsesTheLocalNetwork() {
    // 80% of 7 Mb/s is 5.6 Mb/s, room for 480p's 1.625 Mb/s average only while the other copy's
    // 5 Mb/s counts nothing.
    accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .networkRoute(NetworkRoute.LOCAL_NETWORK)
                .build()));
    setInternetUploadMegabitsPerSecond(7);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count no other stream against the upload budget when the only other stream session is"
          + " a direct play over the local network")
  void shouldCountNoOtherStreamAgainstTheBudgetWhenTheOnlyOtherOneIsALocalNetworkDirectPlay() {
    // The direct play's 5 Mb/s source would leave 0.6 Mb/s of the 5.6 Mb/s share if it counted,
    // less than 480p's 1.625 Mb/s average.
    probeResults.setDefaultProbe(directPlayableProbe());
    accepted(
        service.createSession(
            directPlayCommand(seedMediaFile().getId())
                .networkRoute(NetworkRoute.LOCAL_NETWORK)
                .build()));
    setInternetUploadMegabitsPerSecond(7);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo("480p/stream.m3u8");
  }

  @ParameterizedTest
  @CsvSource({"LOCAL_NETWORK, 480p/stream.m3u8", "INTERNET, 360p/stream.m3u8"})
  @DisplayName(
      "Should count a stream session by the network route that its client attested when it starts"
          + " again")
  void shouldCountAStreamSessionByItsAttestedNetworkRouteWhenItStartsAgain(
      NetworkRoute route, String firstListed) {
    // 80% of 7 Mb/s is 5.6 Mb/s, room for 480p's 1.625 Mb/s average only while the other copy's
    // 5 Mb/s counts nothing.
    setInternetUploadMegabitsPerSecond(7);
    assertThat(service.startAgain(defaultSessionBuilder().networkRoute(route).build())).isTrue();

    var session = createEncodeSession();

    assertThat(listedVariants(session)).first().isEqualTo(firstListed);
  }

  // ADR 0104: the stream sessions of one playback session do not compete for the upload budget.
  @Test
  @DisplayName(
      "Should start and list the variants that fit beside no other stream when an audio track switch"
          + " replaces a direct play that would leave room for the lowest variant alone")
  void shouldStartAndListTheVariantsThatFitAloneWhenATrackSwitchReplacesADirectPlay() {
    // 80% of 8 Mb/s holds every variant, but only 360p fits beside the direct play's 5 Mb/s. The
    // second audio track runs past the video, so HLS encodes the video up to that track's end.
    probeResults.setDefaultProbe(directPlayableProbeWhoseSecondAudioTrackRunsPastTheVideo());
    setInternetUploadMegabitsPerSecond(8);
    var playback = logicalPlayback();
    var command =
        logicalStart()
            .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
            .capabilityDeclaration(
                directPlayDeclarationBuilder().selectsAudioTrackInDirectPlay(false).build())
            .build();
    var directPlay = accepted(playback.start(command));
    assertThat(directPlay.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY));

    var switched =
        accepted(
            playback.switchAudioTrack(
                SwitchPlaybackAudioTrackCommand.builder()
                    .playbackSessionId(directPlay.playbackSessionId())
                    .streamSessionId(directPlay.currentFormatAttempt().streamSessionId())
                    .identity(command.identity())
                    .audioTrackPosition(1)
                    .position(Duration.ZERO)
                    .build()));

    assertThat(transcodeExecutor.getStartedRequests())
        .extracting(TranscodeRequest::variantLabel)
        .containsExactly("480p");
    assertThat(switched.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(listedVariants(ready.session()))
                    .containsExactly(
                        "480p/stream.m3u8",
                        "1080p/stream.m3u8",
                        "720p/stream.m3u8",
                        "360p/stream.m3u8"));
  }

  private static MediaProbe directPlayableProbeWhoseSecondAudioTrackRunsPastTheVideo() {
    var videoEnd = Duration.ofMinutes(120);
    var lastEnd = videoEnd.plusSeconds(20);
    var ends = List.of(videoEnd, videoEnd, lastEnd);
    var streams =
        directPlayableProbeWithAudioIn("eng", "fra").streams().stream()
            .map(
                stream -> stream.toBuilder().endTime(Optional.of(ends.get(stream.index()))).build())
            .toList();
    return directPlayableProbeBuilder().duration(lastEnd).streams(streams).build();
  }

  @Test
  @DisplayName(
      "Should list every variant when only another stream session of the same playback session would"
          + " take the streams over the upload budget")
  void shouldListEveryVariantWhenOnlyTheSamePlaybackSessionsOtherStreamWouldExceedTheBudget() {
    // A track switch keeps the replaced stream session until the new one started. The player can
    // read the old one's playlist again meanwhile. 80% of 8 Mb/s holds each of the two alone.
    var playbackSessionId = UUID.randomUUID();
    probeResults.setDefaultProbe(encodedSourceProbe());
    var replaced = createSessionOf(playbackSessionId);
    probeResults.setDefaultProbe(defaultProbeBuilder().build());
    createSessionOf(playbackSessionId);

    setInternetUploadMegabitsPerSecond(8);

    assertThat(listedVariants(replaced))
        .containsExactly(
            "480p/stream.m3u8", "1080p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  // ADR 0104: the server counts only the stream session with the highest average of each playback
  // session.
  @Test
  @DisplayName(
      "Should keep a variant that fits beside the higher average of another playback session's two"
          + " stream sessions when it does not fit beside both")
  void shouldKeepAVariantThatFitsBesideTheHigherOfTwoAveragesWhenItDoesNotFitBesideBoth() {
    // The copy's 5 Mb/s leaves 2.2 Mb/s of the 7.2 Mb/s share, room for 480p (1.625 Mb/s) and not
    // for 720p (3.125 Mb/s). The encode's 1.625 Mb/s would leave room for 720p, and both together
    // for 360p alone.
    var playbackSessionId = UUID.randomUUID();
    createSessionOf(playbackSessionId);
    probeResults.setDefaultProbe(encodedSourceProbe());
    createSessionOf(playbackSessionId);
    setInternetUploadMegabitsPerSecond(9);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count the running stream session of another playback session when its suspended one"
          + " has the higher average")
  void shouldCountTheRunningStreamOfAnotherPlaybackSessionWhenItsSuspendedOneHasTheHigherAverage() {
    // The running encode's 1.625 Mb/s leaves 4.775 Mb/s of the 6.4 Mb/s share, room for 720p
    // (3.125 Mb/s) and not for 1080p (5.125 Mb/s). The suspended copy's 5 Mb/s would leave room for
    // 360p alone, and a playback session that counts nothing would leave room for 1080p.
    var playbackSessionId = UUID.randomUUID();
    var suspended = createSessionOf(playbackSessionId);
    producerLifecycle.suspendIfLastAccessedBefore(suspended.getRegistration(), Instant.MAX);
    probeResults.setDefaultProbe(encodedSourceProbe());
    createSessionOf(playbackSessionId);
    setInternetUploadMegabitsPerSecond(8);

    var session = createEncodeSession();

    assertThat(listedVariants(session))
        .containsExactly("480p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count the streams of the other playback sessions together against the upload budget"
          + " when more than one plays")
  void shouldCountTheOtherPlaybackSessionsStreamsTogetherWhenMoreThanOnePlays() {
    // The copy's 5 Mb/s and the other encode's 1.625 Mb/s leave 2.175 Mb/s of the 8.8 Mb/s share,
    // room for 480p (1.625 Mb/s) and not for 720p (3.125 Mb/s), which would fit beside either one.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    createEncodeSession();
    setInternetUploadMegabitsPerSecond(11);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  private StreamSession createSessionOf(UUID playbackSessionId) {
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .playbackSessionId(playbackSessionId)
                .build()));
  }

  @Test
  @DisplayName("Should direct-play when the upload budget leaves no room for the source")
  void shouldDirectPlayWhenTheUploadBudgetLeavesNoRoomForTheSource() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(1);
    probeResults.setDefaultProbe(directPlayableProbe());

    var session =
        accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  @Test
  @DisplayName("Should report that no stream session counts when the upload budget is off")
  void shouldReportThatNoStreamSessionCountsWhenTheUploadBudgetIsOff() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(uploadBudget.useOf(session)).isEqualTo(UploadBudgetUse.BUDGET_OFF);
  }

  @Test
  @DisplayName(
      "Should report that an active stream session over the internet counts when the upload budget"
          + " is on")
  void shouldReportThatAnActiveInternetStreamSessionCountsWhenTheUploadBudgetIsOn() {
    setInternetUploadMegabitsPerSecond(20);

    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    assertThat(uploadBudget.useOf(session)).isEqualTo(UploadBudgetUse.COUNTED);
  }

  @Test
  @DisplayName(
      "Should report that a stream session reached over the local network does not count, even when"
          + " the upload budget is off")
  void shouldReportThatALocalNetworkStreamSessionDoesNotCountEvenWhenTheBudgetIsOff() {
    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                    .networkRoute(NetworkRoute.LOCAL_NETWORK)
                    .build()));

    assertThat(uploadBudget.useOf(session)).isEqualTo(UploadBudgetUse.LOCAL_NETWORK_ATTESTED);
  }

  @Test
  @DisplayName("Should report that a stream session does not count when it is suspended")
  void shouldReportThatAStreamSessionDoesNotCountWhenItIsSuspended() {
    setInternetUploadMegabitsPerSecond(20);
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());

    producerLifecycle.suspendIfLastAccessedBefore(session.getRegistration(), Instant.MAX);

    assertThat(uploadBudget.useOf(session)).isEqualTo(UploadBudgetUse.SUSPENDED);
  }

  @Test
  @DisplayName(
      "Should report the same active stream sessions by network route and the same total average"
          + " bitrate of the internet streams when the upload budget turns on")
  void shouldReportTheSameActiveStreamsAndInternetBitrateWhenTheUploadBudgetTurnsOn() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    accepted(
        service.createSession(
            createStreamSessionCommandBuilder(seedMediaFile().getId(), UUID.randomUUID())
                .networkRoute(NetworkRoute.LOCAL_NETWORK)
                .build()));
    var suspended = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    producerLifecycle.suspendIfLastAccessedBefore(suspended.getRegistration(), Instant.MAX);

    // Only the active copy over the internet sends over the internet upload, at its 5 Mb/s
    // average. The suspended stream session is not active, so no gauge counts it.
    assertThat(internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(activeStreams("internet")).isOne();
    assertThat(activeStreams("local_network")).isOne();

    setInternetUploadMegabitsPerSecond(20);

    assertThat(internetStreamsBitrate()).isEqualTo(5_000_000);
    assertThat(activeStreams("internet")).isOne();
    assertThat(activeStreams("local_network")).isOne();
  }

  @Test
  @DisplayName("Should report every upload budget gauge when the server settings cannot be read")
  void shouldReportEveryUploadBudgetGaugeWhenTheServerSettingsCannotBeRead() {
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var withoutStoredSettings = new FakeServerSettingsRepository();
    withoutStoredSettings.deleteAll();
    var isolatedMeters = new SimpleMeterRegistry();
    // The gauges refer to the budget weakly, so the field keeps it until the test ends.
    uploadBudget =
        ServerUploadBudget.builder()
            .serverSettings(
                new ServerSettingsService(
                    new FakeAuthorizationService(
                        AuthenticatedIdentityFixture.accountScopedBuilder().build()),
                    withoutStoredSettings,
                    _ -> {}))
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(producerLifecycle)
            .otherInstances(Map::of)
            .properties(streamingProperties())
            .meterRegistry(isolatedMeters)
            .build();

    // A gauge whose read fails reports NaN, as one that read the missing settings row would. The
    // three gauges are the active streams over the internet and over the local network, and the
    // internet streams' total average bitrate; no gauge repeats the setting.
    assertThat(isolatedMeters.getMeters())
        .filteredOn(Gauge.class::isInstance)
        .extracting(meter -> ((Gauge) meter).value())
        .containsExactlyInAnyOrder(1.0, 0.0, 5_000_000.0);
  }

  @Test
  @DisplayName(
      "Should leave out variants by the upload budget that it read when a ServerAdmin turns the"
          + " budget off while the server builds the playlist")
  void shouldLeaveOutVariantsByTheBudgetThatItReadWhenAServerAdminTurnsItOffDuringThePlaylist() {
    // 8 Mb/s leaves room for 360p alone beside the active copy. Without the copy's 5 Mb/s, the same
    // 6.4 Mb/s share would hold every variant.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var session = createEncodeSession();
    uploadBudget =
        ServerUploadBudget.builder()
            .serverSettings(
                new ServerSettingsService(
                    new FakeAuthorizationService(
                        AuthenticatedIdentityFixture.accountScopedBuilder().build()),
                    new UploadBudgetTurnedOffAfterOneRead(8),
                    _ -> {}))
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(producerLifecycle)
            .otherInstances(Map::of)
            .properties(streamingProperties())
            .meterRegistry(new SimpleMeterRegistry())
            .build();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  private static final class UploadBudgetTurnedOffAfterOneRead
      extends FakeServerSettingsRepository {

    private boolean read;

    private UploadBudgetTurnedOffAfterOneRead(int megabitsPerSecond) {
      super.findAll().getFirst().setInternetUploadMegabitsPerSecond(megabitsPerSecond);
    }

    @Override
    public List<ServerSettings> findAll() {
      if (read) {
        super.findAll().getFirst().setInternetUploadMegabitsPerSecond(null);
      }

      read = true;
      return super.findAll();
    }
  }

  @Test
  @DisplayName(
      "Should count each variant that the upload budget leaves out when the server serves a"
          + " playlist")
  void shouldCountEachVariantThatTheUploadBudgetLeavesOutWhenTheServerServesAPlaylist() {
    // 80% of 10 Mb/s leaves 3 Mb/s beside the active copy, which leaves out 1080p and 720p.
    createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    setInternetUploadMegabitsPerSecond(10);
    var session = createEncodeSession();
    assertThat(withheldVariants()).isZero();

    listedVariants(session);

    assertThat(withheldVariants()).isEqualTo(2);
  }

  @ParameterizedTest(name = "container bitrate {0} b/s")
  @ValueSource(longs = {0, 10_000_000})
  @DisplayName(
      "Should count a direct-play stream session at its measured average when the bitrate scan has"
          + " run")
  void shouldCountADirectPlayAtItsMeasuredAverageWhenTheBitrateScanHasRun(long containerBitrate) {
    // The scan measured 4,500,000,000 bytes over 2 hours, a 5 Mb/s average. 80% of 9 Mb/s leaves
    // 2.2 Mb/s, room for 480p (1.625 Mb/s). An unknown container bitrate would leave room for every
    // variant, and a 10 Mb/s one only for the lowest.
    measureAtFiveMegabits(directPlayableProbeBuilder().bitrate(containerBitrate).build());
    accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    setInternetUploadMegabitsPerSecond(9);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @ParameterizedTest(name = "container bitrate {0} b/s")
  @ValueSource(longs = {0, 10_000_000})
  @DisplayName("Should count a copy at its measured average when the bitrate scan has run")
  void shouldCountACopyAtItsMeasuredAverageWhenTheBitrateScanHasRun(long containerBitrate) {
    // ADR 0104: a copy counts at its measured average, 5 Mb/s here. 80% of 9 Mb/s leaves 2.2 Mb/s,
    // room for 480p (1.625 Mb/s). An unknown container bitrate would leave room for every variant,
    // and a 10 Mb/s one only for the lowest.
    measureAtFiveMegabits(defaultProbeBuilder().bitrate(containerBitrate).build());
    var copy = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    assertThat(copy.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    setInternetUploadMegabitsPerSecond(9);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("480p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should keep only the lowest variant when a direct-play stream session's measured average is"
          + " too large to count")
  void shouldKeepOnlyTheLowestVariantWhenADirectPlaysMeasuredAverageIsTooLargeToCount() {
    // A worker may report these sizes for a damaged file. Over the source's 1 ms they average more
    // bits per second than a long holds. A failed count would fail every other viewer's playlist.
    measure(
        directPlayableProbeBuilder().bitrate(0).duration(Duration.ofMillis(1)).build(),
        largestMeasuredStream(0),
        largestMeasuredStream(1));
    var directPlay =
        accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    assertThat(directPlay.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    setInternetUploadMegabitsPerSecond(10_000);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should keep only the lowest variant when the averages of two direct plays are too large to"
          + " add up")
  void shouldKeepOnlyTheLowestVariantWhenTwoDirectPlaysAreTooLargeToAddUp() {
    measure(
        directPlayableProbeBuilder().bitrate(0).duration(Duration.ofMillis(1)).build(),
        largestMeasuredStream(0),
        largestMeasuredStream(1));
    accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    setInternetUploadMegabitsPerSecond(10_000);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count a direct-play stream session at its container bitrate when the bitrate scan did"
          + " not measure every video stream")
  void shouldCountADirectPlayAtItsContainerBitrateWhenTheScanDidNotMeasureEveryVideoStream() {
    // Direct play also sends the second video stream. Counted at its 10 Mb/s container bitrate, it
    // leaves nothing of 80% of 11 Mb/s.
    var unmeasured = ProbeFixture.videoStreamBuilder(directPlayableProbe()).index(2).build();
    directPlayWithTwoMeasuredStreams(measuredStreamsAnd(unmeasured).build());
    setInternetUploadMegabitsPerSecond(11);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count a direct-play stream session at its measured average when the bitrate scan"
          + " measured every video stream but no subtitle stream")
  void shouldCountADirectPlayAtItsMeasuredAverageWhenTheScanMeasuredNoSubtitleStream() {
    // ADR 0104 asks for measurements of every video stream. Counted at the measured 5 Mb/s, the
    // direct play leaves 3.8 Mb/s of 80% of 11 Mb/s.
    directPlayWithTwoMeasuredStreams(
        measuredStreamsAnd(SubtitleProbeFixture.subtitleStream(2, "subrip", "en")).build());
    setInternetUploadMegabitsPerSecond(11);

    var session = createEncodeSession();

    assertThat(listedVariants(session))
        .containsExactly("480p/stream.m3u8", "720p/stream.m3u8", "360p/stream.m3u8");
  }

  @Test
  @DisplayName(
      "Should count a direct-play stream session at its container bitrate when its source lasts"
          + " less than a millisecond")
  void shouldCountADirectPlayAtItsContainerBitrateWhenItsSourceLastsLessThanAMillisecond() {
    // The measured average divides by whole milliseconds. A failed count would fail the playlists
    // of every other viewer.
    var subtitles = SubtitleProbeFixture.subtitleStream(2, "subrip", "en");
    directPlayWithTwoMeasuredStreams(
        measuredStreamsAnd(subtitles).duration(Duration.ofNanos(500_000)).build());
    setInternetUploadMegabitsPerSecond(11);

    var session = createEncodeSession();

    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  private static MediaProbe.MediaProbeBuilder measuredStreamsAnd(StreamInfo third) {
    return directPlayableProbeBuilder()
        .bitrate(10_000_000L)
        .streams(
            List.of(
                ProbeFixture.videoStreamBuilder(directPlayableProbe()).build(),
                ProbeFixture.audioStreamBuilder("aac").index(1).channels(OptionalInt.of(2)).build(),
                third));
  }

  private void directPlayWithTwoMeasuredStreams(MediaProbe source) {
    measureAtFiveMegabits(source);
    var directPlay =
        accepted(service.createSession(directPlayCommand(seedMediaFile().getId()).build()));
    assertThat(directPlay.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
  }

  // The scan measured 4.5 Mb/s of video and 0.5 Mb/s of audio over 2 hours in the source's first
  // two streams.
  private void measureAtFiveMegabits(MediaProbe source) {
    measure(
        source,
        StreamMeasurementFixture.measuredStreamBuilder(0, 4_050_000_000L)
            .measuredDuration(7_200_000)
            .build(),
        StreamMeasurementFixture.measuredStreamBuilder(1, 450_000_000L)
            .measuredDuration(7_200_000)
            .build());
  }

  private void measure(MediaProbe source, MeasuredStream... streams) {
    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbeBuilder(source)
            .streamMeasurements(
                Optional.of(
                    new StreamMeasurements(StreamMeasurementSource.SAMPLE_TABLE, List.of(streams))))
            .build());
  }

  // As many keyframe intervals as a worker may report for a file by default, each at the most bytes
  // that one interval can hold.
  private static MeasuredStream largestMeasuredStream(int streamIndex) {
    var intervalBytes = KeyframeIntervalCounts.ofUnsigned(150_000, _ -> (int) 0xFFFF_FFFFL);
    return StreamMeasurementFixture.measuredStreamBuilder(streamIndex, 1)
        .measuredBytes(intervalBytes.total())
        .keyframeIntervalBytes(intervalBytes)
        .keyframeIntervalPacketCounts(KeyframeIntervalCounts.ofUnsigned(150_000, _ -> 1))
        .measuredDuration(1)
        .build();
  }

  private double internetStreamsBitrate() {
    return meters.get("streamarr.streaming.internet_streams_bitrate").gauge().value();
  }

  private double activeStreams(String networkRoute) {
    return meters
        .get("streamarr.streaming.active_streams")
        .tag("network_route", networkRoute)
        .gauge()
        .value();
  }

  private static MediaProbe directPlayableProbe() {
    return directPlayableProbeBuilder().build();
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private StreamSession createEncodeSession() {
    return rig.createEncodeSession();
  }

  private PlaybackSessionService logicalPlayback() {
    return rig.logicalPlayback();
  }

  private StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder logicalStart() {
    return rig.logicalStart();
  }

  private void storeFirstSegmentsAsEachLadderVariantStarts() {
    rig.storeFirstSegmentsAsEachLadderVariantStarts();
  }

  private void setInternetUploadMegabitsPerSecond(int megabitsPerSecond) {
    rig.setInternetUploadMegabitsPerSecond(megabitsPerSecond);
  }

  private List<String> listedVariants(StreamSession session) {
    return StreamSessionServiceRig.listedVariants(session, uploadBudget);
  }

  private double withheldVariants() {
    return rig.withheldVariants();
  }
}
