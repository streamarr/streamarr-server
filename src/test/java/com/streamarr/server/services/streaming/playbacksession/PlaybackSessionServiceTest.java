package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.domain.streaming.ProbedCodecFamily.H264;
import static com.streamarr.server.domain.streaming.ProbedCodecFamily.HEVC;
import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.declarationBuilderFor;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.hevcEntryBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.underANewPlaybackSessionId;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultVariantBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.directPlaySessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import com.google.common.util.concurrent.Uninterruptibles;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVision;
import com.streamarr.server.domain.streaming.DolbyVisionOutput;
import com.streamarr.server.domain.streaming.DolbyVisionProfile;
import com.streamarr.server.domain.streaming.DynamicRangeChoice;
import com.streamarr.server.domain.streaming.EncodeFormat;
import com.streamarr.server.domain.streaming.FieldOrder;
import com.streamarr.server.domain.streaming.Fraction;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.QualityVariant;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoCapabilityEntry;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoCodecProfileCapability;
import com.streamarr.server.domain.streaming.VideoDynamicRange;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.exceptions.ProfileRequiredException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.services.events.watchprogress.StreamSessionTimelineReportedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.AudioFormat;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.PlaybackDelivery;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.VideoFormat;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.events.CopiedVariantRanShortEvent;
import com.streamarr.server.services.streaming.events.DolbyVisionConversionFailedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import com.streamarr.server.services.streaming.events.ProducedRangeMayHaveMovedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantHardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.ShortCopyEndedNormallyEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Playback Session Service Tests")
class PlaybackSessionServiceTest {
  private static final Duration RETENTION = Duration.ofHours(24);
  private static final Duration SWITCH_POSITION = Duration.ofSeconds(95);
  // The ends that copies with copied audio choose for the English and the French track (ADR 0064).
  private static final Duration ENGLISH_END = Duration.ofMinutes(20);
  private static final Duration FRENCH_END = Duration.ofMinutes(21);
  private final ChildStreams streams = new ChildStreams();
  private final FakePlaybackAuthorityGate authority = new FakePlaybackAuthorityGate();
  private final MutableClock clock = new MutableClock();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final PlaybackSessionService service =
      PlaybackSessionService.builder()
          .eventPublisher(events)
          .streamingService(streams)
          .authorityGate(authority)
          .executor(Runnable::run)
          .maximumFormatAttempts(2)
          .clock(clock)
          .build();

  @Test
  @DisplayName("Should count the initial format attempt when playback starts")
  void shouldCountTheInitialFormatAttemptWhenPlaybackStarts() {
    var command = startCommand().build();
    var snapshot = accepted(service.start(command));

    assertThat(snapshot.formatAttemptCount()).isEqualTo(1);
    assertThat(snapshot.maximumFormatAttempts()).isEqualTo(2);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getMediaFileId()).isEqualTo(command.mediaFileId());
              assertThat(ready.streamSessionId()).isNotEqualTo(snapshot.playbackSessionId());
              assertThat(streams.getAllSessions()).containsExactly(ready.session());
            });
  }

  // The client chooses the playback session ID (ADR 0119), so another Profile's start can name it.
  @Test
  @DisplayName(
      "Should refuse a start when another playback session already uses its playback session ID")
  void shouldRefuseAStartWhenAnotherPlaybackSessionAlreadyUsesItsPlaybackSessionId() {
    var command = startCommand().build();
    var first = accepted(service.start(command));

    var refused =
        service.start(startCommand().playbackSessionId(command.playbackSessionId()).build());

    assertThat(refused)
        .isEqualTo(Outcome.rejected(new StartPlaybackSessionRejection.PlaybackSessionIdInUse()));
    assertThat(service.access(request(first, command))).contains(first);
    assertThat(streams.getAllSessions()).containsExactly(readySession(first));
  }

  @Test
  @DisplayName(
      "Should refuse a start with the same playback session ID when the first start still creates"
          + " its stream session")
  void
      shouldRefuseAStartWithTheSamePlaybackSessionIdWhenTheFirstStartStillCreatesItsStreamSession() {
    var command = startCommand().build();
    var startedMeanwhile =
        new AtomicReference<Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection>>();
    streams.beforeNextCreation =
        _ ->
            startedMeanwhile.set(
                service.start(
                    startCommand().playbackSessionId(command.playbackSessionId()).build()));

    var first = accepted(service.start(command));

    assertThat(startedMeanwhile)
        .hasValue(Outcome.rejected(new StartPlaybackSessionRejection.PlaybackSessionIdInUse()));
    assertThat(service.access(request(first, command))).contains(first);
    assertThat(streams.getAllSessions()).containsExactly(readySession(first));
  }

  @Test
  @DisplayName(
      "Should keep the stream decision's reasons, source and output when playback starts with an"
          + " encode")
  void shouldKeepTheStreamDecisionsReasonsSourceAndOutputWhenPlaybackStartsWithAnEncode() {
    streams.copiesTheSource = false;
    streams.encodeReasons = List.of(DecisionReason.VIDEO_CODEC_PROFILE_NOT_DECLARED);

    var snapshot = accepted(service.start(startCommand().build()));

    assertThat(snapshot.decisions())
        .singleElement()
        .satisfies(decision -> {
          assertThat(decision.formatAttempt()).isEqualTo(1);
          assertThat(decision.streamSessionId())
              .isEqualTo(snapshot.currentFormatAttempt().streamSessionId());
          assertThat(decision.reasons())
              .containsExactly(DecisionReason.VIDEO_CODEC_PROFILE_NOT_DECLARED);
          assertThat(decision.video().delivery()).isEqualTo(PlaybackDelivery.ENCODE);
          assertThat(decision.video().source())
              .extracting(VideoFormat::codec, VideoFormat::width, VideoFormat::height)
              .containsExactly("h264", 1920, 1080);
          assertThat(decision.video().output())
              .extracting(
                  VideoFormat::codec, VideoFormat::width, VideoFormat::height, VideoFormat::bitrate)
              .containsExactly("h264", 1280, 720, OptionalLong.of(3_000_000L));
          assertThat(decision.audio())
              .hasValueSatisfying(audio -> {
                assertThat(audio.delivery()).isEqualTo(PlaybackDelivery.ENCODE);
                assertThat(audio.source().codec()).isEqualTo("aac");
                assertThat(audio.output())
                    .extracting(AudioFormat::codec, AudioFormat::channels)
                    .containsExactly("aac", OptionalInt.of(2));
              });
        });
  }

  @Test
  @DisplayName(
      "Should report the measured source rate when the frame-rate rule's output rate is lower")
  void shouldReportTheMeasuredSourceRateWhenTheFrameRateRulesOutputRateIsLower() {
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .frameRateRule(
                VideoPlaybackFactsFixture.packetScanRule(119.88, new Fraction(60_000, 1_001)))
            .build();
    streams.sourceProbe = defaultProbeBuilder().videoPlaybackFacts(Optional.of(facts)).build();

    var snapshot = accepted(service.start(startCommand().build()));

    assertThat(snapshot.decisions())
        .singleElement()
        .satisfies(decision -> {
          assertThat(decision.video().delivery()).isEqualTo(PlaybackDelivery.COPY);
          assertThat(decision.video().source().frameRate()).hasValue(119.88);
          assertThat(decision.video().output().frameRate()).hasValue(119.88);
        });
  }

  @Test
  @DisplayName("Should start playback and name the codec unknown when the probe named no codec")
  void shouldStartPlaybackAndNameTheCodecUnknownWhenTheProbeNamedNoCodec() {
    streams.copiesTheSource = false;
    streams.sourceProbe = defaultProbeBuilder().videoCodec(null).build();

    var snapshot = accepted(service.start(startCommand().build()));

    assertThat(snapshot.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(snapshot.decisions())
        .singleElement()
        .satisfies(decision -> {
          assertThat(decision.video().source().codec()).isEqualTo("unknown");
          assertThat(decision.video().output().codec()).isEqualTo("h264");
        });
  }

  @Test
  @DisplayName(
      "Should keep the copy's reasons and add the copy failure to the encode's when a copy falls"
          + " back to an encode")
  void shouldKeepTheCopysReasonsAndAddTheCopyFailureToTheEncodesWhenACopyFallsBackToAnEncode() {
    streams.copyReasons = List.of(DecisionReason.DOLBY_VISION_NOT_DECLARED);
    streams.encodeReasons = List.of(DecisionReason.AUDIO_CODEC_NOT_DECLARED);
    var command = startCommand().build();
    var initial = accepted(service.start(command));

    var recovered = service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(recovered.decisions())
        .extracting(
            PlaybackDecision::formatAttempt,
            decision -> decision.video().delivery(),
            PlaybackDecision::reasons)
        .containsExactly(
            tuple(1, PlaybackDelivery.COPY, List.of(DecisionReason.DOLBY_VISION_NOT_DECLARED)),
            tuple(
                2,
                PlaybackDelivery.ENCODE,
                List.of(DecisionReason.COPY_FAILED, DecisionReason.AUDIO_CODEC_NOT_DECLARED)));
    assertThat(recovered.decisions().getFirst().video().output())
        .extracting(
            VideoFormat::codec, VideoFormat::width, VideoFormat::height, VideoFormat::frameRate)
        .containsExactly("h264", 1920, 1080, OptionalDouble.of(24));
  }

  @Test
  @DisplayName(
      "Should keep the source as the direct play's output and name the direct-play failure when"
          + " direct play falls back to HLS")
  void shouldKeepTheSourceAsTheDirectPlaysOutputAndNameTheDirectPlayFailureWhenItFallsBack() {
    streams.sourceProbe = defaultProbeBuilder().audioChannels(OptionalInt.of(6)).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(service, command);

    var recovered = service.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    assertThat(recovered.decisions())
        .extracting(decision -> decision.video().delivery(), PlaybackDecision::reasons)
        .containsExactly(
            tuple(PlaybackDelivery.DIRECT_PLAY, List.of()),
            tuple(PlaybackDelivery.COPY, List.of(DecisionReason.DIRECT_PLAY_FAILED)));
    var direct = recovered.decisions().getFirst();
    assertThat(direct.video().output()).isEqualTo(direct.video().source());
    assertThat(direct.audio())
        .hasValueSatisfying(audio -> {
          assertThat(audio.delivery()).isEqualTo(PlaybackDelivery.DIRECT_PLAY);
          assertThat(audio.source().channels()).hasValue(6);
          assertThat(audio.output()).isEqualTo(audio.source());
        });
  }

  // Decision 131: an unknown source channel count stays unknown; it never borrows the output's.
  // A count of zero says no more than a missing one.
  @ParameterizedTest
  @MethodSource("unknownChannelCounts")
  @DisplayName(
      "Should leave the source's channel count unknown when the probe reported none and the audio"
          + " encodes")
  void shouldLeaveTheSourcesChannelCountUnknownWhenTheProbeReportedNoneAndTheAudioEncodes(
      OptionalInt reported) {
    streams.copiesTheSource = false;
    streams.sourceProbe = defaultProbeBuilder().audioChannels(reported).build();

    var snapshot = accepted(service.start(startCommand().build()));

    assertThat(snapshot.decisions().getFirst().audio())
        .hasValueSatisfying(audio -> {
          assertThat(audio.source().channels()).isEmpty();
          assertThat(audio.output().channels()).hasValue(2);
        });
  }

  @ParameterizedTest
  @MethodSource("unknownChannelCounts")
  @DisplayName(
      "Should show the direct play's audio with an unknown channel count when the probe reported"
          + " none")
  void shouldShowTheDirectPlaysAudioWithAnUnknownChannelCountWhenTheProbeReportedNone(
      OptionalInt reported) {
    streams.sourceProbe = defaultProbeBuilder().audioChannels(reported).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();

    var directPlay = startDirectPlay(service, command);

    assertThat(directPlay.decisions().getFirst().audio())
        .hasValueSatisfying(audio -> {
          assertThat(audio.delivery()).isEqualTo(PlaybackDelivery.DIRECT_PLAY);
          assertThat(audio.source().codec()).isEqualTo("aac");
          assertThat(audio.source().channels()).isEmpty();
          assertThat(audio.output()).isEqualTo(audio.source());
        });
  }

  // A copy delivers the source's audio as it is, so its output repeats the source's channel count
  // and bitrate, known or not, instead of the planning defaults.
  @ParameterizedTest
  @MethodSource("copiedAudioSources")
  @DisplayName("Should describe the copied audio as its source when the audio copies")
  void shouldDescribeTheCopiedAudioAsItsSourceWhenTheAudioCopies(MediaProbe source) {
    streams.sourceProbe = source;

    var snapshot = accepted(service.start(startCommand().build()));

    assertThat(snapshot.decisions().getFirst().audio())
        .hasValueSatisfying(audio -> {
          assertThat(audio.delivery()).isEqualTo(PlaybackDelivery.COPY);
          assertThat(audio.source().channels()).isEqualTo(source.audioChannels());
          assertThat(audio.source().bitrate()).isEqualTo(source.audioBitrate());
          assertThat(audio.output()).isEqualTo(audio.source());
        });
  }

  static Stream<Named<MediaProbe>> copiedAudioSources() {
    return Stream.of(
        Named.of(
            "no channel count or bitrate",
            defaultProbeBuilder()
                .audioChannels(OptionalInt.empty())
                .audioBitrate(OptionalLong.empty())
                .build()),
        Named.of(
            "six channels at 640 kb/s",
            defaultProbeBuilder()
                .audioChannels(OptionalInt.of(6))
                .audioBitrate(OptionalLong.of(640_000L))
                .build()));
  }

  static Stream<Named<OptionalInt>> unknownChannelCounts() {
    return Stream.of(
        Named.of("no channel count", OptionalInt.empty()),
        Named.of("a channel count of zero", OptionalInt.of(0)));
  }

  @Test
  @DisplayName("Should name the encode failure when an encode falls back to another encode")
  void shouldNameTheEncodeFailureWhenAnEncodeFallsBackToAnotherEncode() {
    streams.copiesTheSource = false;
    var command = startCommand().build();
    var initial = accepted(service.start(command));

    var recovered = service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(recovered.decisions())
        .extracting(PlaybackDecision::reasons)
        .containsExactly(List.of(), List.of(DecisionReason.ENCODE_FAILED));
  }

  @Test
  @DisplayName(
      "Should announce a playback session's start, format attempts, timeline and end when they"
          + " change")
  void shouldAnnounceAPlaybackSessionsStartFormatAttemptsTimelineAndEndWhenTheyChange() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var started = changesOf(initial);

    service.reportFormatFailure(report(initial, command).build()).orElseThrow();
    var afterFallback = changesOf(initial);
    var replacement = streams.createdCommands.getLast().registration();
    service.onStreamSessionTimelineReported(new StreamSessionTimelineReportedEvent(replacement));
    var afterTimeline = changesOf(initial);
    service.close(request(initial, command));

    assertThat(started).isEqualTo(1);
    assertThat(afterFallback).isEqualTo(3);
    assertThat(afterTimeline).isEqualTo(4);
    assertThat(changesOf(initial)).isEqualTo(5);
  }

  @Test
  @DisplayName("Should publish no change when a retired copy's normal end arrives late")
  void shouldPublishNoChangeWhenARetiredCopysNormalEndArrivesLate() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var retired = initial.currentFormatAttempt().registration();
    var replacement = service.reportFormatFailure(report(initial, command).build()).orElseThrow();
    assertThat(replacement.currentFormatAttempt().registration()).isNotEqualTo(retired);
    events.clear();

    service.onShortCopyEndedNormally(new ShortCopyEndedNormallyEvent(retired));

    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
    assertThat(service.observe(request(initial, command))).contains(replacement);
  }

  @Test
  @DisplayName("Should announce one change when a viewer selects the same rendition twice")
  void shouldAnnounceOneChangeWhenAViewerSelectsTheSameRenditionTwice() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var selection = audioSwitch(initial, command, 1);
    events.clear();

    accepted(service.switchAudioTrack(selection));
    accepted(service.switchAudioTrack(selection));

    assertThat(changesOf(initial)).isOne();
    var current = service.observe(request(initial, command)).orElseThrow();
    assertThat(current.chosenAudioTrackPosition()).hasValue(1);
    assertThat(current.currentFormatAttempt()).isEqualTo(initial.currentFormatAttempt());
  }

  @Test
  @DisplayName("Should announce the change when an audio track switch moves direct play to HLS")
  void shouldAnnounceTheChangeWhenAnAudioTrackSwitchMovesDirectPlayToHls() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    var beforeSwitch = changesOf(directPlay);

    accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(changesOf(directPlay)).isEqualTo(beforeSwitch + 1);
  }

  @Test
  @DisplayName("Should announce nothing when a timeline report names a stream that no session owns")
  void shouldAnnounceNothingWhenATimelineReportNamesAStreamThatNoSessionOwns() {
    service.onStreamSessionTimelineReported(
        new StreamSessionTimelineReportedEvent(reg(UUID.randomUUID())));

    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce that the produced range may have moved when the replacement format attempt's"
          + " stream session stores a media segment")
  void shouldAnnounceThatTheProducedRangeMayHaveMovedWhenTheReplacementStoresAMediaSegment() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    service.reportFormatFailure(report(initial, command).build()).orElseThrow();
    var replacement = streams.createdCommands.getLast().registration();
    events.clear();

    service.onMediaSegmentStored(new MediaSegmentStoredEvent(replacement, "segment0.m4s"));

    assertThat(events.getEventsOfType(ProducedRangeMayHaveMovedEvent.class))
        .containsExactly(new ProducedRangeMayHaveMovedEvent(initial.playbackSessionId()));
  }

  @Test
  @DisplayName(
      "Should announce nothing when a retired format attempt's or an unknown stream session stores a"
          + " media segment")
  void shouldAnnounceNothingWhenARetiredOrUnknownStreamSessionStoresAMediaSegment() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var retired = initial.currentFormatAttempt().registration();
    service.reportFormatFailure(report(initial, command).build()).orElseThrow();
    events.clear();

    service.onMediaSegmentStored(new MediaSegmentStoredEvent(retired, "segment0.m4s"));
    service.onMediaSegmentStored(
        new MediaSegmentStoredEvent(reg(UUID.randomUUID()), "segment0.m4s"));

    assertThat(events.getEventsOfType(ProducedRangeMayHaveMovedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should announce that the produced range may have moved when the current format attempt's"
          + " stream session changes its requested variant")
  void shouldAnnounceThatTheProducedRangeMayHaveMovedWhenTheStreamChangesItsRequestedVariant() {
    var playback = accepted(service.start(startCommand().build()));
    var stream = playback.currentFormatAttempt().registration();

    service.onRequestedVariantChanged(new RequestedVariantChangedEvent(stream));
    service.onRequestedVariantChanged(new RequestedVariantChangedEvent(reg(UUID.randomUUID())));

    assertThat(events.getEventsOfType(ProducedRangeMayHaveMovedEvent.class))
        .containsExactly(new ProducedRangeMayHaveMovedEvent(playback.playbackSessionId()));
  }

  @Test
  @DisplayName(
      "Should report each open playback session's activity without keeping it open when activity is"
          + " read")
  void shouldReportEachOpenPlaybackSessionsActivityWithoutKeepingItOpenWhenActivityIsRead() {
    var command = startCommand().build();
    var snapshot = accepted(service.start(command));
    if (snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session)) {
      session.setLastAccessedAt(clock.instant());
    }

    clock.advance(Duration.ofHours(25));

    var activity = service.activity();
    service.reapExpired(clock.instant(), RETENTION);

    assertThat(activity)
        .singleElement()
        .satisfies(open -> {
          assertThat(open.playbackSessionId()).isEqualTo(snapshot.playbackSessionId());
          assertThat(open.authority()).isEqualTo(command.identity().playbackAuthority());
          assertThat(open.mediaFileId()).isEqualTo(command.mediaFileId());
          assertThat(open.currentFormatAttempt()).isEqualTo(snapshot.currentFormatAttempt());
          assertThat(open.decision()).isEqualTo(snapshot.decisions().stream().findFirst());
        });
    assertThat(service.activity()).isEmpty();
    assertThat(service.activity(snapshot.playbackSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should show no decision when the next format attempt still starts")
  void shouldShowNoDecisionWhenTheNextFormatAttemptStillStarts() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(2).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(playback, command);

    playback.reportFormatFailure(report(directPlay, command).build());

    assertThat(playback.activity(directPlay.playbackSessionId()))
        .hasValueSatisfying(starting -> {
          assertThat(starting.currentFormatAttempt())
              .isInstanceOf(PlaybackFormatAttempt.Pending.class);
          assertThat(starting.decision()).isEmpty();
        });
    drain(work);
    assertThat(playback.activity(directPlay.playbackSessionId()))
        .hasValueSatisfying(ready -> assertThat(ready.decision()).isPresent());
  }

  @Test
  @DisplayName("Should show no decision when playback failed")
  void shouldShowNoDecisionWhenPlaybackFailed() {
    var playing = accepted(service.start(startCommand().build()));
    var registration = playing.currentFormatAttempt().registration();
    assertThat(playing.decisions()).isNotEmpty();

    service.onTerminalTranscodeFailure(
        terminalFailure(registration, TranscodeFailure.INVALID_SPECIFICATION));

    assertThat(service.activity(playing.playbackSessionId()))
        .hasValueSatisfying(failed -> {
          assertThat(failed.currentFormatAttempt())
              .isInstanceOf(PlaybackFormatAttempt.Failed.class);
          assertThat(failed.decision()).isEmpty();
        });
  }

  private long changesOf(PlaybackSessionSnapshot snapshot) {
    return events.getEventsOfType(PlaybackSessionChangedEvent.class).stream()
        .filter(event -> event.playbackSessionId().equals(snapshot.playbackSessionId()))
        .count();
  }

  // ADR 0052: an encode that Original reaches plays in Auto, and the playback session says so.
  @Test
  @DisplayName("Should play the encode in Auto when Original cannot copy the source")
  void shouldPlayTheEncodeInAutoWhenOriginalCannotCopyTheSource() {
    streams.copiesTheSource = false;
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();

    var snapshot = accepted(service.start(command));

    assertThat(snapshot.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.formatChange()).contains(PlaybackFormatChange.STARTED_WITH_ENCODE);
    assertThat(snapshot.formatAttemptCount()).isEqualTo(1);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                    .isFalse());
  }

  @Test
  @DisplayName("Should recover as Auto does when the encode that Original started with fails")
  void shouldRecoverAsAutoDoesWhenTheEncodeThatOriginalStartedWithFails() {
    streams.copiesTheSource = false;
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var initial = accepted(service.start(command));

    var recovered = service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.STARTED_WITH_ENCODE);
    assertThat(streams.createdCommands.getLast())
        .satisfies(replacement -> {
          assertThat(replacement.options().quality()).isEqualTo(VideoQuality.AUTO);
          assertThat(replacement.excludedEncodeCodecFamilies()).containsExactly("h264");
        });
  }

  @Test
  @DisplayName("Should start the first format attempt at the start position when playback starts")
  void shouldStartTheFirstFormatAttemptAtTheStartPositionWhenPlaybackStarts() {
    var command = startCommand().startPosition(Optional.of(Duration.ofMillis(5_381_500))).build();

    var snapshot = accepted(service.start(command));

    assertThat(streams.createdCommands)
        .singleElement()
        .extracting(CreateStreamSessionCommand::startPosition)
        .isEqualTo(Optional.of(Duration.ofMillis(5_381_500)));
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getStartPosition())
                    .contains(Duration.ofMillis(5_381_500)));
  }

  @Test
  @DisplayName("Should start the first format attempt without a start position when none is given")
  void shouldStartTheFirstFormatAttemptWithoutAStartPositionWhenNoneIsGiven() {
    accepted(service.start(startCommand().build()));

    assertThat(streams.createdCommands)
        .singleElement()
        .extracting(CreateStreamSessionCommand::startPosition)
        .isEqualTo(Optional.empty());
  }

  // The player reports whole seconds, so a report at the start position's second has not moved.
  @ParameterizedTest
  @ValueSource(ints = {-1, 5_381})
  @DisplayName(
      "Should start the replacement at the start position when playback has not moved from it")
  void shouldStartTheReplacementAtTheStartPositionWhenPlaybackHasNotMovedFromIt(
      int reportedSeconds) {
    var command = startCommand().startPosition(Optional.of(Duration.ofMillis(5_381_500))).build();
    var initial = accepted(service.start(command));
    if (reportedSeconds >= 0) {
      readySession(initial).updatePlaybackState(reportedSeconds, PlaybackState.PLAYING);
    }

    var recovered = service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands.getLast().startPosition())
        .contains(Duration.ofMillis(5_381_500));
  }

  @Test
  @DisplayName(
      "Should start the replacement at the start position when a copy fails before it is ready")
  void shouldStartTheReplacementAtTheStartPositionWhenACopyFailsBeforeItIsReady() {
    streams.duringNextCreation =
        creation ->
            service.onVideoCopyOutputMismatch(
                new VideoCopyOutputMismatchEvent(
                    creation.registration(), UUID.randomUUID(), "default"));
    var command = startCommand().startPosition(Optional.of(Duration.ofSeconds(600))).build();

    accepted(service.start(command));

    assertThat(streams.createdCommands).hasSize(2);
    assertThat(streams.createdCommands.getLast())
        .satisfies(replacement -> {
          assertThat(replacement.videoFormatConstraint())
              .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
          assertThat(replacement.startPosition()).contains(Duration.ofSeconds(600));
        });
  }

  // A report can still reach a format attempt after its replacement is reserved and before the
  // retired stream session ends.
  @Test
  @DisplayName(
      "Should start the replacement without the start position when the retired format attempt"
          + " reports a move")
  void shouldStartTheReplacementWithoutTheStartPositionWhenTheRetiredFormatAttemptReportsAMove() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(2).build();
    var command = startCommand().startPosition(Optional.of(Duration.ofMillis(600_500))).build();
    var first = accepted(playback.start(command));
    playback.reportFormatFailure(report(first, command).build()).orElseThrow();
    readySession(first).updatePlaybackState(610, PlaybackState.PLAYING);

    drain(work);

    assertThat(streams.createdCommands)
        .extracting(CreateStreamSessionCommand::startPosition)
        .containsExactly(Optional.of(Duration.ofMillis(600_500)), Optional.empty());
  }

  // A seek back to the start second does not undo the earlier move.
  @Test
  @DisplayName(
      "Should start the replacement without the start position when playback moved from it and"
          + " came back")
  void shouldStartTheReplacementWithoutTheStartPositionWhenPlaybackMovedFromItAndCameBack() {
    var command = startCommand().startPosition(Optional.of(Duration.ofMillis(600_500))).build();
    var initial = accepted(service.start(command));
    readySession(initial).updatePlaybackState(610, PlaybackState.PLAYING);
    readySession(initial).updatePlaybackState(600, PlaybackState.PLAYING);

    var recovered = service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands.getLast().startPosition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start the replacement without the start position when playback moved from it")
  void shouldStartTheReplacementWithoutTheStartPositionWhenPlaybackMovedFromIt() {
    var command = startCommand().startPosition(Optional.of(Duration.ofMillis(5_381_500))).build();
    var initial = accepted(service.start(command));
    readySession(initial).updatePlaybackState(5_391, PlaybackState.PLAYING);

    var recovered = service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands.getLast().startPosition()).isEmpty();
  }

  @Test
  @DisplayName("Should keep Original without a format change when Original copies the source")
  void shouldKeepOriginalWithoutAFormatChangeWhenOriginalCopiesTheSource() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();

    var snapshot = accepted(service.start(command));

    assertThat(snapshot.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(snapshot.formatChange()).isEmpty();
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                    .isTrue());
  }

  // A fixed quality larger than the source would not enlarge it, so it is not offered. The 1440p
  // tier has no fixed quality, and a 1080×1920 portrait source fits the 1080p tier's box.
  @ParameterizedTest
  @CsvSource({
    "3840, 2160, 'ORIGINAL,AUTO,UHD_4K,FULL_HD_1080P,HIGH_720P,MEDIUM_480P,LOW_360P'",
    "2560, 1440, 'ORIGINAL,AUTO,FULL_HD_1080P,HIGH_720P,MEDIUM_480P,LOW_360P'",
    "1920, 1080, 'ORIGINAL,AUTO,FULL_HD_1080P,HIGH_720P,MEDIUM_480P,LOW_360P'",
    "1920, 1088, 'ORIGINAL,AUTO,FULL_HD_1080P,HIGH_720P,MEDIUM_480P,LOW_360P'",
    "1080, 1920, 'ORIGINAL,AUTO,FULL_HD_1080P,HIGH_720P,MEDIUM_480P,LOW_360P'",
    "1280, 720, 'ORIGINAL,AUTO,HIGH_720P,MEDIUM_480P,LOW_360P'",
    "720, 480, 'ORIGINAL,AUTO,MEDIUM_480P,LOW_360P'",
    "320, 240, 'ORIGINAL,AUTO,LOW_360P'"
  })
  @DisplayName(
      "Should offer Original, Auto and each fixed quality up to the source's tier when playback"
          + " starts")
  void shouldOfferOriginalAutoAndEachFixedQualityUpToTheSourcesTierWhenPlaybackStarts(
      int width, int height, String expected) {
    streams.sourceProbe = defaultProbeBuilder().width(width).height(height).build();
    var command = startCommand().build();

    var snapshot = accepted(service.start(command));

    assertThat(snapshot.offeredChoices())
        .containsExactlyElementsOf(
            Arrays.stream(expected.split(",")).map(VideoQuality::valueOf).toList());
    var recovered = service.reportFormatFailure(report(snapshot, command).build()).orElseThrow();
    assertThat(recovered.offeredChoices()).isEqualTo(snapshot.offeredChoices());
  }

  // ADR 0050: a tier that a capability entry shrinks into a smaller tier's box gives way, so its
  // fixed quality would play no larger than the smaller tier.
  @ParameterizedTest(name = "{0}")
  @MethodSource("declarationsThatReachSomeBoxes")
  @DisplayName(
      "Should offer only the fixed qualities whose box a capability entry reaches when playback"
          + " starts")
  void shouldOfferOnlyTheFixedQualitiesWhoseBoxACapabilityEntryReachesWhenPlaybackStarts(
      DeclaredSource declared, List<VideoQuality> expected) {
    streams.sourceProbe = declared.source();
    var command = startCommand().capabilityDeclaration(declared.declaration()).build();

    var snapshot = accepted(service.start(command));

    assertThat(snapshot.offeredChoices()).containsExactlyElementsOf(expected);
  }

  private record DeclaredSource(MediaProbe source, ClientCapabilityDeclaration declaration) {}

  private static Stream<Arguments> declarationsThatReachSomeBoxes() {
    var uhdHigh = probedSource(3840, 2160, h264Facts(VideoCodecProfile.H264_HIGH, 51).build());
    var belowUhd =
        List.of(
            VideoQuality.ORIGINAL,
            VideoQuality.AUTO,
            VideoQuality.FULL_HD_1080P,
            VideoQuality.HIGH_720P,
            VideoQuality.MEDIUM_480P,
            VideoQuality.LOW_360P);
    var originalAutoAndUhd = List.of(VideoQuality.ORIGINAL, VideoQuality.AUTO, VideoQuality.UHD_4K);
    return Stream.of(
        Arguments.of(
            Named.of(
                "a UHD source on H.264 up to 1080p at level 4.2",
                new DeclaredSource(uhdHigh, fullHdH264Declaration().build())),
            belowUhd),
        Arguments.of(
            Named.of(
                "a 2.4:1 UHD source on H.264 up to 1080p at level 4.2",
                new DeclaredSource(
                    probedSource(3840, 1600, h264Facts(VideoCodecProfile.H264_HIGH, 51).build()),
                    fullHdH264Declaration().build())),
            belowUhd),
        Arguments.of(
            Named.of(
                "a UHD source on H.264 up to 1080p and AV1 up to UHD",
                new DeclaredSource(
                    uhdHigh,
                    fullHdH264Declaration()
                        .video(List.of(fullHdH264Entry(), av1EntryBuilder().build()))
                        .build())),
            List.of(
                VideoQuality.ORIGINAL,
                VideoQuality.AUTO,
                VideoQuality.UHD_4K,
                VideoQuality.FULL_HD_1080P,
                VideoQuality.HIGH_720P,
                VideoQuality.MEDIUM_480P,
                VideoQuality.LOW_360P)),
        Arguments.of(
            Named.of(
                "a UHD Main source whose copy an H.264 Main entry accepts but whose High encode"
                    + " it refuses",
                new DeclaredSource(
                    probedSource(3840, 2160, h264Facts(VideoCodecProfile.H264_MAIN, 51).build()),
                    defaultDeclarationBuilder()
                        .video(
                            List.of(
                                h264EntryBuilder()
                                    .codecProfiles(
                                        List.of(
                                            VideoCodecProfileCapability.builder()
                                                .profile(VideoCodecProfile.H264_MAIN)
                                                .maxLevel(52)
                                                .build()))
                                    .build()))
                        .build())),
            originalAutoAndUhd),
        // An encode takes the codec family that plays the source at the fastest frame rate.
        Arguments.of(
            Named.of(
                "a UHD source at 60 fps on H.264 up to 1080p60 and AV1 up to UHD at 30 fps",
                new DeclaredSource(
                    probedSource(
                        3840,
                        2160,
                        h264Facts(VideoCodecProfile.H264_HIGH, 52)
                            .frameRateRule(
                                VideoPlaybackFactsFixture.declaredRateRule(new Fraction(60, 1)))
                            .build()),
                    fullHdH264Declaration()
                        .video(
                            List.of(fullHdH264Entry(), av1EntryBuilder().maxFrameRate(30).build()))
                        .build())),
            belowUhd),
        // Deinterlacing doubles the frame rate, so level 3.0 shrinks the 480p encode to 504x336.
        Arguments.of(
            Named.of(
                "an interlaced 480i source whose copy H.264 at level 3.0 accepts but whose"
                    + " deinterlaced encode it shrinks into the 360p box",
                new DeclaredSource(
                    probedSource(
                        720,
                        480,
                        h264Facts(VideoCodecProfile.H264_HIGH, 30)
                            .frameRateRule(
                                VideoPlaybackFactsFixture.interlacedRateRule(
                                    new Fraction(30_000, 1_001), FieldOrder.TT))
                            .build()),
                    defaultDeclarationBuilder()
                        .video(
                            List.of(h264HighEntryBuilder(30).maxWidth(720).maxHeight(480).build()))
                        .build())),
            List.of(VideoQuality.ORIGINAL, VideoQuality.AUTO, VideoQuality.LOW_360P)),
        Arguments.of(
            Named.of(
                "a UHD source probed before version 5 without an output frame rate, which only a"
                    + " copy plays",
                new DeclaredSource(
                    probedSource(
                        3840,
                        2160,
                        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                            .streamIndex(0)
                            .frameRateRule(VideoPlaybackFactsFixture.refusedRule())
                            .build()),
                    defaultDeclarationBuilder().build())),
            originalAutoAndUhd));
  }

  private static MediaProbe probedSource(int width, int height, VideoPlaybackFacts facts) {
    return defaultProbeBuilder()
        .width(width)
        .height(height)
        .videoPlaybackFacts(Optional.of(facts))
        .build();
  }

  // An 8-bit SDR H.264 stream at 24 fps whose probe names its codec profile and level.
  private static VideoPlaybackFacts.VideoPlaybackFactsBuilder h264Facts(
      VideoCodecProfile profile, int level) {
    return VideoPlaybackFactsFixture.sdrH264FactsBuilder()
        .streamIndex(0)
        .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
        .videoProperties(
            Optional.of(
                VideoPlaybackFactsFixture.h264HighPropertiesBuilder()
                    .codecProfile(Optional.of(profile))
                    .codecLevel(OptionalInt.of(level))
                    .build()));
  }

  // What the tvOS simulator declares: H.264 High only, up to 1080p at level 4.2.
  private static ClientCapabilityDeclaration.ClientCapabilityDeclarationBuilder
      fullHdH264Declaration() {
    return defaultDeclarationBuilder().video(List.of(fullHdH264Entry()));
  }

  private static VideoCapabilityEntry fullHdH264Entry() {
    return h264HighEntryBuilder(42).maxWidth(1920).maxHeight(1080).build();
  }

  private static VideoCapabilityEntry.VideoCapabilityEntryBuilder h264HighEntryBuilder(
      int maxLevel) {
    return h264EntryBuilder()
        .codecProfiles(
            List.of(
                VideoCodecProfileCapability.builder()
                    .profile(VideoCodecProfile.H264_HIGH)
                    .maxLevel(maxLevel)
                    .build()));
  }

  // A fixed quality's own encode is the output that the viewer asked for.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "LOW_360P", "MEDIUM_480P", "HIGH_720P", "FULL_HD_1080P", "UHD_4K"})
  @DisplayName(
      "Should keep the playback choice without a format change when Auto or a fixed"
          + " quality starts with an encode")
  void shouldKeepThePlaybackChoiceWithoutAFormatChangeWhenAutoOrAFixedQualityStartsWithAnEncode(
      VideoQuality quality) {
    streams.copiesTheSource = false;
    var command = startCommand().options(qualityOptions(quality)).build();

    var snapshot = accepted(service.start(command));

    assertThat(snapshot.requestedChoice()).isEqualTo(quality);
    assertThat(snapshot.playbackChoice()).isEqualTo(quality);
    assertThat(snapshot.formatChange()).isEmpty();
  }

  @Test
  @DisplayName("Should replace the copy when its mismatch arrives before initial creation returns")
  void shouldReplaceTheCopyWhenItsMismatchArrivesBeforeInitialCreationReturns() {
    var initialId = new AtomicReference<UUID>();
    streams.duringNextCreation =
        command -> {
          initialId.set(command.registration().streamSessionId());
          service.onVideoCopyOutputMismatch(
              new VideoCopyOutputMismatchEvent(
                  command.registration(), UUID.randomUUID(), "default"));
        };
    var command = startCommand().build();

    var snapshot = accepted(service.start(command));

    assertThat(snapshot.formatAttemptCount()).isEqualTo(2);
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.formatChange()).isEmpty();
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.streamSessionId()).isNotEqualTo(initialId.get());
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isFalse();
              assertThat(ready.session().getOptions()).isEqualTo(command.options());
              assertThat(streams.getAllSessions()).containsExactly(ready.session());
            });
  }

  @Test
  @DisplayName(
      "Should keep the selected media end when a copy fails before initial creation returns")
  void shouldKeepTheSelectedMediaEndWhenACopyFailsBeforeInitialCreationReturns() {
    streams.fixedMediaEnd = Optional.of(Duration.ofSeconds(13));
    streams.duringNextCreation =
        command -> {
          streams.fixedMediaEnd = Optional.of(Duration.ofSeconds(12));
          service.onVideoCopyOutputMismatch(
              new VideoCopyOutputMismatchEvent(
                  command.registration(), UUID.randomUUID(), "default"));
        };

    var snapshot = accepted(service.start(startCommand().build()));

    assertThat(snapshot.formatAttemptCount()).isEqualTo(2);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> assertThat(ready.session().getMediaEnd()).isEqualTo(Duration.ofSeconds(13)));
  }

  @ParameterizedTest
  @CsvSource({
    "AUTO, 1",
    "AUTO, 2",
    "AUTO, 3",
    "AUTO, 4",
    "ORIGINAL, 1",
    "ORIGINAL, 2",
    "ORIGINAL, 4"
  })
  @DisplayName(
      "Should bound total format attempts when Auto or Original reports repeated format failures")
  void shouldBoundTotalFormatAttemptsWhenAutoOrOriginalReportsRepeatedFormatFailures(
      VideoQuality quality, int maximum) {
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(Runnable::run)
            .maximumFormatAttempts(maximum)
            .clock(clock)
            .build();
    var command = startCommand().options(qualityOptions(quality)).build();
    var snapshot = accepted(playback.start(command));
    for (var attempt = 1; attempt <= maximum; attempt++) {
      snapshot = playback.reportFormatFailure(report(snapshot, command).build()).orElseThrow();
    }

    assertThat(snapshot.formatAttemptCount()).isEqualTo(maximum);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason())
                    .isEqualTo(new PlaybackSessionFailure.AttemptsExhausted()));
    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(accepted(playback.start(underANewPlaybackSessionId(command))).formatAttemptCount())
        .isEqualTo(1);
  }

  // ADR 0052: a fixed quality's failed HLS copy falls back to an encode at the same quality.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName("Should encode at the same fixed quality when its copy mismatches")
  void shouldEncodeAtTheSameFixedQualityWhenItsCopyMismatches(VideoQuality quality) {
    var command = startCommand().options(qualityOptions(quality)).build();
    var initial = accepted(service.start(command));

    service.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            initial.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));

    assertThatTheFixedQualityPlaysAnEncodeAfterItsCopyFailed(
        service.access(request(initial, command)).orElseThrow(), quality);
  }

  // ADR 0037: a copy whose segment exceeds the cap on the segment list falls back to an encode
  // under ADR 0052, as any failed copy does.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName("Should encode at the same fixed quality when its copy exceeds the segment cap")
  void shouldEncodeAtTheSameFixedQualityWhenItsCopyExceedsTheSegmentCap(VideoQuality quality) {
    var command = startCommand().options(qualityOptions(quality)).build();
    var initial = accepted(service.start(command));

    service.onTerminalTranscodeFailure(
        terminalFailure(
            initial.currentFormatAttempt().registration(), TranscodeFailure.SEGMENT_CAP_EXCEEDED));

    assertThatTheFixedQualityPlaysAnEncodeAfterItsCopyFailed(
        service.access(request(initial, command)).orElseThrow(), quality);
  }

  @ParameterizedTest
  @CsvSource({
    "AUTO,OUTPUT_MISMATCH",
    "AUTO,INVALID_SPECIFICATION",
    "AUTO,DOLBY_VISION_CONVERSION_FAILED",
    "HIGH_720P,OUTPUT_MISMATCH",
    "ORIGINAL,INVALID_SPECIFICATION",
    "ORIGINAL,DOLBY_VISION_CONVERSION_FAILED",
    "AUTO,FIRST_SEGMENT_OPENED_LATE",
    "HIGH_720P,FIRST_SEGMENT_OPENED_LATE",
    "ORIGINAL,FIRST_SEGMENT_OPENED_LATE"
  })
  @DisplayName("Should fail playback without a new format attempt when a job failure is final")
  void shouldFailPlaybackWithoutNewFormatAttemptWhenJobFailureIsFinal(
      VideoQuality quality, TranscodeFailure failure) {
    var command =
        startCommand().options(StreamingOptions.builder().quality(quality).build()).build();
    var snapshot = accepted(service.start(command));
    var failing = snapshot.currentFormatAttempt().registration();

    service.onTerminalTranscodeFailure(terminalFailure(failing, failure));

    var failed = service.access(request(snapshot, command)).orElseThrow();
    assertThat(failed.formatAttemptCount()).isEqualTo(1);
    assertThat(failed.currentFormatAttempt())
        .isEqualTo(new PlaybackFormatAttempt.Failed(failing, playbackFailureOf(failure)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start no format attempt when a final job failure names a retired stream session")
  void shouldStartNoFormatAttemptWhenAFinalJobFailureNamesARetiredStreamSession() {
    var command = startCommand().build();
    var snapshot = accepted(service.start(command));
    var retired = snapshot.currentFormatAttempt().registration();
    service.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(retired, UUID.randomUUID(), "default"));

    service.onTerminalTranscodeFailure(
        terminalFailure(retired, TranscodeFailure.INVALID_SPECIFICATION));

    var current = service.access(request(snapshot, command)).orElseThrow();
    assertThat(current.formatAttemptCount()).isEqualTo(2);
    assertThat(current.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
  }

  // ADR 0094 and streamarr/streamarr-adr#224: format recovery for copied audio renditions keeps
  // video output and names no format change.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO", "HIGH_720P"})
  @DisplayName(
      "Should keep the video and the playback choice and treat the named streams as ending early"
          + " when copied audio renditions deliver no sample")
  void
      shouldKeepTheVideoAndThePlaybackChoiceAndTreatTheNamedStreamsAsEndingEarlyWhenCopiedAudioRenditionsDeliverNoSample(
          VideoQuality quality) {
    streams.audioDelivery = copiedRenditions(1, 2);
    var command = startCommand().options(qualityOptions(quality)).build();
    var initial = accepted(service.start(command));

    service.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(2)));

    var recovered = service.access(request(initial, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.playbackChoice()).isEqualTo(quality);
    assertThat(recovered.formatChange()).isEmpty();
    assertThat(recovered.decisions())
        .extracting(PlaybackDecision::reasons)
        .last()
        .satisfies(reasons ->
            assertThat(reasons).first().isEqualTo(DecisionReason.COPIED_AUDIO_WITHOUT_SAMPLES));
    assertThat(streams.createdCommands)
        .hasSize(2)
        .last()
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(next.options().quality()).isEqualTo(quality);
          assertThat(next.streamsEndingEarly()).containsExactly(2);
        });
  }

  @Test
  @DisplayName(
      "Should keep the copy with Dolby Vision stripped when its copied audio renditions deliver no"
          + " sample")
  void shouldKeepTheCopyWithDolbyVisionStrippedWhenItsCopiedAudioRenditionsDeliverNoSample() {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    streams.audioDelivery = copiedRenditions(1, 2);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().build();
    var dolbyVisionCopy = accepted(playback.start(command));
    var stripped =
        playback
            .reportFormatFailure(
                report(dolbyVisionCopy, command).reason(PlaybackFormatFailure.DECODE_ERROR).build())
            .orElseThrow();

    playback.onCopiedStreamsWithoutSamples(withoutSamples(stripped, Set.of(2)));

    var recovered = playback.access(request(dolbyVisionCopy, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(3);
    assertThatTheCopyWithDolbyVisionStrippedPlays(recovered);
    assertThat(streams.createdCommands.getLast())
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint())
              .isEqualTo(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE);
          assertThat(next.streamsEndingEarly()).containsExactly(2);
        });
  }

  @Test
  @DisplayName(
      "Should encode at the same fixed quality and treat the named streams as ending early when a"
          + " failure names the copied video beside a copied audio rendition")
  void
      shouldEncodeAtTheSameFixedQualityAndTreatTheNamedStreamsAsEndingEarlyWhenAFailureNamesTheCopiedVideoBesideACopiedAudioRendition() {
    streams.audioDelivery = copiedRenditions(1, 2);
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var initial = accepted(service.start(command));

    service.onCopiedStreamsWithoutSamples(
        copiedVideoOrTrackWithoutSamples(
            initial.currentFormatAttempt().registration(), Set.of(0, 2)));

    var recovered = service.access(request(initial, command)).orElseThrow();
    assertThatTheFixedQualityPlaysAnEncodeAfterItsCopyFailed(recovered, VideoQuality.HIGH_720P);
    assertThat(recovered.decisions())
        .extracting(PlaybackDecision::reasons)
        .last()
        .satisfies(reasons -> assertThat(reasons).first().isEqualTo(DecisionReason.COPY_FAILED));
    assertThat(streams.createdCommands.getLast().streamsEndingEarly())
        .containsExactlyInAnyOrder(0, 2);
  }

  @Test
  @DisplayName(
      "Should encode in Auto and treat the named track as ending early when the multiplexed copied"
          + " track of Original delivers no sample")
  void
      shouldEncodeInAutoAndTreatTheNamedTrackAsEndingEarlyWhenTheMultiplexedCopiedTrackOfOriginalDeliversNoSample() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var initial = accepted(service.start(command));

    service.onCopiedStreamsWithoutSamples(
        copiedVideoOrTrackWithoutSamples(initial.currentFormatAttempt().registration(), Set.of(1)));

    var recovered = service.access(request(initial, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(streams.createdCommands.getLast())
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
          assertThat(next.streamsEndingEarly()).containsExactly(1);
        });
  }

  @Test
  @DisplayName(
      "Should treat the streams that every earlier failure named as ending early when a recovered"
          + " format attempt's copied audio rendition delivers no sample")
  void
      shouldTreatTheStreamsThatEveryEarlierFailureNamedAsEndingEarlyWhenARecoveredFormatAttemptsCopiedAudioRenditionDeliversNoSample() {
    streams.audioDelivery = copiedRenditions(1, 2, 3);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    playback.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(2)));
    var recovered = playback.access(request(initial, command)).orElseThrow();

    playback.onCopiedStreamsWithoutSamples(withoutSamples(recovered, Set.of(3)));

    assertThat(playback.access(request(initial, command)).orElseThrow().formatAttemptCount())
        .isEqualTo(3);
    assertThat(streams.createdCommands.getLast().streamsEndingEarly())
        .containsExactlyInAnyOrder(2, 3);
  }

  @Test
  @DisplayName(
      "Should end playback when copied audio renditions deliver no sample in the last format"
          + " attempt")
  void shouldEndPlaybackWhenCopiedAudioRenditionsDeliverNoSampleInTheLastFormatAttempt() {
    streams.audioDelivery = copiedRenditions(1, 2);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(1).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));

    playback.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(2)));

    var ended = playback.access(request(initial, command)).orElseThrow();
    assertThat(ended.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason())
                    .isEqualTo(new PlaybackSessionFailure.AttemptsExhausted()));
    assertThat(streams.createdCommands).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should start no format attempt when copied streams without samples name a retired stream"
          + " session")
  void shouldStartNoFormatAttemptWhenCopiedStreamsWithoutSamplesNameARetiredStreamSession() {
    streams.audioDelivery = copiedRenditions(1, 2);
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    service.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(2)));

    service.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(1)));

    var current = service.access(request(initial, command)).orElseThrow();
    assertThat(current.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands).hasSize(2);
  }

  @Test
  @DisplayName(
      "Should end every named stream early in the next format attempt when a retired stream session"
          + " names another copied stream without samples")
  void shouldEndEveryNamedStreamEarlyWhenARetiredStreamSessionNamesAnotherWithoutSamples() {
    streams.audioDelivery = copiedRenditions(1, 2);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    playback.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(2)));
    var recovered = playback.access(request(initial, command)).orElseThrow();
    playback.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(1)));

    playback.reportFormatFailure(report(recovered, command).build());

    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(next -> assertThat(next.streamsEndingEarly()).containsExactlyInAnyOrder(1, 2));
  }

  @Test
  @DisplayName(
      "Should start no format attempt when playback closes during the authority check of a report"
          + " of copied audio without samples")
  void
      shouldStartNoFormatAttemptWhenPlaybackClosesDuringTheAuthorityCheckOfAReportOfCopiedAudioWithoutSamples() {
    streams.audioDelivery = copiedRenditions(1, 2);
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    authority.onNextCheck(() -> endBySweep(streams, service, readySession(initial)));

    service.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(2)));

    assertThat(streams.createdCommands).hasSize(1);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start the next format attempt when the stream session of a pending first format"
          + " attempt ends normally after it reports copied audio without samples")
  void
      shouldStartTheNextFormatAttemptWhenThePendingFirstFormatAttemptEndsNormallyAfterItReportsCopiedAudioWithoutSamples() {
    streams.audioDelivery = copiedRenditions(1, 2);
    streams.duringNextCreation =
        creation -> {
          var first = streams.sessions.get(creation.registration().streamSessionId());
          service.onCopiedStreamsWithoutSamples(withoutSamples(creation.registration(), Set.of(2)));
          first.tryMarkShortCopy(new ShortCopy(3, Duration.ofSeconds(24), true));
        };
    var command = startCommand().build();

    var started = accepted(service.start(command));

    var recovered = service.access(request(started, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(readySession(recovered).getNormalEnd()).isEmpty();
    assertThat(streams.createdCommands.getLast().streamsEndingEarly()).containsExactly(2);
  }

  @Test
  @DisplayName(
      "Should keep the video and the playback choice when a copied audio rendition delivers no"
          + " sample before the first format attempt is ready")
  void
      shouldKeepTheVideoAndThePlaybackChoiceWhenACopiedAudioRenditionDeliversNoSampleBeforeTheFirstFormatAttemptIsReady() {
    streams.audioDelivery = copiedRenditions(1, 2);
    streams.duringNextCreation =
        creation ->
            service.onCopiedStreamsWithoutSamples(
                withoutSamples(creation.registration(), Set.of(2)));
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();

    var started = accepted(service.start(command));

    var recovered = service.access(request(started, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThatACopiedAudioRenditionWithoutSamplesKeptTheVideo(recovered, VideoQuality.ORIGINAL);
    assertThat(streams.createdCommands)
        .hasSize(2)
        .last()
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(next.streamsEndingEarly()).containsExactly(2);
        });
  }

  @Test
  @DisplayName(
      "Should keep the video and the playback choice when a copied audio rendition delivers no"
          + " sample before a recovered format attempt is ready")
  void
      shouldKeepTheVideoAndThePlaybackChoiceWhenACopiedAudioRenditionDeliversNoSampleBeforeARecoveredFormatAttemptIsReady() {
    streams.audioDelivery = copiedRenditions(1, 2, 3);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var initial = accepted(playback.start(command));
    streams.duringNextCreation =
        creation ->
            playback.onCopiedStreamsWithoutSamples(
                withoutSamples(creation.registration(), Set.of(3)));

    playback.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(2)));

    var recovered = playback.access(request(initial, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(3);
    assertThatACopiedAudioRenditionWithoutSamplesKeptTheVideo(recovered, VideoQuality.ORIGINAL);
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(next.streamsEndingEarly()).containsExactlyInAnyOrder(2, 3);
        });
  }

  @ParameterizedTest
  @CsvSource({"AUTO,", "HIGH_720P, COPY_FAILED"})
  @DisplayName(
      "Should encode at the same playback choice, without leaving out the video's codec, when the"
          + " copied multiplexed track of an encode delivers no sample")
  void
      shouldEncodeAtTheSamePlaybackChoiceWithoutLeavingOutTheVideosCodecWhenTheCopiedMultiplexedTrackOfAnEncodeDeliversNoSample(
          VideoQuality quality, PlaybackFormatChange expectedChange) {
    streams.copiesTheSource = false;
    streams.copiesTheAudioBesideAnEncode = true;
    var command = startCommand().options(qualityOptions(quality)).build();
    var initial = accepted(service.start(command));

    service.onCopiedStreamsWithoutSamples(
        copiedVideoOrTrackWithoutSamples(initial.currentFormatAttempt().registration(), Set.of(1)));

    var recovered = service.access(request(initial, command)).orElseThrow();
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.playbackChoice()).isEqualTo(quality);
    assertThat(recovered.formatChange()).isEqualTo(Optional.ofNullable(expectedChange));
    assertThat(recovered.decisions())
        .extracting(PlaybackDecision::reasons)
        .last()
        .satisfies(reasons -> assertThat(reasons).first().isEqualTo(DecisionReason.COPY_FAILED));
    assertThat(streams.createdCommands.getLast())
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
          assertThat(next.options().quality()).isEqualTo(quality);
          assertThat(next.excludedEncodeCodecFamilies()).isEmpty();
          assertThat(next.excludedEncodeFormats()).isEmpty();
          assertThat(next.streamsEndingEarly()).containsExactly(1);
        });
  }

  @Test
  @DisplayName(
      "Should keep the software encoder's codec family and spend a format attempt when a copied"
          + " audio rendition of the software encode delivers no sample")
  void
      shouldKeepTheSoftwareEncodersCodecFamilyAndSpendAFormatAttemptWhenACopiedAudioRenditionOfTheSoftwareEncodeDeliversNoSample() {
    streams.copiesTheSource = false;
    streams.audioDelivery = copiedRenditions(1, 2);
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));
    var software = service.access(request(initial, command)).orElseThrow();

    service.onCopiedStreamsWithoutSamples(withoutSamples(software, Set.of(2)));

    var recovered = service.access(request(initial, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThatACopiedAudioRenditionWithoutSamplesKeptTheVideo(recovered, VideoQuality.AUTO);
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(next.softwareContinuation().map(SoftwareContinuation::codecFamily))
              .contains("h264");
          assertThat(next.streamsEndingEarly()).containsExactly(2);
        });
  }

  @Test
  @DisplayName(
      "Should treat the named streams as ending early in the recovery from direct play when the"
          + " stream session of an audio switch reports copied streams without samples")
  void
      shouldTreatTheNamedStreamsAsEndingEarlyInTheRecoveryFromDirectPlayWhenTheStreamSessionOfAnAudioSwitchReportsCopiedStreamsWithoutSamples() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.audioDelivery = copiedRenditions(2, 1);
    streams.duringNextCreation =
        next -> {
          service.reportFormatFailure(report(directPlay, command).build());
          service.onCopiedStreamsWithoutSamples(withoutSamples(next.registration(), Set.of(2)));
        };

    var recovered = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(next -> {
          assertThat(next.audioTrackPosition()).hasValue(1);
          assertThat(next.streamsEndingEarly()).containsExactly(2);
        });
  }

  @Test
  @DisplayName(
      "Should treat the named streams as ending early in a later audio switch when the stream"
          + " session of a failed one reported copied streams without samples")
  void
      shouldTreatTheNamedStreamsAsEndingEarlyInALaterAudioSwitchWhenTheStreamSessionOfAFailedOneReportedCopiedStreamsWithoutSamples() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.audioDelivery = copiedRenditions(2, 1);
    streams.duringNextCreation =
        next ->
            service.onCopiedStreamsWithoutSamples(withoutSamples(next.registration(), Set.of(2)));
    var failedSwitch = service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    assertThat(failedSwitch)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(retry -> {
          assertThat(retry.audioTrackPosition()).hasValue(1);
          assertThat(retry.streamsEndingEarly()).containsExactly(2);
        });
  }

  @Test
  @DisplayName(
      "Should play the next encode in Auto and keep the format change when a copied audio rendition"
          + " delivers no sample before Original's first encode is ready")
  void
      shouldPlayTheNextEncodeInAutoAndKeepTheFormatChangeWhenACopiedAudioRenditionDeliversNoSampleBeforeOriginalsFirstEncodeIsReady() {
    streams.copiesTheSource = false;
    streams.audioDelivery = copiedRenditions(1, 2);
    streams.duringNextCreation =
        creation ->
            service.onCopiedStreamsWithoutSamples(
                withoutSamples(creation.registration(), Set.of(2)));
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();

    var started = accepted(service.start(command));

    var recovered = service.access(request(started, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThatTheKeptEncodePlaysInAuto(recovered, PlaybackFormatChange.STARTED_WITH_ENCODE);
    assertThat(streams.createdCommands.getLast().streamsEndingEarly()).containsExactly(2);
  }

  @Test
  @DisplayName(
      "Should play the next encode in Auto after a failed copy when a copied audio rendition"
          + " delivers no sample before Original's first copy is ready")
  void
      shouldPlayTheNextEncodeInAutoAfterAFailedCopyWhenACopiedAudioRenditionDeliversNoSampleBeforeOriginalsFirstCopyIsReady() {
    streams.audioDelivery = copiedRenditions(1, 2);
    streams.duringNextCreation =
        creation -> {
          streams.copiesTheSource = false;
          service.onCopiedStreamsWithoutSamples(withoutSamples(creation.registration(), Set.of(2)));
        };
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();

    var started = accepted(service.start(command));

    var recovered = service.access(request(started, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThatTheKeptEncodePlaysInAuto(recovered, PlaybackFormatChange.COPY_FAILED);
  }

  @Test
  @DisplayName(
      "Should play the next encode in Auto after a failed copy when a copied audio rendition"
          + " delivers no sample after the streaming service evicted Original's ready copy")
  void
      shouldPlayTheNextEncodeInAutoAfterAFailedCopyWhenACopiedAudioRenditionDeliversNoSampleAfterTheStreamingServiceEvictedOriginalsReadyCopy() {
    streams.audioDelivery = copiedRenditions(1, 2);
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var initial = accepted(service.start(command));
    streams.sessions.remove(initial.currentFormatAttempt().streamSessionId());
    streams.copiesTheSource = false;

    service.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(2)));

    var recovered = service.access(request(initial, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThatTheKeptEncodePlaysInAuto(recovered, PlaybackFormatChange.COPY_FAILED);
  }

  @Test
  @DisplayName(
      "Should play the next encode in Auto after a failed copy when a copied audio rendition of"
          + " Original's copy with Dolby Vision on an HDR base delivers no sample")
  void
      shouldPlayTheNextEncodeInAutoAfterAFailedCopyWhenACopiedAudioRenditionOfOriginalsCopyWithDolbyVisionOnAnHdrBaseDeliversNoSample() {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    streams.audioDelivery = copiedRenditions(1, 2);
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var dolbyVisionCopy = accepted(service.start(command));
    streams.copiesTheSource = false;

    service.onCopiedStreamsWithoutSamples(withoutSamples(dolbyVisionCopy, Set.of(2)));

    var recovered = service.access(request(dolbyVisionCopy, command)).orElseThrow();
    assertThat(dolbyVisionCopy.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().videoDolbyVisionOutput())
                    .isPresent());
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThatTheKeptEncodePlaysInAuto(recovered, PlaybackFormatChange.COPY_FAILED);
  }

  @Test
  @DisplayName(
      "Should play the next encode in Auto and keep the format change when a copied audio rendition"
          + " delivers no sample before the encode that replaces Original's direct play is ready")
  void
      shouldPlayTheNextEncodeInAutoAndKeepTheFormatChangeWhenACopiedAudioRenditionDeliversNoSampleBeforeTheEncodeThatReplacesDirectPlayIsReady() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(playback, command);
    streams.copiesTheSource = false;
    streams.audioDelivery = copiedRenditions(1, 2);
    streams.duringNextCreation =
        creation ->
            playback.onCopiedStreamsWithoutSamples(
                withoutSamples(creation.registration(), Set.of(2)));

    playback.reportFormatFailure(report(directPlay, command).build());

    var recovered = playback.access(request(directPlay, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(3);
    assertThatTheKeptEncodePlaysInAuto(recovered, PlaybackFormatChange.DIRECT_PLAY_FAILED);
    assertThat(streams.createdCommands.getLast().streamsEndingEarly()).containsExactly(2);
  }

  @Test
  @DisplayName(
      "Should treat no named stream as ending early when the stream session of a pending audio"
          + " switch reports copied streams without samples after it failed")
  void
      shouldTreatNoNamedStreamAsEndingEarlyWhenTheStreamSessionOfAPendingAudioSwitchReportsCopiedStreamsWithoutSamplesAfterItFailed() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.audioDelivery = copiedRenditions(2, 1);
    streams.duringNextCreation =
        creation -> {
          service.onTerminalTranscodeFailure(
              terminalFailure(creation.registration(), TranscodeFailure.INVALID_SPECIFICATION));
          service.onCopiedStreamsWithoutSamples(withoutSamples(creation.registration(), Set.of(2)));
        };
    var failedSwitch = service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    assertThat(failedSwitch)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(retry -> assertThat(retry.streamsEndingEarly()).isEmpty());
  }

  @Test
  @DisplayName(
      "Should treat only the first report's streams as ending early when the stream session of a"
          + " pending audio switch reports copied streams without samples twice")
  void
      shouldTreatOnlyTheFirstReportsStreamsAsEndingEarlyWhenTheStreamSessionOfAPendingAudioSwitchReportsCopiedStreamsWithoutSamplesTwice() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.audioDelivery = copiedRenditions(2, 1);
    streams.duringNextCreation =
        creation -> {
          service.onCopiedStreamsWithoutSamples(withoutSamples(creation.registration(), Set.of(2)));
          service.onCopiedStreamsWithoutSamples(withoutSamples(creation.registration(), Set.of(1)));
        };
    service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(retry -> assertThat(retry.streamsEndingEarly()).containsExactly(2));
  }

  @Test
  @DisplayName(
      "Should play to the normal end and start no format attempt when the stream session of a"
          + " pending first format attempt that ended normally reports copied audio without"
          + " samples")
  void
      shouldPlayToTheNormalEndAndStartNoFormatAttemptWhenThePendingFirstFormatAttemptThatEndedNormallyReportsCopiedAudioWithoutSamples() {
    streams.audioDelivery = copiedRenditions(1, 2);
    streams.duringNextCreation =
        creation -> {
          endNormallyWhileStarting(creation.registration().streamSessionId());
          service.onCopiedStreamsWithoutSamples(withoutSamples(creation.registration(), Set.of(2)));
        };
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();

    var started = accepted(service.start(command));

    assertThat(started.formatAttemptCount()).isEqualTo(1);
    assertThat(readySession(started).getNormalEnd()).contains(Duration.ofSeconds(24));
    assertThat(streams.createdCommands).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should switch to the audio track and play to the normal end when the stream session of a"
          + " pending audio switch that ended normally reports copied audio without samples")
  void
      shouldSwitchToTheAudioTrackAndPlayToTheNormalEndWhenThePendingAudioSwitchThatEndedNormallyReportsCopiedAudioWithoutSamples() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.audioDelivery = copiedRenditions(2, 1);
    streams.duringNextCreation =
        creation -> {
          endNormallyWhileStarting(creation.registration().streamSessionId());
          service.onCopiedStreamsWithoutSamples(withoutSamples(creation.registration(), Set.of(2)));
        };

    var switched = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(readySession(switched).getNormalEnd()).contains(Duration.ofSeconds(24));
    assertThat(streams.createdCommands).hasSize(2);
  }

  @Test
  @DisplayName(
      "Should repeat the software encoder's codec family and spend a format attempt each time when"
          + " copied audio renditions of the software encode deliver no sample twice")
  void
      shouldRepeatTheSoftwareEncodersCodecFamilyAndSpendAFormatAttemptEachTimeWhenCopiedAudioRenditionsOfTheSoftwareEncodeDeliverNoSampleTwice() {
    streams.copiesTheSource = false;
    streams.audioDelivery = copiedRenditions(1, 2, 3);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    playback.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));
    var software = playback.access(request(initial, command)).orElseThrow();
    playback.onCopiedStreamsWithoutSamples(withoutSamples(software, Set.of(2)));
    var recovered = playback.access(request(initial, command)).orElseThrow();

    playback.onCopiedStreamsWithoutSamples(withoutSamples(recovered, Set.of(3)));

    assertThat(playback.access(request(initial, command)).orElseThrow().formatAttemptCount())
        .isEqualTo(3);
    assertThat(streams.createdCommands)
        .hasSize(4)
        .last()
        .satisfies(next -> {
          assertThat(next.softwareContinuation().map(SoftwareContinuation::codecFamily))
              .contains("h264");
          assertThat(next.streamsEndingEarly()).containsExactlyInAnyOrder(2, 3);
        });
  }

  @Test
  @DisplayName(
      "Should encode without the software encoder's codec family, before and after a later kept"
          + " video, when the copied multiplexed track of the software encode delivers no sample")
  void
      shouldEncodeWithoutTheSoftwareEncodersCodecFamilyWhenTheCopiedMultiplexedTrackOfTheSoftwareEncodeDeliversNoSample() {
    streams.copiesTheSource = false;
    streams.copiesTheAudioBesideAnEncode = true;
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    playback.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));
    var software = playback.access(request(initial, command)).orElseThrow();
    playback.onCopiedStreamsWithoutSamples(
        copiedVideoOrTrackWithoutSamples(
            software.currentFormatAttempt().registration(), Set.of(1)));
    var ladder = playback.access(request(initial, command)).orElseThrow();

    playback.onCopiedStreamsWithoutSamples(withoutSamples(ladder, Set.of(2)));

    assertThat(streams.createdCommands)
        .hasSize(4)
        .satisfies(commands -> {
          assertThat(commands.get(2).softwareContinuation()).isEmpty();
          assertThat(commands.get(2).excludedEncodeCodecFamilies()).isEmpty();
          assertThat(commands.get(3).softwareContinuation()).isEmpty();
        });
  }

  private void endNormallyWhileStarting(UUID streamSessionId) {
    streams
        .sessions
        .get(streamSessionId)
        .tryMarkShortCopy(new ShortCopy(3, Duration.ofSeconds(24), true));
  }

  private static void assertThatTheKeptEncodePlaysInAuto(
      PlaybackSessionSnapshot snapshot, PlaybackFormatChange formatChange) {
    assertThat(readySession(snapshot).getTranscodeDecision().transcodeMode().copiesVideo())
        .isFalse();
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.formatChange()).contains(formatChange);
    assertThat(snapshot.decisions())
        .extracting(PlaybackDecision::reasons)
        .last()
        .satisfies(reasons ->
            assertThat(reasons).first().isEqualTo(DecisionReason.COPIED_AUDIO_WITHOUT_SAMPLES));
  }

  private static void assertThatACopiedAudioRenditionWithoutSamplesKeptTheVideo(
      PlaybackSessionSnapshot snapshot, VideoQuality quality) {
    assertThat(snapshot.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(snapshot.playbackChoice()).isEqualTo(quality);
    assertThat(snapshot.formatChange()).isEmpty();
    assertThat(snapshot.decisions())
        .extracting(PlaybackDecision::reasons)
        .last()
        .satisfies(reasons ->
            assertThat(reasons).first().isEqualTo(DecisionReason.COPIED_AUDIO_WITHOUT_SAMPLES));
  }

  // ADR 0044: the requested variant whose hardware encoder fails continues on the software encoder
  // of the same codec, and the client reopens it through format recovery (worker#56).
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "HIGH_720P"})
  @DisplayName(
      "Should continue the encode in software without spending a format attempt when the requested"
          + " variant's hardware encoder fails")
  void shouldContinueTheEncodeInSoftwareWhenTheRequestedVariantsHardwareEncoderFails(
      VideoQuality quality) {
    streams.copiesTheSource = false;
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(1).build();
    var command = startCommand().options(qualityOptions(quality)).build();
    var initial = accepted(playback.start(command));

    playback.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    var continued = playback.access(request(initial, command)).orElseThrow();
    assertThat(continued.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(continued.formatAttemptCount()).isEqualTo(1);
    assertThat(continued.playbackChoice()).isEqualTo(quality);
    assertThat(continued.formatChange()).isEmpty();
    assertThat(continued.decisions())
        .extracting(PlaybackDecision::reasons)
        .last()
        .isEqualTo(List.of(DecisionReason.HARDWARE_ENCODER_FAILED));
    assertThat(streams.createdCommands.getLast())
        .satisfies(software -> {
          assertThat(software.softwareContinuation().map(SoftwareContinuation::codecFamily))
              .contains("h264");
          assertThat(software.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
          assertThat(software.excludedEncodeCodecFamilies()).isEmpty();
        });
    assertThat(streams.getAllSessions()).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should keep the format-attempt budget for a later format failure when a hardware encoder"
          + " failure continued the encode in software")
  void shouldKeepTheFormatAttemptBudgetWhenAHardwareEncoderFailureContinuedInSoftware() {
    streams.copiesTheSource = false;
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(2).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    playback.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));
    var continued = playback.access(request(initial, command)).orElseThrow();

    var recovered = playback.reportFormatFailure(report(continued, command).build()).orElseThrow();

    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(streams.createdCommands.getLast().excludedEncodeCodecFamilies())
        .containsExactly("h264");
    assertThat(streams.createdCommands.getLast().softwareContinuation()).isEmpty();
  }

  // ADR 0100: a failed HDR encode keeps only its format out of later format attempts, so the codec
  // family could otherwise return to the failed hardware encoder in 8-bit SDR.
  @Test
  @DisplayName(
      "Should keep the codec family off hardware encoders when the software continuation of an HDR"
          + " encode fails")
  void shouldKeepTheCodecFamilyOffHardwareEncodersWhenTheSoftwareContinuationOfAnHdrEncodeFails() {
    streams.copiesTheSource = false;
    streams.encodedCodecFamily = "hevc";
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(2).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    playback.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));
    var continued = playback.access(request(initial, command)).orElseThrow();

    playback.reportFormatFailure(report(continued, command).build()).orElseThrow();

    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(third -> {
          assertThat(third.excludedEncodeFormats())
              .containsExactly(EncodeFormat.hdr(VideoRange.PQ));
          assertThat(third.excludedEncodeCodecFamilies()).isEmpty();
          assertThat(third.excludedHardwareEncodeCodecFamilies()).containsExactly("hevc");
          assertThat(third.softwareContinuation()).isEmpty();
        });
  }

  // ADR 0106: Auto names only the recovery that the viewer sees, SDR after a format attempt that
  // played PQ. A recovery that keeps PQ, or that follows an SDR encode, names nothing.
  @ParameterizedTest(name = "{1} after {0}")
  @MethodSource("autoRecoveriesOfAPqSource")
  @DisplayName(
      "Should name HDR_NOT_KEPT in Auto only when the format attempt after a PQ encode plays SDR")
  void shouldNameHdrNotKeptInAutoOnlyWhenTheFormatAttemptAfterAPqEncodePlaysSdr(
      EncodeFormat first, EncodeFormat recovery, Optional<PlaybackFormatChange> expectedChange) {
    streams.copiesTheSource = false;
    streams.encodeFormat = first;
    streams.sourceProbe = pqSource();
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(2).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    streams.encodeFormat = recovery;

    var recovered = playback.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(initial.formatChange()).isEmpty();
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(recovered.formatChange()).isEqualTo(expectedChange);
  }

  static Stream<Arguments> autoRecoveriesOfAPqSource() {
    var pq = Named.of("PQ", EncodeFormat.hdr(VideoRange.PQ));
    var sdr = Named.of("8-bit SDR", EncodeFormat.SDR_8_BIT);
    return Stream.of(
        Arguments.of(pq, sdr, Optional.of(PlaybackFormatChange.HDR_NOT_KEPT)),
        Arguments.of(pq, pq, Optional.empty()),
        Arguments.of(sdr, sdr, Optional.empty()));
  }

  // ADR 0106: the playback session keeps its format change until it ends, also when a worker that
  // writes PQ connects before a later recovery encodes again.
  @Test
  @DisplayName(
      "Should keep HDR_NOT_KEPT when the encode after copied audio without samples plays PQ in a"
          + " fixed quality with the HDR choice")
  void shouldKeepHdrNotKeptWhenTheEncodeAfterCopiedAudioWithoutSamplesPlaysPq() {
    streams.copiesTheSource = false;
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;
    streams.sourceProbe = pqSource();
    streams.audioDelivery = copiedRenditions(1, 2);
    var options =
        StreamingOptions.builder()
            .quality(VideoQuality.HIGH_720P)
            .dynamicRange(DynamicRangeChoice.HDR)
            .build();
    var command = startCommand().options(options).build();
    var initial = accepted(service.start(command));
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);

    service.onCopiedStreamsWithoutSamples(withoutSamples(initial, Set.of(2)));

    var recovered = service.access(request(initial, command)).orElseThrow();
    assertThat(initial.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.PQ);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
  }

  // ADR 0106: a switch's stream session that fails before its first media segment never played
  // its SDR, so HDR_NOT_KEPT stays only when the format attempt on the earlier track plays SDR too.
  // The name stays while that format attempt starts, so a client shows no gap in it.
  @ParameterizedTest(name = "{0}")
  @MethodSource("returnsFromASwitchsSdrEncode")
  @DisplayName(
      "Should name HDR_NOT_KEPT only while SDR plays when an audio switch after a PQ encode plays"
          + " SDR and fails before its first media segment")
  void shouldNameHdrNotKeptOnlyWhileSdrPlaysWhenAnSdrSwitchAfterAPqEncodeReturnsBeforeItPlays(
      EncodeFormat returnFormat, Optional<PlaybackFormatChange> expectedChange) {
    streams.sourceProbe = pqSourceWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.copiesTheSource = false;
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);
    var command = startCommand().build();
    var pq = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;
    service.switchAudioTrack(audioSwitch(pq, command, 1));
    var sdr = service.access(request(pq, command)).orElseThrow();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.encodeFormat = returnFormat;
    var whileTheReturnStarts = new AtomicReference<PlaybackSessionSnapshot>();
    streams.beforeNextCreation =
        _ -> whileTheReturnStarts.set(service.access(request(pq, command)).orElseThrow());

    service.reportFormatFailure(report(sdr, command).build());

    var returned = service.access(request(pq, command)).orElseThrow();
    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(whileTheReturnStarts.get().formatChange())
        .contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(returned.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(returned.decisions().getLast().video().output().videoRange())
        .isEqualTo(returnFormat.range());
    assertThat(returned.formatChange()).isEqualTo(expectedChange);
    assertThat(streams.createdCommands.getLast().audioTrackPosition()).isEmpty();
  }

  static Stream<Arguments> returnsFromASwitchsSdrEncode() {
    return Stream.of(
        Arguments.of(
            Named.of("a return that plays PQ", EncodeFormat.hdr(VideoRange.PQ)), Optional.empty()),
        Arguments.of(
            Named.of("a return that plays SDR", EncodeFormat.SDR_8_BIT),
            Optional.of(PlaybackFormatChange.HDR_NOT_KEPT)));
  }

  // ADR 0106: a switch's stream session that fails before its first media segment never played
  // its PQ, so an SDR return names HDR_NOT_KEPT only when PQ played before the switch.
  @ParameterizedTest(name = "{0}")
  @MethodSource("formatsBeforeASwitchsUnplayedPqEncode")
  @DisplayName(
      "Should name HDR_NOT_KEPT after an SDR return only when PQ played before an audio switch whose"
          + " PQ encode fails before its first media segment")
  void shouldNameHdrNotKeptAfterAnSdrReturnOnlyWhenPqPlayedBeforeASwitchsUnplayedPqEncode(
      EncodeFormat earlierFormat, Optional<PlaybackFormatChange> expectedChange) {
    streams.sourceProbe = pqSourceWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.copiesTheSource = false;
    streams.encodeFormat = earlierFormat;
    var command = startCommand().build();
    var earlier = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);
    service.switchAudioTrack(audioSwitch(earlier, command, 1));
    var pq = service.access(request(earlier, command)).orElseThrow();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;

    service.reportFormatFailure(report(pq, command).build());

    var returned = service.access(request(earlier, command)).orElseThrow();
    assertThat(earlier.formatChange()).isEmpty();
    assertThat(pq.decisions().getLast().video().output().videoRange()).isEqualTo(VideoRange.PQ);
    assertThat(pq.formatChange()).isEmpty();
    assertThat(returned.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(returned.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.SDR);
    assertThat(returned.formatChange()).isEqualTo(expectedChange);
  }

  static Stream<Arguments> formatsBeforeASwitchsUnplayedPqEncode() {
    return Stream.of(
        Arguments.of(Named.of("SDR before the switch", EncodeFormat.SDR_8_BIT), Optional.empty()),
        Arguments.of(
            Named.of("PQ before the switch", EncodeFormat.hdr(VideoRange.PQ)),
            Optional.of(PlaybackFormatChange.HDR_NOT_KEPT)));
  }

  // ADR 0106: SDR played before the switch, so the playback session keeps HDR_NOT_KEPT until it
  // ends, even where the format attempt on the earlier track plays PQ again.
  @Test
  @DisplayName(
      "Should keep HDR_NOT_KEPT when an audio switch after SDR replaced a PQ encode fails before its"
          + " first media segment and the earlier track plays PQ again")
  void shouldKeepHdrNotKeptWhenASwitchAfterSdrReplacedAPqEncodeReturnsToPq() {
    streams.sourceProbe = pqSourceWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.copiesTheSource = false;
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);
    var command = startCommand().build();
    var pq = accepted(service.start(command));
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;
    var sdr = service.reportFormatFailure(report(pq, command).build()).orElseThrow();
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    service.switchAudioTrack(audioSwitch(sdr, command, 1));
    var switched = service.access(request(pq, command)).orElseThrow();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);

    service.reportFormatFailure(report(switched, command).build());

    var returned = service.access(request(pq, command)).orElseThrow();
    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(returned.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(returned.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.PQ);
    assertThat(returned.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
  }

  // ADR 0106: the first switch's SDR never played, but the second switch's SDR did, so the playback
  // session keeps the HDR_NOT_KEPT that the second one named.
  @Test
  @DisplayName(
      "Should keep HDR_NOT_KEPT when PQ plays again after a second audio switch played SDR and the"
          + " first one failed before its first media segment")
  void shouldKeepHdrNotKeptWhenPqPlaysAgainAfterASecondSwitchPlayedSdrAndTheFirstNeverPlayed() {
    streams.sourceProbe = pqSourceWithTwoAudioTracks();
    streams.copiesTheSource = false;
    var command = startCommand().build();
    playEnglishAudioIn(EncodeFormat.hdr(VideoRange.PQ));
    var pq = accepted(service.start(command));
    playFrenchAudioIn(EncodeFormat.SDR_8_BIT);
    service.switchAudioTrack(audioSwitch(pq, command, 1));
    var unplayedSdr = service.access(request(pq, command)).orElseThrow();
    playEnglishAudioIn(EncodeFormat.hdr(VideoRange.PQ));
    service.reportFormatFailure(report(unplayedSdr, command).build());
    var returned = service.access(request(pq, command)).orElseThrow();
    playFrenchAudioIn(EncodeFormat.SDR_8_BIT);
    service.switchAudioTrack(audioSwitch(returned, command, 1));
    var playedSdr = service.access(request(pq, command)).orElseThrow();
    service.onMediaSegmentStored(
        new MediaSegmentStoredEvent(
            playedSdr.currentFormatAttempt().registration(), "segment0.m4s"));
    playEnglishAudioIn(EncodeFormat.hdr(VideoRange.PQ));

    service.switchAudioTrack(audioSwitch(playedSdr, command, 0));

    var pqAgain = service.access(request(pq, command)).orElseThrow();
    assertThat(unplayedSdr.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.SDR);
    assertThat(returned.formatChange()).isEmpty();
    assertThat(playedSdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(pqAgain.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(pqAgain.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.PQ);
    assertThat(pqAgain.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
  }

  // ADR 0106: neither switch played, so the first one's PQ is no HDR that a later SDR encode loses.
  @Test
  @DisplayName(
      "Should name no HDR_NOT_KEPT when SDR plays again after a switch's PQ encode and a later"
          + " switch's SDR encode both failed before their first media segments")
  void shouldNameNoHdrNotKeptWhenSdrPlaysAgainAfterAPqSwitchAndAnSdrSwitchNeverPlayed() {
    streams.sourceProbe = pqSourceWithTwoAudioTracks();
    streams.copiesTheSource = false;
    var command = startCommand().build();
    playEnglishAudioIn(EncodeFormat.SDR_8_BIT);
    var sdr = accepted(service.start(command));
    playFrenchAudioIn(EncodeFormat.hdr(VideoRange.PQ));
    service.switchAudioTrack(audioSwitch(sdr, command, 1));
    var unplayedPq = service.access(request(sdr, command)).orElseThrow();
    playEnglishAudioIn(EncodeFormat.SDR_8_BIT);
    service.reportFormatFailure(report(unplayedPq, command).build());
    var returned = service.access(request(sdr, command)).orElseThrow();
    playFrenchAudioIn(EncodeFormat.SDR_8_BIT);
    service.switchAudioTrack(audioSwitch(returned, command, 1));
    var unplayedSdr = service.access(request(sdr, command)).orElseThrow();
    playEnglishAudioIn(EncodeFormat.SDR_8_BIT);

    service.reportFormatFailure(report(unplayedSdr, command).build());

    var returnedAgain = service.access(request(sdr, command)).orElseThrow();
    assertThat(unplayedPq.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.PQ);
    assertThat(returnedAgain.currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(returnedAgain.decisions()).hasSize(5);
    assertThat(returnedAgain.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.SDR);
    assertThat(returnedAgain.formatChange()).isEmpty();
  }

  // ADR 0106: the return never starts, so its recovery settles whether the switch's SDR played.
  @Test
  @DisplayName(
      "Should take back HDR_NOT_KEPT when the return from a switch's unplayed SDR encode fails as it"
          + " starts and its recovery plays PQ")
  void shouldTakeBackHdrNotKeptWhenTheReturnFromAnUnplayedSdrSwitchFailsAndItsRecoveryPlaysPq() {
    streams.sourceProbe = pqSourceWithTwoAudioTracks();
    streams.copiesTheSource = false;
    var command = startCommand().build();
    playEnglishAudioIn(EncodeFormat.hdr(VideoRange.PQ));
    var pq = accepted(service.start(command));
    playFrenchAudioIn(EncodeFormat.SDR_8_BIT);
    service.switchAudioTrack(audioSwitch(pq, command, 1));
    var unplayedSdr = service.access(request(pq, command)).orElseThrow();
    playEnglishAudioIn(EncodeFormat.hdr(VideoRange.PQ));
    streams.duringNextCreation =
        returning ->
            service.onCopiedStreamsWithoutSamples(
                withoutSamples(returning.registration(), Set.of(1)));

    service.reportFormatFailure(report(unplayedSdr, command).build());

    var recovered = service.access(request(pq, command)).orElseThrow();
    assertThat(unplayedSdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(streams.createdCommands.getLast().streamsEndingEarly()).containsExactly(1);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.decisions())
        .extracting(decision -> decision.video().output().videoRange())
        .containsExactly(VideoRange.PQ, VideoRange.SDR, VideoRange.PQ);
    assertThat(recovered.formatChange()).isEmpty();
  }

  // ADR 0106: the switch decided PQ twice, and neither PQ encode played.
  @Test
  @DisplayName(
      "Should name no HDR_NOT_KEPT when SDR plays again after a switch's PQ encode and its software"
          + " continuation both failed before their first media segments")
  void shouldNameNoHdrNotKeptWhenASwitchsPqEncodeAndItsSoftwareContinuationNeverPlayed() {
    streams.sourceProbe = pqSourceWithTwoAudioTracks();
    streams.copiesTheSource = false;
    var command = startCommand().build();
    playEnglishAudioIn(EncodeFormat.SDR_8_BIT);
    var sdr = accepted(service.start(command));
    playFrenchAudioIn(EncodeFormat.hdr(VideoRange.PQ));
    service.switchAudioTrack(audioSwitch(sdr, command, 1));
    var pq = service.access(request(sdr, command)).orElseThrow();
    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(pq.currentFormatAttempt().registration()));
    var continued = service.access(request(sdr, command)).orElseThrow();
    playEnglishAudioIn(EncodeFormat.SDR_8_BIT);
    streams.nextRejections.add(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());

    service.reportFormatFailure(report(continued, command).build());

    var recovered = service.access(request(sdr, command)).orElseThrow();
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.decisions())
        .extracting(decision -> decision.video().output().videoRange())
        .containsExactly(VideoRange.SDR, VideoRange.PQ, VideoRange.PQ, VideoRange.SDR);
    assertThat(recovered.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThat(recovered.formatChange()).isEmpty();
  }

  private void playEnglishAudioIn(EncodeFormat format) {
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.encodeFormat = format;
  }

  private void playFrenchAudioIn(EncodeFormat format) {
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.encodeFormat = format;
  }

  // The switch beside a Dolby Vision copy on a PQ base ends that copy when its SDR encode starts,
  // and its failure before its first media segment returns to the copy (ADR 0106).
  @Test
  @DisplayName(
      "Should name HDR_NOT_KEPT when an audio switch beside a PQ copy encodes SDR, and take it back"
          + " when the encode fails before its first media segment and the copy plays again")
  void shouldTakeBackHdrNotKeptWhenASwitchsSdrEncodeBesideAPqCopyFailsBeforeItsFirstSegment() {
    streams.sourceProbe = pqSourceWithTwoAudioTracks();
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var copy = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.copiesTheSource = false;
    service.switchAudioTrack(audioSwitch(copy, command, 1));
    var sdr = service.access(request(copy, command)).orElseThrow();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.copiesTheSource = true;

    service.reportFormatFailure(report(sdr, command).build());

    var returned = service.access(request(copy, command)).orElseThrow();
    assertThat(sdr.decisions().getLast().video().output().videoRange()).isEqualTo(VideoRange.SDR);
    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(returned.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(returned.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.PQ);
    assertThat(returned.formatChange()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should name COPY_FAILED when a fixed quality's return to its PQ copy after a switch's"
          + " unplayed SDR encode mismatches before creation returns and the encode after it plays"
          + " PQ")
  void shouldNameCopyFailedWhenAFixedQualitysReturnAfterAnUnplayedSdrSwitchMismatches() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(2).build();
    streams.sourceProbe = pqSourceWithTwoAudioTracks();
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var copy = accepted(playback.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.copiesTheSource = false;
    playback.switchAudioTrack(audioSwitch(copy, command, 1));
    drain(work);
    var sdr = playback.access(request(copy, command)).orElseThrow();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.copiesTheSource = true;
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);
    streams.duringNextCreation =
        child ->
            playback.onVideoCopyOutputMismatch(
                new VideoCopyOutputMismatchEvent(
                    child.registration(), UUID.randomUUID(), "default"));

    playback.reportFormatFailure(report(sdr, command).build());
    drain(work);

    var recovered = playback.access(request(copy, command)).orElseThrow();
    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.HIGH_720P);
    assertThat(recovered.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.PQ);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
  }

  private static MediaProbe pqSourceWithTwoAudioTracks() {
    return pqSource().toBuilder().streams(probeWithTwoAudioTracks().streams()).build();
  }

  // An HDR10 source without Dolby Vision.
  private static MediaProbe pqSource() {
    return defaultProbeBuilder()
        .videoPlaybackFacts(
            Optional.of(
                VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                    .dynamicRange(
                        VideoPlaybackFactsFixture.rangeWithoutEnhancement(CompatibleBase.PQ))
                    .build()))
        .build();
  }

  // ADR 0100: a fixed quality whose PQ encode cannot continue in software plays SDR in a new format
  // attempt, and the playback session's listeners hear of that change before the SDR encode starts.
  @Test
  @DisplayName(
      "Should announce the SDR encode before it starts when no stream session can continue a fixed"
          + " quality's PQ encode in software")
  void shouldAnnounceTheSdrEncodeBeforeItStartsWhenNoStreamSessionCanContinueAPqEncode() {
    streams.copiesTheSource = false;
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);
    streams.sourceProbe = pqSource();
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var initial = accepted(service.start(command));
    streams.nextRejections.add(new CreateStreamSessionRejection.NoEligibleVideoFormat());
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;
    var changesWhenTheContinuationStarted = new AtomicLong();
    var changesWhenTheSdrEncodeStarted = new AtomicLong();
    streams.beforeNextCreation = _ -> changesWhenTheContinuationStarted.set(changesOf(initial));
    streams.duringNextCreation = _ -> changesWhenTheSdrEncodeStarted.set(changesOf(initial));

    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    var sdr = service.access(request(initial, command)).orElseThrow();
    assertThat(sdr.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(sdr.decisions().getLast().video().output().videoRange()).isEqualTo(VideoRange.SDR);
    assertThat(sdr.formatAttemptCount()).isEqualTo(2);
    assertThat(sdr.playbackChoice()).isEqualTo(VideoQuality.HIGH_720P);
    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(changesWhenTheSdrEncodeStarted.get())
        .isEqualTo(changesWhenTheContinuationStarted.get() + 1);
    assertThat(streams.createdCommands).hasSize(3);
  }

  @Test
  @DisplayName(
      "Should announce no change when a playback session closes while the software continuation"
          + " of its PQ encode starts and no stream session can continue it")
  void shouldAnnounceNoChangeWhenAPlaybackSessionClosesWhileItsRefusedPqContinuationStarts() {
    streams.copiesTheSource = false;
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.rejection = new CreateStreamSessionRejection.NoEligibleVideoFormat();
    streams.beforeNextCreation =
        _ -> {
          service.close(request(initial, command));
          events.clear();
        };

    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
    assertThat(streams.createdCommands).hasSize(2);
  }

  // ADR 0100: the client plays the PQ that Auto gave up after the refused continuation, so its
  // declaration is not why playback ends.
  @Test
  @DisplayName(
      "Should end playback for the software continuation's lack of capacity when Auto's next format"
          + " attempt finds no eligible video format")
  void
      shouldEndPlaybackForTheContinuationsLackOfCapacityWhenAutosNextAttemptFindsNoEligibleFormat() {
    var lackOfCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();

    var failed =
        failAPqEncodeThatCannotContinue(
            lackOfCapacity, new CreateStreamSessionRejection.NoEligibleVideoFormat());

    assertThat(failed.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            attempt ->
                assertThat(attempt.reason())
                    .isEqualTo(new PlaybackSessionFailure.CreationRejected(lackOfCapacity)));
    assertThat(streams.createdCommands).hasSize(3);
  }

  @Test
  @DisplayName(
      "Should end playback for the lack of capacity of Auto's next format attempt when the software"
          + " continuation before it found no eligible video format")
  void shouldEndPlaybackForTheNextAttemptsLackOfCapacityWhenTheContinuationFoundNoEligibleFormat() {
    var lackOfCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();

    var failed =
        failAPqEncodeThatCannotContinue(
            new CreateStreamSessionRejection.NoEligibleVideoFormat(), lackOfCapacity);

    assertThat(failed.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            attempt ->
                assertThat(attempt.reason())
                    .isEqualTo(new PlaybackSessionFailure.CreationRejected(lackOfCapacity)));
    assertThat(streams.createdCommands).hasSize(3);
  }

  // Auto's PQ encode loses its hardware encoder. The stream service refuses the software
  // continuation, and then Auto's next format attempt, with these rejections.
  private PlaybackSessionSnapshot failAPqEncodeThatCannotContinue(
      CreateStreamSessionRejection continuationRejection,
      CreateStreamSessionRejection nextAttemptRejection) {
    streams.copiesTheSource = false;
    streams.encodeFormat = EncodeFormat.hdr(VideoRange.PQ);
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.nextRejections.add(continuationRejection);
    streams.nextRejections.add(nextAttemptRejection);

    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    return service.access(request(initial, command)).orElseThrow();
  }

  // ADR 0100: the recovery after a software continuation encodes in software too, so its refusal
  // fails the PQ or HLG encode as the continuation's refusal does. The refused recovery never
  // started, so the SDR encode after it takes its format attempt.
  @ParameterizedTest(name = "{0}")
  @MethodSource("hdrEncodeFormats")
  @DisplayName(
      "Should play SDR in the recovery's format attempt when the worker refuses Auto's recovery"
          + " from copied audio without samples after a PQ or HLG software continuation")
  void shouldPlaySdrInTheRecoverysFormatAttemptWhenAutosRecoveryAfterAnHdrContinuationIsRefused(
      EncodeFormat hdr) {
    streams.audioDelivery = copiedRenditions(1, 2);
    var command = startCommand().build();
    var continued = continueAutosEncodeInSoftware(command, hdr);
    streams.nextRejections.add(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;

    service.onCopiedStreamsWithoutSamples(withoutSamples(continued, Set.of(2)));

    var sdr = service.access(request(continued, command)).orElseThrow();
    assertThat(sdr.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(sdr.formatAttemptCount()).isEqualTo(2);
    assertThat(sdr.decisions())
        .extracting(PlaybackDecision::formatAttempt)
        .containsExactly(1, 2, 3);
    assertThat(sdr.decisions().getLast().reasons()).startsWith(DecisionReason.ENCODE_FAILED);
    assertThat(streams.createdCommands)
        .hasSize(4)
        .last()
        .satisfies(next -> {
          assertThat(next.softwareContinuation()).isEmpty();
          assertThat(next.excludedEncodeFormats()).containsExactly(hdr);
          assertThat(next.streamsEndingEarly()).containsExactly(2);
        });
  }

  // ADR 0106 returns a refused switch to the earlier track, which encodes in software as the
  // software continuation did. The return's refusal fails the PQ or HLG encode in the same way.
  @ParameterizedTest(name = "{0}")
  @MethodSource("hdrEncodeFormats")
  @DisplayName(
      "Should play SDR on the earlier track when the worker refuses Auto's audio switch and then"
          + " the return to the earlier track after a PQ or HLG software continuation")
  void shouldPlaySdrOnTheEarlierTrackWhenTheReturnAfterAnHdrContinuationIsRefused(
      EncodeFormat hdr) {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var continued = continueAutosEncodeInSoftware(command, hdr);
    var lackOfCapacity = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    streams.nextRejections.add(lackOfCapacity);
    streams.nextRejections.add(lackOfCapacity);
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;

    service.switchAudioTrack(audioSwitch(continued, command, 1));

    var sdr = service.access(request(continued, command)).orElseThrow();
    assertThat(sdr.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(sdr.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands)
        .hasSize(5)
        .last()
        .satisfies(next -> {
          assertThat(next.softwareContinuation()).isEmpty();
          assertThat(next.excludedEncodeFormats()).containsExactly(hdr);
          assertThat(next.audioTrackPosition()).isEmpty();
        });
  }

  // ADR 0106: an audio switch whose job fails to start during a PQ or HLG continuation returns to
  // the earlier track. When that return is refused or fails to start too, SDR on the earlier track
  // plays in its place. The call reads its answer before the executor starts that recovery.
  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("hdrFormatsAndFailuresOfTheReturn")
  @DisplayName(
      "Should name the audio switch while SDR plays the earlier track when the return of a PQ or"
          + " HLG continuation fails during the switch")
  void shouldNameTheAudioSwitchWhileSdrPlaysTheEarlierTrackWhenTheReturnFailsDuringTheSwitch(
      EncodeFormat hdr, boolean returnRefused) {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(2).build();
    var command = startCommand().build();
    encodeInHevcBesideAReplacementAudioTrack(hdr);
    var continued = continueTheEncodeInSoftware(playback, work, command);
    streams.beforeNextCreation =
        _ -> {
          failTheNextCreation(returnRefused);
          throw noWorkerRunsTheSoftwareEncode();
        };
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;

    var answer = playback.switchAudioTrack(audioSwitch(continued, command, 1));
    var whileTheRecoveryWaits = playback.access(request(continued, command)).orElseThrow();
    drain(work);

    var sdr = playback.access(request(continued, command)).orElseThrow();
    assertThat(answer)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThat(whileTheRecoveryWaits.currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThatSdrPlaysTheEarlierTrack(sdr);
    assertThat(sdr.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
  }

  // The same switch answered first and failed before its first media segment afterwards, so the
  // snapshot is the client's only news of the failed switch.
  @ParameterizedTest(name = "{0}, {1}")
  @MethodSource("hdrFormatsAndFailuresOfTheReturn")
  @DisplayName(
      "Should name the audio switch while SDR plays the earlier track when the return of a PQ or"
          + " HLG continuation fails after the switch answered")
  void shouldNameTheAudioSwitchWhileSdrPlaysTheEarlierTrackWhenTheReturnFailsAfterTheAnswer(
      EncodeFormat hdr, boolean returnRefused) {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(2).build();
    var command = startCommand().build();
    encodeInHevcBesideAReplacementAudioTrack(hdr);
    var continued = continueTheEncodeInSoftware(playback, work, command);
    var answer = playback.switchAudioTrack(audioSwitch(continued, command, 1));
    drain(work);
    var switched = playback.access(request(continued, command)).orElseThrow();
    failTheNextCreation(returnRefused);
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;

    playback.reportFormatFailure(report(switched, command).build());
    var whileTheReturnWaits = playback.access(request(continued, command)).orElseThrow();
    drain(work);

    var sdr = playback.access(request(continued, command)).orElseThrow();
    assertThat(answer).isInstanceOf(Outcome.Accepted.class);
    assertThat(whileTheReturnWaits.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThatSdrPlaysTheEarlierTrack(sdr);
    assertThat(sdr.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
  }

  static Stream<Arguments> hdrFormatsAndFailuresOfTheReturn() {
    return Stream.of(
        Arguments.of(Named.of("PQ", EncodeFormat.hdr(VideoRange.PQ)), returnRefused(true)),
        Arguments.of(Named.of("PQ", EncodeFormat.hdr(VideoRange.PQ)), returnRefused(false)),
        Arguments.of(Named.of("HLG", EncodeFormat.hdr(VideoRange.HLG)), returnRefused(true)),
        Arguments.of(Named.of("HLG", EncodeFormat.hdr(VideoRange.HLG)), returnRefused(false)));
  }

  private static Named<Boolean> returnRefused(boolean refused) {
    if (refused) {
      return Named.of("the return refused", true);
    }

    return Named.of("the return's job failing to start", false);
  }

  @ParameterizedTest
  @EnumSource(ReturnFailure.class)
  @DisplayName(
      "Should name the audio switch while a recovery of the return plays the earlier track when"
          + " the return fails after it played")
  void shouldNameTheAudioSwitchWhileARecoveryOfTheReturnPlaysWhenTheReturnFailsAfterItPlayed(
      ReturnFailure failure) {
    encodeInHevcBesideAReplacementAudioTrack(EncodeFormat.SDR_8_BIT);
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    service.switchAudioTrack(audioSwitch(initial, command, 1));
    var switched = service.access(request(initial, command)).orElseThrow();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    service.reportFormatFailure(report(switched, command).build());
    var returned = service.access(request(initial, command)).orElseThrow();

    failTheReturn(failure, returned, command);

    var recovered = service.access(request(initial, command)).orElseThrow();
    assertThat(returned.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.currentFormatAttempt().streamSessionId())
        .isNotEqualTo(returned.currentFormatAttempt().streamSessionId());
    assertThat(streams.createdCommands.getLast().audioTrackPosition()).isEmpty();
    assertThat(recovered.trackSwitchFailure()).contains(SwitchedTrack.AUDIO);
  }

  enum ReturnFailure {
    HARDWARE_ENCODER_FAILURE,
    FORMAT_ERROR,
    COPIED_AUDIO_WITHOUT_SAMPLES
  }

  private void failTheReturn(
      ReturnFailure failure,
      PlaybackSessionSnapshot returned,
      StartPlaybackSessionCommand command) {
    var playing = returned.currentFormatAttempt().registration();
    switch (failure) {
      case HARDWARE_ENCODER_FAILURE ->
          service.onRequestedVariantHardwareEncoderFailed(hardwareEncoderFailure(playing));
      case FORMAT_ERROR -> service.reportFormatFailure(report(returned, command).build());
      case COPIED_AUDIO_WITHOUT_SAMPLES ->
          service.onCopiedStreamsWithoutSamples(withoutSamples(playing, Set.of(1)));
    }
  }

  private void encodeInHevcBesideAReplacementAudioTrack(EncodeFormat format) {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.copiesTheSource = false;
    streams.encodedCodecFamily = "hevc";
    streams.encodeFormat = format;
  }

  private PlaybackSessionSnapshot continueTheEncodeInSoftware(
      PlaybackSessionService playback,
      ConcurrentLinkedQueue<Runnable> work,
      StartPlaybackSessionCommand command) {
    var initial = accepted(playback.start(command));
    drain(work);
    playback.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));
    drain(work);
    return playback.access(request(initial, command)).orElseThrow();
  }

  private void failTheNextCreation(boolean refused) {
    if (refused) {
      streams.nextRejections.add(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
      return;
    }

    streams.beforeNextCreation =
        _ -> {
          throw noWorkerRunsTheSoftwareEncode();
        };
  }

  private void assertThatSdrPlaysTheEarlierTrack(PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(snapshot.decisions().getLast().video().output().videoRange())
        .isEqualTo(VideoRange.SDR);
    assertThat(streams.createdCommands.getLast().audioTrackPosition()).isEmpty();
  }

  // ADR 0100: a continuation whose job fails to start fails the encode as a refused continuation
  // does, so Auto gives up the range or the bit depth rather than ending playback.
  @ParameterizedTest(name = "{0}")
  @MethodSource("formatsThatAFailedContinuationGivesUp")
  @DisplayName(
      "Should play 8-bit SDR when the job of Auto's PQ, HLG or 10-bit SDR software continuation"
          + " fails to start")
  void shouldPlay8BitSdrWhenTheJobOfAutosSoftwareContinuationFailsToStart(EncodeFormat format) {
    streams.copiesTheSource = false;
    streams.encodedCodecFamily = "hevc";
    streams.encodeFormat = format;
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.beforeNextCreation =
        _ -> {
          throw noWorkerRunsTheSoftwareEncode();
        };
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;

    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    var sdr = service.access(request(initial, command)).orElseThrow();
    assertThat(sdr.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(sdr.formatAttemptCount()).isEqualTo(2);
    assertThat(sdr.decisions()).extracting(PlaybackDecision::formatAttempt).containsExactly(1, 2);
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(next -> {
          assertThat(next.softwareContinuation()).isEmpty();
          assertThat(next.excludedEncodeFormats()).containsExactly(format);
        });
  }

  static Stream<Arguments> formatsThatAFailedContinuationGivesUp() {
    return Stream.of(
        Arguments.of(Named.of("PQ", EncodeFormat.hdr(VideoRange.PQ))),
        Arguments.of(Named.of("HLG", EncodeFormat.hdr(VideoRange.HLG))),
        Arguments.of(Named.of("10-bit SDR", EncodeFormat.SDR_10_BIT)));
  }

  // An 8-bit SDR encode has no range to give up, and Auto's last format attempt leaves no other
  // format attempt, so playback ends as a failed start (ADR 0100).
  @ParameterizedTest(name = "{0}")
  @MethodSource("continuationsWhoseFailedStartEndsPlayback")
  @DisplayName(
      "Should end playback as a failed start when the job of a software continuation fails to start"
          + " and no other format attempt can follow")
  void shouldEndPlaybackAsAFailedStartWhenAContinuationFailsToStartWithoutAnotherFormatAttempt(
      EncodeFormat format, int maximumFormatAttempts) {
    streams.copiesTheSource = false;
    streams.encodeFormat = format;
    var playback =
        serviceRunning(Runnable::run).maximumFormatAttempts(maximumFormatAttempts).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    streams.beforeNextCreation =
        _ -> {
          throw noWorkerRunsTheSoftwareEncode();
        };

    playback.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    var failed = playback.access(request(initial, command)).orElseThrow();
    assertThat(failed.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            attempt ->
                assertThat(attempt.reason()).isEqualTo(new PlaybackSessionFailure.StartupFailed()));
    assertThat(streams.createdCommands).hasSize(2);
  }

  static Stream<Arguments> continuationsWhoseFailedStartEndsPlayback() {
    return Stream.of(
        Arguments.of(Named.of("an 8-bit SDR encode", EncodeFormat.SDR_8_BIT), 2),
        Arguments.of(
            Named.of("a PQ encode in Auto's last format attempt", EncodeFormat.hdr(VideoRange.PQ)),
            1));
  }

  // ADR 0100: a fixed quality's PQ encode whose continuation fails to start plays SDR at the same
  // fixed quality, as after a refused continuation.
  @Test
  @DisplayName(
      "Should play 8-bit SDR at the same fixed quality and name HDR_NOT_KEPT when the job of the"
          + " software continuation of its PQ encode fails to start")
  void shouldPlay8BitSdrAndNameHdrNotKeptWhenTheJobOfAFixedQualitysPqContinuationFailsToStart() {
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var initial = startAFixedQualitysEncode(command, EncodeFormat.hdr(VideoRange.PQ));
    streams.beforeNextCreation =
        _ -> {
          throw noWorkerRunsTheSoftwareEncode();
        };
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;

    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    var sdr = service.access(request(initial, command)).orElseThrow();
    assertThat(sdr.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(sdr.decisions().getLast().video().output().videoRange()).isEqualTo(VideoRange.SDR);
    assertThat(sdr.formatAttemptCount()).isEqualTo(2);
    assertThat(sdr.playbackChoice()).isEqualTo(VideoQuality.HIGH_720P);
    assertThat(sdr.formatChange()).contains(PlaybackFormatChange.HDR_NOT_KEPT);
    assertThat(streams.createdCommands.getLast().excludedEncodeFormats())
        .containsExactly(EncodeFormat.hdr(VideoRange.PQ));
  }

  // A fixed quality never plays a lower bit depth than its 10-bit SDR encode (ADR 0100).
  @Test
  @DisplayName(
      "Should end a fixed quality's playback as a failed start when the job of the software"
          + " continuation of its 10-bit SDR encode fails to start")
  void shouldEndAFixedQualitysPlaybackAsAFailedStartWhenIts10BitSdrContinuationFailsToStart() {
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var initial = startAFixedQualitysEncode(command, EncodeFormat.SDR_10_BIT);
    streams.beforeNextCreation =
        _ -> {
          throw noWorkerRunsTheSoftwareEncode();
        };

    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    var failed = service.access(request(initial, command)).orElseThrow();
    assertThat(failed.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            attempt ->
                assertThat(attempt.reason()).isEqualTo(new PlaybackSessionFailure.StartupFailed()));
    assertThat(streams.createdCommands).hasSize(2);
  }

  // The command's fixed quality encodes a PQ source in this format on a hardware HEVC encoder.
  private PlaybackSessionSnapshot startAFixedQualitysEncode(
      StartPlaybackSessionCommand command, EncodeFormat format) {
    streams.copiesTheSource = false;
    streams.encodedCodecFamily = "hevc";
    streams.encodeFormat = format;
    streams.sourceProbe = pqSource();
    return accepted(service.start(command));
  }

  @Test
  @DisplayName(
      "Should play SDR in the recovery's format attempt when the job of Auto's recovery from"
          + " copied audio without samples after a PQ software continuation fails to start")
  void shouldPlaySdrInTheRecoverysFormatAttemptWhenAutosRecoveryAfterAPqContinuationFailsToStart() {
    streams.audioDelivery = copiedRenditions(1, 2);
    var command = startCommand().build();
    var continued = continueAutosEncodeInSoftware(command, EncodeFormat.hdr(VideoRange.PQ));
    streams.beforeNextCreation =
        _ -> {
          throw noWorkerRunsTheSoftwareEncode();
        };
    streams.encodeFormat = EncodeFormat.SDR_8_BIT;

    service.onCopiedStreamsWithoutSamples(withoutSamples(continued, Set.of(2)));

    var sdr = service.access(request(continued, command)).orElseThrow();
    assertThat(sdr.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(sdr.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands.getLast().softwareContinuation()).isEmpty();
  }

  private static TranscodeException noWorkerRunsTheSoftwareEncode() {
    return new TranscodeException("No connected transcode worker runs this software encode");
  }

  static Stream<Arguments> hdrEncodeFormats() {
    return Stream.of(
        Arguments.of(Named.of("PQ", EncodeFormat.hdr(VideoRange.PQ))),
        Arguments.of(Named.of("HLG", EncodeFormat.hdr(VideoRange.HLG))));
  }

  // Auto encodes in this format on a hardware HEVC encoder. That encoder fails, so the encode
  // continues on the software encoder.
  private PlaybackSessionSnapshot continueAutosEncodeInSoftware(
      StartPlaybackSessionCommand command, EncodeFormat format) {
    streams.copiesTheSource = false;
    streams.encodedCodecFamily = "hevc";
    streams.encodeFormat = format;
    var initial = accepted(service.start(command));
    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));
    return service.access(request(initial, command)).orElseThrow();
  }

  // ADR 0100: the hardware encoder of a switch's stream session can fail before the playback
  // session adopts that stream session. The failure counts, and the switch continues in software.
  @ParameterizedTest(name = "{0}")
  @MethodSource("whetherTheSwitchStartsBesideACopy")
  @DisplayName(
      "Should continue the switch's encode in software when its hardware encoder fails while the"
          + " switch's stream session starts")
  void shouldContinueTheSwitchsEncodeInSoftwareWhenItsHardwareEncoderFailsWhileItStarts(
      boolean besideACopy) {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.copiesTheSource = besideACopy;
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(1).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    streams.copiesTheSource = false;
    streams.duringNextCreation =
        switchCommand ->
            playback.onRequestedVariantHardwareEncoderFailed(
                hardwareEncoderFailure(switchCommand.registration()));

    var switched = playback.switchAudioTrack(audioSwitch(initial, command, 1));

    assertThat(switched).isInstanceOf(Outcome.Accepted.class);
    var continued = playback.access(request(initial, command)).orElseThrow();
    assertThat(continued.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(continued.formatAttemptCount()).isEqualTo(1);
    assertThat(continued.decisions())
        .extracting(PlaybackDecision::reasons)
        .last()
        .isEqualTo(List.of(DecisionReason.HARDWARE_ENCODER_FAILED));
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(software -> {
          assertThat(software.softwareContinuation().map(SoftwareContinuation::codecFamily))
              .contains("h264");
          assertThat(software.excludedHardwareEncodeCodecFamilies()).containsExactly("h264");
          assertThat(software.audioTrackPosition()).hasValue(1);
        });
    assertThat(streams.getAllSessions()).hasSize(1);
  }

  // ADR 0100: the failure counts as it arrives, although no encode continues in software.
  @Test
  @DisplayName(
      "Should keep the codec family off hardware encoders in the next audio switch when the hardware"
          + " encoder of a switch's stream session fails before that stream session fails to start")
  void shouldKeepTheCodecFamilyOffHardwareEncodersWhenTheEncoderOfASwitchThatFailsToStartFails() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var copy = accepted(service.start(command));
    streams.copiesTheSource = false;
    streams.duringNextCreation =
        starting -> {
          service.onRequestedVariantHardwareEncoderFailed(
              hardwareEncoderFailure(starting.registration()));
          throw new TranscodeException("The job failed to start");
        };
    var refused = service.switchAudioTrack(audioSwitch(copy, command, 1));

    service.switchAudioTrack(audioSwitch(copy, command, 1));

    assertThat(refused)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(retry -> {
          assertThat(retry.excludedHardwareEncodeCodecFamilies()).containsExactly("h264");
          assertThat(retry.softwareContinuation()).isEmpty();
          assertThat(retry.audioTrackPosition()).hasValue(1);
        });
  }

  @Test
  @DisplayName(
      "Should keep the codec family off hardware encoders and spend no format attempt when the"
          + " hardware encoder of the encode that an audio switch replaced fails")
  void shouldKeepTheCodecFamilyOffHardwareEncodersWhenTheEncodeThatAnAudioSwitchReplacedFails() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.copiesTheSource = false;
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    var switched = accepted(service.switchAudioTrack(audioSwitch(initial, command, 1)));
    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    var returned = accepted(service.switchAudioTrack(audioSwitch(switched, command, 0)));

    assertThat(returned.formatAttemptCount()).isEqualTo(1);
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(
            next -> assertThat(next.excludedHardwareEncodeCodecFamilies()).containsExactly("h264"));
  }

  // A switch from an encode plans its stream session before the encode ends, and the failure
  // arrives in between.
  @Test
  @DisplayName(
      "Should encode only in an audio switch from an encode when the client reports the failure of"
          + " the retired copy while the encode ends")
  void shouldEncodeOnlyWhenTheClientReportsARetiredCopysFailureWhileAnAudioSwitchEndsTheEncode() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var copy = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.copiesTheSource = false;
    var encoding = accepted(service.switchAudioTrack(audioSwitch(copy, command, 1)));
    streams.afterNextEnd = () -> service.reportFormatFailure(report(copy, command).build());

    var switched = accepted(service.switchAudioTrack(audioSwitch(encoding, command, 0)));

    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(next ->
            assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY));
  }

  // ADR 0106: a switch's stream session that fails before its first media segment changes no
  // format, also once a later switch replaced it.
  @Test
  @DisplayName(
      "Should rule out no output when the client reports the failure of a switch's encode that a"
          + " later switch replaced before its first media segment")
  void shouldRuleOutNoOutputWhenTheClientReportsTheFailureOfASwitchsEncodeThatNeverStarted() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var copy = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.copiesTheSource = false;
    var encoding = accepted(service.switchAudioTrack(audioSwitch(copy, command, 1)));
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var switched = accepted(service.switchAudioTrack(audioSwitch(encoding, command, 0)));
    service.reportFormatFailure(report(encoding, command).build());

    accepted(service.switchAudioTrack(audioSwitch(switched, command, 1)));

    assertThat(streams.createdCommands)
        .hasSize(4)
        .last()
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(next.excludedEncodeCodecFamilies()).isEmpty();
        });
  }

  // The encode was the switch's own until its software continuation took its place (ADR 0106).
  @Test
  @DisplayName(
      "Should rule out no output when a format error of a switch's encode arrives after that encode"
          + " continues in software")
  void shouldRuleOutNoOutputWhenAFormatErrorOfASwitchsEncodeArrivesAfterItContinuesInSoftware() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var copy = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.copiesTheSource = false;
    var encoding = accepted(service.switchAudioTrack(audioSwitch(copy, command, 1)));
    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(encoding.currentFormatAttempt().registration()));
    var continued = service.access(request(copy, command)).orElseThrow();
    service.reportFormatFailure(report(encoding, command).build());

    accepted(service.switchAudioTrack(audioSwitch(continued, command, 0)));

    assertThat(streams.createdCommands)
        .hasSize(4)
        .last()
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(next.excludedEncodeCodecFamilies()).isEmpty();
        });
  }

  // ADR 0106 keeps only the failures that return to the earlier track out of the history.
  @Test
  @DisplayName(
      "Should keep the codec family off hardware encoders when the hardware encoder of a switch's"
          + " encode that a later switch replaced before its first media segment fails")
  void shouldKeepTheCodecFamilyOffHardwareEncodersWhenTheEncodeOfASwitchThatNeverStartedFails() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var copy = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.copiesTheSource = false;
    var encoding = accepted(service.switchAudioTrack(audioSwitch(copy, command, 1)));
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var switched = accepted(service.switchAudioTrack(audioSwitch(encoding, command, 0)));
    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(encoding.currentFormatAttempt().registration()));

    accepted(service.switchAudioTrack(audioSwitch(switched, command, 1)));

    assertThat(streams.createdCommands)
        .hasSize(4)
        .last()
        .satisfies(
            next -> assertThat(next.excludedHardwareEncodeCodecFamilies()).containsExactly("h264"));
  }

  @Test
  @DisplayName(
      "Should keep the codec family off hardware encoders when the hardware encoder of a switch's"
          + " encode fails after the switch returned to the earlier track")
  void shouldKeepTheCodecFamilyOffHardwareEncodersWhenASwitchsEncodeFailsAfterItReturned() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var copy = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    streams.copiesTheSource = false;
    var encoding = accepted(service.switchAudioTrack(audioSwitch(copy, command, 1)));
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var returned = service.reportFormatFailure(report(encoding, command).build()).orElseThrow();
    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(encoding.currentFormatAttempt().registration()));

    accepted(service.switchAudioTrack(audioSwitch(returned, command, 1)));

    assertThat(streams.createdCommands)
        .hasSize(4)
        .last()
        .satisfies(
            next -> assertThat(next.excludedHardwareEncodeCodecFamilies()).containsExactly("h264"));
  }

  // A second switch holds the failure back while the switch's copy is starting, and the copy then
  // stores its first media segment before the second switch's stream session repeats its output.
  @Test
  @DisplayName(
      "Should encode only when a failure that a switch held back recovers after the failed copy"
          + " stored its first media segment")
  void shouldEncodeOnlyWhenAHeldBackFailureRecoversAfterTheFailedCopyStoredItsFirstMediaSegment() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var copy = accepted(service.start(command));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    var switched = accepted(service.switchAudioTrack(audioSwitch(copy, command, 1)));
    var switchedStream = switched.currentFormatAttempt().registration();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.duringNextCreation =
        _ -> {
          service.reportFormatFailure(report(switched, command).build());
          service.onMediaSegmentStored(new MediaSegmentStoredEvent(switchedStream, "segment0.m4s"));
        };

    service.switchAudioTrack(audioSwitch(switched, command, 0));

    assertThat(service.access(request(copy, command)).orElseThrow().formatAttemptCount())
        .isEqualTo(2);
    assertThat(streams.createdCommands)
        .hasSize(4)
        .last()
        .satisfies(next ->
            assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY));
  }

  // The client's report retires the encode, and the worker reports its hardware encoder failure
  // once the recovery started.
  @Test
  @DisplayName(
      "Should keep the codec family off hardware encoders when the hardware encoder of the encode"
          + " that a client's report replaced fails")
  void shouldKeepTheCodecFamilyOffHardwareEncodersWhenTheEncodeThatAClientsReportReplacedFails() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    streams.copiesTheSource = false;
    var command = startCommand().build();
    var encode = accepted(service.start(command));
    var recovered = service.reportFormatFailure(report(encode, command).build()).orElseThrow();
    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(encode.currentFormatAttempt().registration()));
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);

    accepted(service.switchAudioTrack(audioSwitch(recovered, command, 1)));

    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(
            next -> assertThat(next.excludedHardwareEncodeCodecFamilies()).containsExactly("h264"));
  }

  @Test
  @DisplayName(
      "Should encode only when the copy that a recovery for copied audio replaced reports a copy"
          + " output mismatch")
  void shouldEncodeOnlyWhenTheCopyThatARecoveryForCopiedAudioReplacedReportsACopyOutputMismatch() {
    streams.audioDelivery = copiedRenditions(1, 2);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().build();
    var copy = accepted(playback.start(command));
    playback.onCopiedStreamsWithoutSamples(withoutSamples(copy, Set.of(2)));
    var recovered = playback.access(request(copy, command)).orElseThrow();
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            copy.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));

    playback.onCopiedStreamsWithoutSamples(withoutSamples(recovered, Set.of(1)));

    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(next ->
            assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY));
  }

  // ADR 0107: a failure after the stream session found its normal end changes nothing.
  @Test
  @DisplayName(
      "Should allow a copy in a later audio switch when the client reports a failure of the copy"
          + " that ended normally before an audio switch replaced it")
  void shouldAllowACopyInALaterAudioSwitchWhenTheReplacedCopyEndedNormallyBeforeItsFailure() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.audioDelivery = aReplacementAudioTrackBeside(1, 2);
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    endNormally(initial);
    streams.audioDelivery = aReplacementAudioTrackBeside(2, 1);
    var switched = accepted(service.switchAudioTrack(audioSwitch(initial, command, 1)));
    service.reportFormatFailure(report(initial, command).build());

    accepted(service.switchAudioTrack(audioSwitch(switched, command, 0)));

    assertThat(streams.createdCommands)
        .hasSize(3)
        .last()
        .satisfies(next ->
            assertThat(next.videoFormatConstraint())
                .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE));
  }

  @Test
  @DisplayName(
      "Should continue the encode in software when its hardware encoder fails while the playback"
          + " session starts")
  void shouldContinueTheEncodeInSoftwareWhenItsHardwareEncoderFailsWhileThePlaybackSessionStarts() {
    streams.copiesTheSource = false;
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(1).build();
    streams.duringNextCreation =
        startCommand ->
            playback.onRequestedVariantHardwareEncoderFailed(
                hardwareEncoderFailure(startCommand.registration()));
    var command = startCommand().build();

    var started = accepted(playback.start(command));

    var continued = playback.access(request(started, command)).orElseThrow();
    assertThat(continued.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(continued.formatAttemptCount()).isEqualTo(1);
    assertThat(continued.decisions())
        .extracting(PlaybackDecision::reasons)
        .last()
        .isEqualTo(List.of(DecisionReason.HARDWARE_ENCODER_FAILED));
    assertThat(streams.createdCommands)
        .hasSize(2)
        .last()
        .satisfies(software -> {
          assertThat(software.softwareContinuation().map(SoftwareContinuation::codecFamily))
              .contains("h264");
          assertThat(software.excludedHardwareEncodeCodecFamilies()).containsExactly("h264");
        });
    assertThat(streams.getAllSessions()).hasSize(1);
  }

  static Stream<Arguments> whetherTheSwitchStartsBesideACopy() {
    return Stream.of(
        Arguments.of(Named.of("a switch that ends the encode first", false)),
        Arguments.of(Named.of("a switch beside a copy", true)));
  }

  @Test
  @DisplayName("Should fail playback when no worker has room for the software encode")
  void shouldFailPlaybackWhenNoWorkerHasRoomForTheSoftwareEncode() {
    streams.copiesTheSource = false;
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.rejection = new CreateStreamSessionRejection.NoEligibleVideoFormat();

    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    var failed = service.access(request(initial, command)).orElseThrow();
    assertThat(failed.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            attempt ->
                assertThat(attempt.reason())
                    .isEqualTo(new PlaybackSessionFailure.CreationRejected(streams.rejection)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should ignore a hardware encoder failure when the failed format attempt copies the video")
  void shouldIgnoreAHardwareEncoderFailureWhenTheFailedFormatAttemptCopiesTheVideo() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));

    service.onRequestedVariantHardwareEncoderFailed(
        hardwareEncoderFailure(initial.currentFormatAttempt().registration()));

    var current = service.access(request(initial, command)).orElseThrow();
    assertThat(current.formatAttemptCount()).isEqualTo(1);
    assertThat(current.currentFormatAttempt()).isEqualTo(initial.currentFormatAttempt());
  }

  private static RequestedVariantHardwareEncoderFailedEvent hardwareEncoderFailure(
      StreamSessionRegistration registration) {
    return RequestedVariantHardwareEncoderFailedEvent.builder()
        .registration(registration)
        .variantLabel("default")
        .build();
  }

  @Test
  @DisplayName("Should ignore a final job failure when no playback session owns the stream")
  void shouldIgnoreFinalJobFailureWhenNoPlaybackSessionOwnsTheStream() {
    var event = terminalFailure(reg(UUID.randomUUID()), TranscodeFailure.OUTPUT_MISMATCH);

    service.onTerminalTranscodeFailure(event);

    assertThat(streams.getAllSessions()).isEmpty();
  }

  private static CopiedStreamsWithoutSamplesEvent withoutSamples(
      PlaybackSessionSnapshot snapshot, Set<Integer> streamIndexes) {
    return withoutSamples(snapshot.currentFormatAttempt().registration(), streamIndexes);
  }

  private static CopiedStreamsWithoutSamplesEvent withoutSamples(
      StreamSessionRegistration registration, Set<Integer> streamIndexes) {
    return eventWithoutSamples(registration, streamIndexes).build();
  }

  private static CopiedStreamsWithoutSamplesEvent copiedVideoOrTrackWithoutSamples(
      StreamSessionRegistration registration, Set<Integer> streamIndexes) {
    return eventWithoutSamples(registration, streamIndexes)
        .namesCopiedVideoOrMultiplexedTrack(true)
        .build();
  }

  private static CopiedStreamsWithoutSamplesEvent.CopiedStreamsWithoutSamplesEventBuilder
      eventWithoutSamples(StreamSessionRegistration registration, Set<Integer> streamIndexes) {
    return CopiedStreamsWithoutSamplesEvent.builder()
        .registration(registration)
        .jobAttemptId(UUID.randomUUID())
        .variantLabel("default")
        .streamIndexes(streamIndexes);
  }

  // The default track is copied in a rendition, and the other track plays only as the default
  // track of a stream session that replaces this one (ADR 0043).
  private static SessionAudioDelivery aReplacementAudioTrackBeside(
      int defaultStreamIndex, int replacementStreamIndex) {
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(defaultStreamIndex)
        .renditions(
            List.of(
                new AudioRendition(
                    defaultStreamIndex, remuxDecisionBuilder().build().audioDecision())))
        .replacementAudioTrackStreamIndexes(List.of(replacementStreamIndex))
        .build();
  }

  private static SessionAudioDelivery anEncodedRendition() {
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(1)
        .renditions(List.of(new AudioRendition(1, fullTranscodeDecision("h264").audioDecision())))
        .replacementAudioTrackStreamIndexes(List.of())
        .build();
  }

  // Each track is copied, and the first is the default track.
  private static SessionAudioDelivery copiedRenditions(int... streamIndexes) {
    var copy = remuxDecisionBuilder().build().audioDecision();
    return SessionAudioDelivery.Renditions.builder()
        .defaultTrackStreamIndex(streamIndexes[0])
        .renditions(
            IntStream.of(streamIndexes).mapToObj(index -> new AudioRendition(index, copy)).toList())
        .replacementAudioTrackStreamIndexes(List.of())
        .build();
  }

  private static TerminalTranscodeFailureEvent terminalFailure(
      StreamSessionRegistration registration, TranscodeFailure failure) {
    return TerminalTranscodeFailureEvent.builder()
        .registration(registration)
        .jobAttemptId(UUID.randomUUID())
        .variantLabel("default")
        .failure(failure)
        .build();
  }

  private static PlaybackSessionFailure playbackFailureOf(TranscodeFailure failure) {
    return switch (failure) {
      case OUTPUT_MISMATCH -> new PlaybackSessionFailure.OutputMismatch();
      case INVALID_SPECIFICATION -> new PlaybackSessionFailure.InvalidSpecification();
      case SEGMENT_CAP_EXCEEDED, COPIED_STREAMS_WITHOUT_SAMPLES ->
          new PlaybackSessionFailure.OutputMismatch();
      case DOLBY_VISION_CONVERSION_FAILED ->
          new PlaybackSessionFailure.DolbyVisionConversionFailed();
      case FIRST_SEGMENT_OPENED_LATE -> new PlaybackSessionFailure.FirstSegmentOpenedLate();
    };
  }

  // A worker's copy mismatch names a copy even before the format attempt that it fails is ready.
  @Test
  @DisplayName(
      "Should return a pending encode at the fixed quality when its copy mismatches before"
          + " creation returns")
  void shouldReturnAPendingEncodeAtTheFixedQualityWhenItsCopyMismatchesBeforeCreationReturns() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(2).build();
    streams.duringNextCreation =
        child ->
            playback.onVideoCopyOutputMismatch(
                new VideoCopyOutputMismatchEvent(
                    child.registration(), UUID.randomUUID(), "default"));
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();

    var pending = accepted(playback.start(command));

    assertThat(pending.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(pending.formatAttemptCount()).isEqualTo(2);
    assertThat(pending.playbackChoice()).isEqualTo(VideoQuality.HIGH_720P);
    assertThat(pending.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    drain(work);
    assertThatTheFixedQualityPlaysAnEncodeAfterItsCopyFailed(
        playback.access(request(pending, command)).orElseThrow(), VideoQuality.HIGH_720P);
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName("Should encode at the same fixed quality when its copy fails")
  void shouldEncodeAtTheSameFixedQualityWhenItsCopyFails(VideoQuality quality) {
    var command = startCommand().options(qualityOptions(quality)).build();
    var initial = accepted(service.start(command));

    var recovered =
        service
            .reportFormatFailure(
                report(initial, command).reason(PlaybackFormatFailure.UNSUPPORTED_FORMAT).build())
            .orElseThrow();

    assertThatTheFixedQualityPlaysAnEncodeAfterItsCopyFailed(recovered, quality);
    assertThat(streams.getAllSessions())
        .singleElement()
        .extracting(StreamSession::getStreamSessionId)
        .isEqualTo(recovered.currentFormatAttempt().streamSessionId());
  }

  // The fixed quality's own encode is the output that the viewer asked for, so its failure ends
  // playback with the client's reason while attempts remain.
  @Test
  @DisplayName(
      "Should end with the typed error when the encode after the fixed quality's copy fails")
  void shouldEndWithTheTypedErrorWhenTheEncodeAfterTheFixedQualitysCopyFails() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var copy = accepted(playback.start(command));
    var encode = playback.reportFormatFailure(report(copy, command).build()).orElseThrow();

    var failed =
        playback
            .reportFormatFailure(
                report(encode, command).reason(PlaybackFormatFailure.UNSUPPORTED_FORMAT).build())
            .orElseThrow();

    assertThat(failed.formatAttemptCount()).isEqualTo(2);
    assertThat(failed.playbackChoice()).isEqualTo(VideoQuality.HIGH_720P);
    assertThat(failed.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(failed.currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                encode.currentFormatAttempt().registration(),
                new PlaybackSessionFailure.FixedFormatFailed(
                    PlaybackFormatFailure.UNSUPPORTED_FORMAT)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end with the typed error when the fixed quality starts with an encode that fails")
  void shouldEndWithTheTypedErrorWhenTheFixedQualityStartsWithAnEncodeThatFails() {
    streams.copiesTheSource = false;
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var encode = accepted(playback.start(command));

    var failed =
        playback
            .reportFormatFailure(
                report(encode, command).reason(PlaybackFormatFailure.UNSUPPORTED_FORMAT).build())
            .orElseThrow();

    assertThat(failed.formatAttemptCount()).isEqualTo(1);
    assertThat(failed.formatChange()).isEmpty();
    assertThat(failed.currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                encode.currentFormatAttempt().registration(),
                new PlaybackSessionFailure.FixedFormatFailed(
                    PlaybackFormatFailure.UNSUPPORTED_FORMAT)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should end with the typed error when no encode can replace the fixed quality's copy")
  void shouldEndWithTheTypedErrorWhenNoEncodeCanReplaceTheFixedQualitysCopy() {
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var initial = accepted(service.start(command));
    streams.rejection = new CreateStreamSessionRejection.NoEligibleVideoFormat();

    var failed = service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(failed.formatAttemptCount()).isEqualTo(2);
    assertThat(failed.playbackChoice()).isEqualTo(VideoQuality.HIGH_720P);
    assertThat(failed.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            attempt ->
                assertThat(attempt.reason())
                    .isEqualTo(new PlaybackSessionFailure.CreationRejected(streams.rejection)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // No encode was reached, so nothing changed for the client to announce.
  @Test
  @DisplayName(
      "Should end with attempts exhausted when the fixed quality's copy fails with no attempt"
          + " left")
  void shouldEndWithAttemptsExhaustedWhenTheFixedQualitysCopyFailsWithNoAttemptLeft() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(1).build();
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var initial = accepted(playback.start(command));

    var failed = playback.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(failed.formatAttemptCount()).isEqualTo(1);
    assertThat(failed.playbackChoice()).isEqualTo(VideoQuality.HIGH_720P);
    assertThat(failed.formatChange()).isEmpty();
    assertThat(failed.currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                initial.currentFormatAttempt().registration(),
                new PlaybackSessionFailure.AttemptsExhausted()));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // ADR 0052: Original's failed HLS copy falls back to an encode, which plays in Auto.
  @ParameterizedTest
  @EnumSource(PlaybackFormatFailure.class)
  @DisplayName(
      "Should start an encode in Auto when Original reports a format failure during its copy")
  void shouldStartAnEncodeInAutoWhenOriginalReportsAFormatFailureDuringItsCopy(
      PlaybackFormatFailure reason) {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var initial = accepted(service.start(command));

    var recovered =
        service.reportFormatFailure(report(initial, command).reason(reason).build()).orElseThrow();

    assertThatOriginalPlaysAnEncodeInAutoAfterItsCopyFailed(recovered);
    assertThat(streams.getAllSessions())
        .singleElement()
        .extracting(StreamSession::getStreamSessionId)
        .isEqualTo(recovered.currentFormatAttempt().streamSessionId());
  }

  @Test
  @DisplayName("Should start an encode in Auto when Original's copy mismatches")
  void shouldStartAnEncodeInAutoWhenOriginalsCopyMismatches() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var initial = accepted(service.start(command));

    service.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            initial.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));

    assertThatOriginalPlaysAnEncodeInAutoAfterItsCopyFailed(
        service.access(request(initial, command)).orElseThrow());
  }

  // The playback session says that Original plays in Auto while the encode is still pending.
  @Test
  @DisplayName(
      "Should return a pending encode in Auto when Original's copy mismatches before creation"
          + " returns")
  void shouldReturnAPendingEncodeInAutoWhenOriginalsCopyMismatchesBeforeCreationReturns() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(2).build();
    streams.duringNextCreation =
        child ->
            playback.onVideoCopyOutputMismatch(
                new VideoCopyOutputMismatchEvent(
                    child.registration(), UUID.randomUUID(), "default"));
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();

    var pending = accepted(playback.start(command));

    assertThat(pending.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(pending.formatAttemptCount()).isEqualTo(2);
    assertThat(pending.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(pending.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    drain(work);
    assertThatOriginalPlaysAnEncodeInAutoAfterItsCopyFailed(
        playback.access(request(pending, command)).orElseThrow());
  }

  @Test
  @DisplayName("Should recover as Auto does when the encode after Original's copy fails")
  void shouldRecoverAsAutoDoesWhenTheEncodeAfterOriginalsCopyFails() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var initial = accepted(playback.start(command));
    var encode = playback.reportFormatFailure(report(initial, command).build()).orElseThrow();

    var recovered = playback.reportFormatFailure(report(encode, command).build()).orElseThrow();

    assertThat(recovered.formatAttemptCount()).isEqualTo(3);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(streams.createdCommands.getLast().excludedEncodeCodecFamilies())
        .containsExactly("h264");
  }

  @Test
  @DisplayName("Should end with the typed error when no encode can replace Original's failed copy")
  void shouldEndWithTheTypedErrorWhenNoEncodeCanReplaceOriginalsFailedCopy() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var initial = accepted(service.start(command));
    streams.rejection = new CreateStreamSessionRejection.NoEligibleVideoFormat();

    var failed = service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(failed.formatAttemptCount()).isEqualTo(2);
    assertThat(failed.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            attempt ->
                assertThat(attempt.reason())
                    .isEqualTo(new PlaybackSessionFailure.CreationRejected(streams.rejection)));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // ADR 0045: a format error during direct play falls back to HLS at original quality, and an HLS
  // copy keeps Original without a notice.
  @ParameterizedTest
  @EnumSource(PlaybackFormatFailure.class)
  @DisplayName("Should play an HLS copy in Original without a format change when direct play fails")
  void shouldPlayAnHlsCopyInOriginalWithoutAFormatChangeWhenDirectPlayFails(
      PlaybackFormatFailure reason) {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(service, command);

    var recovered =
        service
            .reportFormatFailure(report(directPlay, command).reason(reason).build())
            .orElseThrow();

    assertThat(recovered.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(recovered.formatChange()).isEmpty();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getDelivery()).isEqualTo(StreamDelivery.HLS);
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isTrue();
              assertThat(streams.getAllSessions()).containsExactly(ready.session());
            });
    assertThat(streams.createdCommands.getLast())
        .satisfies(fallback -> {
          assertThat(fallback.videoFormatConstraint())
              .isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(fallback.options().quality()).isEqualTo(VideoQuality.ORIGINAL);
        });
  }

  // ADR 0045: when the server rules out the HLS copy, the HLS format attempt is an encode, and it
  // plays in Auto with a notice (ADR 0052).
  @Test
  @DisplayName(
      "Should play an encode in Auto with the direct play change when direct play fails and no"
          + " copy is eligible")
  void shouldPlayAnEncodeInAutoWithTheDirectPlayChangeWhenDirectPlayFailsAndNoCopyIsEligible() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(service, command);
    streams.copiesTheSource = false;

    var recovered = service.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    assertThat(recovered.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.DIRECT_PLAY_FAILED);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                    .isFalse());
  }

  // The client learns whether Original stays selected only when the HLS format attempt is ready.
  @Test
  @DisplayName(
      "Should keep Original while the HLS format attempt after a failed direct play is pending")
  void shouldKeepOriginalWhileTheHlsFormatAttemptAfterAFailedDirectPlayIsPending() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(2).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(playback, command);
    streams.copiesTheSource = false;

    var pending = playback.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    assertThat(pending.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(pending.formatAttemptCount()).isEqualTo(2);
    assertThat(pending.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(pending.formatChange()).isEmpty();
    drain(work);
    var ready = playback.access(request(directPlay, command)).orElseThrow();
    assertThat(ready.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(ready.formatChange()).contains(PlaybackFormatChange.DIRECT_PLAY_FAILED);
  }

  @Test
  @DisplayName("Should start one HLS format attempt when direct play's failure is reported twice")
  void shouldStartOneHlsFormatAttemptWhenDirectPlaysFailureIsReportedTwice() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(playback, command);
    var first = playback.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    var second = playback.reportFormatFailure(report(directPlay, command).build());

    assertThat(second).contains(first);
    drain(work);
    var ready = playback.access(request(directPlay, command)).orElseThrow();
    assertThat(ready.formatAttemptCount()).isEqualTo(2);
    assertThat(ready.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(streams.createdCommands).hasSize(2);
    assertThat(streams.getActiveSessionCount()).isEqualTo(1);
  }

  // ADR 0052: the default budget of four lets Original reach the encode after direct play and the
  // HLS copy both fail.
  @Test
  @DisplayName("Should reach an encode in Auto when direct play and then the HLS copy fail")
  void shouldReachAnEncodeInAutoWhenDirectPlayAndThenTheHlsCopyFail() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(playback, command);
    var copy = playback.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    var encode = playback.reportFormatFailure(report(copy, command).build()).orElseThrow();

    assertThat(copy.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(encode.formatAttemptCount()).isEqualTo(3);
    assertThat(encode.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(encode.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(streams.createdCommands.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
    assertThat(encode.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
  }

  // A configured budget with no room for the next output ends playback (ADR 0052).
  @Test
  @DisplayName(
      "Should end with attempts exhausted when the HLS copy after direct play fails with no"
          + " attempt left")
  void shouldEndWithAttemptsExhaustedWhenTheHlsCopyAfterDirectPlayFailsWithNoAttemptLeft() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(2).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(playback, command);
    var copy = playback.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    var failed = playback.reportFormatFailure(report(copy, command).build()).orElseThrow();

    assertThat(failed.formatAttemptCount()).isEqualTo(2);
    assertThat(failed.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(failed.formatChange()).isEmpty();
    assertThat(failed.currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                copy.currentFormatAttempt().registration(),
                new PlaybackSessionFailure.AttemptsExhausted()));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should end with attempts exhausted when direct play fails with no attempt left")
  void shouldEndWithAttemptsExhaustedWhenDirectPlayFailsWithNoAttemptLeft() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(1).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(playback, command);

    var failed = playback.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    assertThat(failed.formatAttemptCount()).isEqualTo(1);
    assertThat(failed.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(failed.currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                directPlay.currentFormatAttempt().registration(),
                new PlaybackSessionFailure.AttemptsExhausted()));
    assertThat(streams.createdCommands).hasSize(1);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should recover as Auto does when the encode after a failed direct play fails")
  void shouldRecoverAsAutoDoesWhenTheEncodeAfterAFailedDirectPlayFails() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(3).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(playback, command);
    streams.copiesTheSource = false;
    var encode = playback.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    var recovered = playback.reportFormatFailure(report(encode, command).build()).orElseThrow();

    assertThat(recovered.formatAttemptCount()).isEqualTo(3);
    assertThat(recovered.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(recovered.formatChange()).contains(PlaybackFormatChange.DIRECT_PLAY_FAILED);
    assertThat(streams.createdCommands.getLast().excludedEncodeCodecFamilies())
        .containsExactly("h264");
  }

  // T2: picking Original again starts a new playback session, so only its first format attempt may
  // direct-play.
  @Test
  @DisplayName("Should let only the first format attempt direct-play")
  void shouldLetOnlyTheFirstFormatAttemptDirectPlay() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(service, command);

    var recovered = service.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    assertThat(streams.createdCommands)
        .extracting(CreateStreamSessionCommand::videoFormatConstraint)
        .containsExactly(
            VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE,
            VideoFormatConstraint.COPY_OR_ENCODE);
    assertThat(recovered.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> assertThat(ready.session().getDelivery()).isEqualTo(StreamDelivery.HLS));
  }

  // ADR 0045: a player that cannot select an audio track in a directly played file moves to HLS for
  // the viewer's newly chosen track, by the move that a failed direct play makes. An HLS copy keeps
  // Original without a notice.
  @Test
  @DisplayName(
      "Should move to an HLS copy in Original with the chosen track when the viewer switches during"
          + " direct play")
  void shouldMoveToAnHlsCopyInOriginalWithTheChosenTrackWhenTheViewerSwitchesDuringDirectPlay() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);

    var switched = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(switched.formatChange()).isEmpty();
    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(switched.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getDelivery()).isEqualTo(StreamDelivery.HLS);
              assertThat(streams.getAllSessions()).containsExactly(ready.session());
            });
    assertThat(streams.createdCommands.getLast())
        .satisfies(hls -> {
          assertThat(hls.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.COPY_OR_ENCODE);
          assertThat(hls.options().quality()).isEqualTo(VideoQuality.ORIGINAL);
          assertThat(hls.audioTrackPosition()).hasValue(1);
        });
  }

  @Test
  @DisplayName("Should start the stream session of an audio switch at the viewer's position")
  void shouldStartTheStreamSessionOfAnAudioSwitchAtTheViewersPosition() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);

    accepted(
        service.switchAudioTrack(
            audioSwitchBuilder(directPlay, command)
                .audioTrackPosition(1)
                .position(SWITCH_POSITION)
                .build()));

    assertThat(streams.createdCommands.getLast().startPosition()).contains(SWITCH_POSITION);
  }

  @Test
  @DisplayName(
      "Should start the format attempt after a failed copy at the position of the audio switch")
  void shouldStartTheFormatAttemptAfterAFailedCopyAtThePositionOfTheAudioSwitch() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(playback, command);
    var copy =
        accepted(
            playback.switchAudioTrack(
                audioSwitchBuilder(directPlay, command)
                    .audioTrackPosition(1)
                    .position(SWITCH_POSITION)
                    .build()));

    playback.reportFormatFailure(report(copy, command).build()).orElseThrow();

    assertThat(streams.createdCommands).hasSize(3);
    assertThat(streams.createdCommands.getLast().startPosition()).contains(SWITCH_POSITION);
  }

  // Position 0 is the track that direct play plays, so that switch would start nothing.
  @ParameterizedTest
  @ValueSource(ints = {0, 1})
  @DisplayName("Should refuse an audio switch at a negative position before it starts anything")
  void shouldRefuseAnAudioSwitchAtANegativePositionBeforeItStartsAnything(int trackPosition) {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);

    var outcome =
        service.switchAudioTrack(
            audioSwitchBuilder(directPlay, command)
                .audioTrackPosition(trackPosition)
                .position(Duration.ofNanos(-1))
                .build());

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(
                new AudioTrackSwitchRejection.StreamSessionRefused(
                    new CreateStreamSessionRejection.StartPositionOutOfRange())));
    assertThat(service.access(request(directPlay, command))).contains(directPlay);
    assertThat(streams.createdCommands).hasSize(1);
  }

  // The HLS format attempt names why it does not direct-play, as one after a failed direct play
  // names the failure, so a playback-data overlay shows why the viewer's switch moved to HLS.
  @Test
  @DisplayName(
      "Should name the unselectable audio track in the decision of the format attempt that an audio"
          + " switch starts")
  void shouldNameTheUnselectableAudioTrackInTheDecisionOfTheFormatAttemptThatAnAudioSwitchStarts() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);

    var switched = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(switched.decisions())
        .extracting(decision -> decision.video().delivery(), PlaybackDecision::reasons)
        .containsExactly(
            tuple(PlaybackDelivery.DIRECT_PLAY, List.of()),
            tuple(
                PlaybackDelivery.COPY,
                List.of(DecisionReason.DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE)));
  }

  // ADR 0052: Original that reaches an encode plays it in Auto, and the notice names the switch.
  @Test
  @DisplayName(
      "Should play an encode in Auto with the audio track switch change when no copy is eligible")
  void shouldPlayAnEncodeInAutoWithTheAudioTrackSwitchChangeWhenNoCopyIsEligible() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.copiesTheSource = false;

    var switched = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(switched.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(switched.formatChange()).contains(PlaybackFormatChange.AUDIO_TRACK_SWITCHED);
    assertThat(switched.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                    .isFalse());
  }

  @Test
  @DisplayName("Should keep the chosen audio track in the format attempt after a failed copy")
  void shouldKeepTheChosenAudioTrackInTheFormatAttemptAfterAFailedCopy() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(playback, command);
    var copy = accepted(playback.switchAudioTrack(audioSwitch(directPlay, command, 1)));
    playback.onMediaSegmentStored(
        new MediaSegmentStoredEvent(copy.currentFormatAttempt().registration(), "segment0.m4s"));

    var encode = playback.reportFormatFailure(report(copy, command).build()).orElseThrow();

    assertThat(encode.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands.getLast())
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint()).isEqualTo(VideoFormatConstraint.ENCODE_ONLY);
          assertThat(next.audioTrackPosition()).hasValue(1);
        });
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 2})
  @DisplayName("Should refuse an audio track that the file does not have")
  void shouldRefuseAnAudioTrackThatTheFileDoesNotHave(int position) {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);

    var outcome = service.switchAudioTrack(audioSwitch(directPlay, command, position));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.AudioTrackNotInFile()));
    assertThat(service.access(request(directPlay, command))).contains(directPlay);
    assertThat(streams.createdCommands).hasSize(1);
  }

  // ADR 0043: the move to HLS follows from what the player cannot do, not from an error, so it
  // spends no format attempt, even when direct play used the whole budget.
  @Test
  @DisplayName("Should move to HLS when the viewer switches tracks with no format attempt left")
  void shouldMoveToHlsWhenTheViewerSwitchesTracksWithNoFormatAttemptLeft() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(1).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(playback, command);

    var switched = accepted(playback.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(switched.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getDelivery()).isEqualTo(StreamDelivery.HLS);
              assertThat(streams.getAllSessions()).containsExactly(ready.session());
            });
  }

  // ADR 0043: the switch spends no format attempt, so a budget of two still holds the encode that
  // follows a failed copy. Each format attempt keeps its own number.
  @Test
  @DisplayName(
      "Should encode within a budget of two when the copy that an audio switch started fails")
  void shouldEncodeWithinABudgetOfTwoWhenTheCopyThatAnAudioSwitchStartedFails() {
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(2).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(playback, command);
    var copy = accepted(playback.switchAudioTrack(audioSwitch(directPlay, command, 1)));
    playback.onMediaSegmentStored(
        new MediaSegmentStoredEvent(copy.currentFormatAttempt().registration(), "segment0.m4s"));

    var encode = playback.reportFormatFailure(report(copy, command).build()).orElseThrow();

    assertThat(encode.formatAttemptCount()).isEqualTo(2);
    assertThat(encode.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(encode.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                    .isFalse());
    assertThat(encode.decisions())
        .extracting(PlaybackDecision::formatAttempt)
        .containsExactly(1, 2, 3);
  }

  // A switch is the viewer's choice, not a failure, so direct play plays on until the HLS format
  // attempt is ready.
  @Test
  @DisplayName(
      "Should keep direct play playing while the HLS stream session for an audio switch starts")
  void shouldKeepDirectPlayPlayingWhileTheHlsStreamSessionForAnAudioSwitchStarts() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    var directPlayId = directPlay.currentFormatAttempt().streamSessionId();
    var directPlayDuringStart = new AtomicReference<Optional<StreamSession>>();
    streams.beforeNextCreation =
        _ -> directPlayDuringStart.set(Optional.ofNullable(streams.sessions.get(directPlayId)));

    accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(directPlayDuringStart.get()).isPresent();
    assertThat(streams.sessions).doesNotContainKey(directPlayId);
  }

  @Test
  @DisplayName(
      "Should keep direct play and report the refusal when the HLS stream session for an audio"
          + " switch is refused")
  void shouldKeepDirectPlayAndReportTheRefusalWhenTheHlsStreamSessionForAnAudioSwitchIsRefused() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.rejection = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();

    var outcome = service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    assertThat(outcome)
        .isEqualTo(
            Outcome.rejected(
                new AudioTrackSwitchRejection.StreamSessionRefused(
                    new CreateStreamSessionRejection.TranscodeCapacityUnavailable())));
    assertThat(service.access(request(directPlay, command))).contains(directPlay);
    assertThat(streams.sessions).containsKey(directPlay.currentFormatAttempt().streamSessionId());
  }

  @Test
  @DisplayName(
      "Should keep direct play when the HLS stream session for an audio switch fails to start")
  void shouldKeepDirectPlayWhenTheHlsStreamSessionForAnAudioSwitchFailsToStart() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    var startupFailure = new IllegalStateException("Startup failed");
    streams.beforeNextCreation =
        _ -> {
          throw startupFailure;
        };
    var audioSwitch = audioSwitch(directPlay, command, 1);

    assertThatThrownBy(() -> service.switchAudioTrack(audioSwitch)).isSameAs(startupFailure);

    assertThat(service.access(request(directPlay, command))).contains(directPlay);
    assertThat(streams.sessions).containsKey(directPlay.currentFormatAttempt().streamSessionId());
  }

  // The transcode worker went away after admission chose it and before the job reached it.
  @Test
  @DisplayName(
      "Should keep direct play and name the failed start when the transcode of an audio switch"
          + " cannot start")
  void shouldKeepDirectPlayAndNameTheFailedStartWhenTheTranscodeOfAnAudioSwitchCannotStart() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.beforeNextCreation =
        _ -> {
          throw new TranscodeException("No connected transcode worker can run this variant");
        };

    var outcome = service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThat(service.access(request(directPlay, command))).contains(directPlay);
    assertThat(streams.sessions.keySet())
        .containsExactly(directPlay.currentFormatAttempt().streamSessionId());
  }

  // Direct play still plays while the switch's stream session starts, so a worker failure of that
  // stream session fails only the switch.
  @ParameterizedTest(name = "{0}")
  @MethodSource("workerFailuresOfTheSwitchesStreamSession")
  @DisplayName(
      "Should keep direct play when the worker fails the stream session of an audio switch before"
          + " it completes")
  void shouldKeepDirectPlayWhenTheWorkerFailsTheStreamSessionOfAnAudioSwitchBeforeItCompletes(
      String scenario,
      BiConsumer<PlaybackSessionService, StreamSessionRegistration> workerFailure) {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.duringNextCreation = next -> workerFailure.accept(service, next.registration());

    var outcome = service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionFailed()));
    assertThat(service.access(request(directPlay, command))).contains(directPlay);
    assertThat(streams.sessions.keySet())
        .containsExactly(directPlay.currentFormatAttempt().streamSessionId());
  }

  private static Stream<Arguments> workerFailuresOfTheSwitchesStreamSession() {
    return Stream.of(
        Arguments.of(
            "a terminal failure",
            (BiConsumer<PlaybackSessionService, StreamSessionRegistration>)
                (playback, registration) ->
                    playback.onTerminalTranscodeFailure(
                        terminalFailure(registration, TranscodeFailure.INVALID_SPECIFICATION))),
        Arguments.of(
            "a copy output mismatch",
            (BiConsumer<PlaybackSessionService, StreamSessionRegistration>)
                (playback, registration) ->
                    playback.onVideoCopyOutputMismatch(
                        new VideoCopyOutputMismatchEvent(
                            registration, UUID.randomUUID(), "default"))));
  }

  // A direct-play failure during a switch waits for the switch, whose stream session already moves
  // to HLS with the chosen track.
  @Test
  @DisplayName(
      "Should play the switch's stream session when direct play fails during an audio switch")
  void shouldPlayTheSwitchsStreamSessionWhenDirectPlayFailsDuringAnAudioSwitch() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.duringNextCreation =
        _ -> service.reportFormatFailure(report(directPlay, command).build());

    var switched = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(switched.formatAttemptCount()).isEqualTo(1);
    assertThat(switched.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> assertThat(streams.getAllSessions()).containsExactly(ready.session()));
    assertThat(streams.createdCommands).hasSize(2);
    assertThat(streams.createdCommands.getLast().audioTrackPosition()).hasValue(1);
  }

  @Test
  @DisplayName(
      "Should recover with the chosen audio track when direct play and the switch's stream session"
          + " both fail")
  void shouldRecoverWithTheChosenAudioTrackWhenDirectPlayAndTheSwitchsStreamSessionBothFail() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.duringNextCreation =
        next -> {
          service.reportFormatFailure(report(directPlay, command).build());
          service.onTerminalTranscodeFailure(
              terminalFailure(next.registration(), TranscodeFailure.INVALID_SPECIFICATION));
        };

    var recovered = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> assertThat(streams.getAllSessions()).containsExactly(ready.session()));
    assertThat(streams.createdCommands).hasSize(3);
    assertThat(streams.createdCommands.getLast().audioTrackPosition()).hasValue(1);
  }

  // Once the switch has ended, a second report of the same direct-play failure recovers before the
  // held-back one does, and must play the chosen track too.
  @Test
  @DisplayName(
      "Should recover with the chosen audio track when direct play fails again as a failed audio"
          + " switch ends")
  void shouldRecoverWithTheChosenAudioTrackWhenDirectPlayFailsAgainAsAFailedAudioSwitchEnds() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.duringNextCreation =
        next -> {
          service.reportFormatFailure(report(directPlay, command).build());
          service.onTerminalTranscodeFailure(
              terminalFailure(next.registration(), TranscodeFailure.INVALID_SPECIFICATION));
          streams.afterNextEnd =
              () -> service.reportFormatFailure(report(directPlay, command).build());
        };

    var recovered = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands).hasSize(3);
    assertThat(streams.createdCommands.getLast().audioTrackPosition()).hasValue(1);
  }

  // The failed switch's stream session ends outside the playback session's lock, and a
  // second switch arrives then. The recovery from the held-back failure is reserved already.
  @Test
  @DisplayName(
      "Should keep one stream session when a second audio switch arrives while a failed one that"
          + " held back a direct-play failure ends")
  void shouldKeepOneStreamSessionWhenASecondAudioSwitchArrivesWhileAFailedOneEnds() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.duringNextCreation =
        first -> {
          service.reportFormatFailure(report(directPlay, command).build());
          service.onTerminalTranscodeFailure(
              terminalFailure(first.registration(), TranscodeFailure.INVALID_SPECIFICATION));
          streams.afterNextEnd =
              () -> service.switchAudioTrack(audioSwitch(directPlay, command, 1));
        };

    var recovered = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(streams.sessions.keySet())
        .containsExactly(recovered.currentFormatAttempt().streamSessionId());
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(streams.createdCommands).hasSize(3);
    assertThat(streams.createdCommands.getLast().audioTrackPosition()).hasValue(1);
  }

  // The reaper ends a playback session whose direct play went quiet, even during a switch.
  @Test
  @DisplayName(
      "Should report a closed playback session when the reaper ends direct play during an audio"
          + " switch")
  void shouldReportAClosedPlaybackSessionWhenTheReaperEndsDirectPlayDuringAnAudioSwitch() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    streams.duringNextCreation = _ -> endBySweep(streams, service, readySession(directPlay));

    var outcome = service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));
    assertThat(streams.sessions).isEmpty();
  }

  @Test
  @DisplayName("Should start nothing when the viewer switches again while an audio switch starts")
  void shouldStartNothingWhenTheViewerSwitchesAgainWhileAnAudioSwitchStarts() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    var second = new AtomicReference<PlaybackSessionSnapshot>();
    streams.duringNextCreation =
        _ -> second.set(accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1))));

    accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    assertThat(second.get()).isEqualTo(directPlay);
    assertThat(streams.createdCommands).hasSize(2);
  }

  @Test
  @DisplayName("Should keep direct play when the viewer switches to the audio track that it plays")
  void shouldKeepDirectPlayWhenTheViewerSwitchesToTheAudioTrackThatItPlays() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);

    var unchanged = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 0)));

    assertThat(unchanged).isEqualTo(directPlay);
    assertThat(streams.createdCommands).hasSize(1);
  }

  // A second switch names the retired direct-play stream session, so it starts nothing.
  @Test
  @DisplayName(
      "Should start one HLS format attempt when the viewer switches twice during direct play")
  void shouldStartOneHlsFormatAttemptWhenTheViewerSwitchesTwiceDuringDirectPlay() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    var first = accepted(service.switchAudioTrack(audioSwitch(directPlay, command, 1)));

    var second = service.switchAudioTrack(audioSwitch(directPlay, command, 0));

    assertThat(second)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.StreamSessionReplaced(first)));
    assertThat(streams.createdCommands).hasSize(2);
  }

  // The switch and a direct-play failure each move the same direct-play format attempt, so one HLS
  // format attempt plays and every other stream session ends, whichever comes first.
  @Test
  @DisplayName(
      "Should start one HLS format attempt when an audio switch and a direct-play failure race")
  void shouldStartOneHlsFormatAttemptWhenAnAudioSwitchAndADirectPlayFailureRace() throws Exception {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(playback, command);
    var ready = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var audioSwitch =
          threads.submit(() -> {
            ready.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return playback.switchAudioTrack(audioSwitch(directPlay, command, 1));
          });
      var failure =
          threads.submit(() -> {
            ready.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return playback.reportFormatFailure(report(directPlay, command).build());
          });
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      release.countDown();
      audioSwitch.get(5, TimeUnit.SECONDS);
      failure.get(5, TimeUnit.SECONDS);
    }

    drain(work);
    var hls = playback.access(request(directPlay, command)).orElseThrow();
    assertThat(hls.decisions()).extracting(PlaybackDecision::formatAttempt).containsExactly(1, 2);
    assertThat(hls.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            attempt -> assertThat(streams.getAllSessions()).containsExactly(attempt.session()));
  }

  @Test
  @DisplayName(
      "Should leave an HLS format attempt as it is when an audio switch changes no burned-in track")
  void shouldLeaveAnHlsFormatAttemptAsItIsWhenAnAudioSwitchChangesNoBurnedInTrack() {
    streams.sourceProbe = probeWithTwoAudioTracks();
    var command = startCommand().build();
    var hls = accepted(service.start(command));

    var unchanged = accepted(service.switchAudioTrack(audioSwitch(hls, command, 1)));

    assertThat(unchanged.currentFormatAttempt()).isEqualTo(hls.currentFormatAttempt());
    assertThat(unchanged.decisions()).isEqualTo(hls.decisions());
    assertThat(unchanged.formatAttemptCount()).isEqualTo(hls.formatAttemptCount());
    assertThat(unchanged.chosenAudioTrackPosition()).hasValue(1);
    assertThat(streams.createdCommands).hasSize(1);
  }

  // One replacement at a time: the first change's stream session plays the track that it chose.
  @Test
  @DisplayName(
      "Should start one replacement when a second audio change arrives while the first one's stream"
          + " session starts")
  void shouldStartOneReplacementWhenASecondAudioChangeArrivesWhileTheFirstStarts() {
    var command = startCommand().build();
    streams.sourceProbe = probeWithAForcedFrenchPgsTrack();
    var english = accepted(service.start(command));
    var second = new AtomicReference<Outcome<PlaybackSessionSnapshot, AudioTrackSwitchRejection>>();
    streams.duringNextCreation =
        _ -> second.set(service.switchAudioTrack(audioSwitch(english, command, 1)));

    var french = accepted(service.switchAudioTrack(audioSwitch(english, command, 1)));

    assertThat(accepted(second.get()).currentFormatAttempt())
        .isEqualTo(english.currentFormatAttempt());
    assertThat(streams.createdCommands).hasSize(2);
    assertThat(readySession(french).getStreamSessionId())
        .isEqualTo(streams.createdCommands.getLast().registration().streamSessionId());
  }

  // ADR 0064: a stream session for another audio track chooses an end for that track.
  @Test
  @DisplayName(
      "Should let the stream session for the chosen audio track choose its own end when an audio"
          + " change replaces the stream session")
  void shouldLetTheStreamSessionForTheChosenAudioChooseItsOwnEndWhenAnAudioChangeReplacesIt() {
    var command = startCommand().build();
    streams.sourceProbe = probeWithAForcedFrenchPgsTrack();
    streams.fixedMediaEnd = Optional.of(ENGLISH_END);
    var english = accepted(service.start(command));
    streams.fixedMediaEnd = Optional.of(FRENCH_END);

    var french = accepted(service.switchAudioTrack(audioSwitch(english, command, 1)));

    var replacement = streams.createdCommands.getLast();
    assertThat(replacement.audioTrackPosition()).hasValue(1);
    assertThat(replacement.fixedMediaEnd()).isEmpty();
    assertThat(readySession(french).getFixedMediaEnd()).contains(FRENCH_END);
  }

  // Every source stream ended there, so no audio track plays past it.
  @Test
  @DisplayName(
      "Should keep the end where every source stream ended when an audio change replaces the"
          + " stream session")
  void shouldKeepTheEndWhereEverySourceStreamEndedWhenAnAudioChangeReplacesTheStreamSession() {
    var command = startCommand().build();
    streams.sourceProbe = probeWithAForcedFrenchPgsTrack();
    streams.fixedMediaEnd = Optional.of(ENGLISH_END);
    var english = accepted(service.start(command));
    var normalEnd = Duration.ofMinutes(19);
    readySession(english).tryMarkShortCopy(new ShortCopy(189, normalEnd, true));

    accepted(service.switchAudioTrack(audioSwitch(english, command, 1)));

    var replacement = streams.createdCommands.getLast();
    assertThat(replacement.fixedMediaEnd()).isEmpty();
    assertThat(replacement.foundMediaEnd()).contains(normalEnd);
  }

  // A stream session that starts at or past its media end ends at the media end of its own audio
  // track, which another track can run past (ADR 0064).
  @Test
  @DisplayName(
      "Should let the stream session for the chosen audio track choose its own end when an audio"
          + " change replaces one that starts at or past its media end")
  void shouldLetTheChosenAudioChooseItsOwnEndWhenAnAudioChangeReplacesAStartAtOrPastTheMediaEnd() {
    var resumedAt = ENGLISH_END.plusSeconds(30);
    var command = startCommand().startPosition(Optional.of(resumedAt)).build();
    streams.sourceProbe = probeWithAForcedFrenchPgsTrack();
    streams.fixedMediaEnd = Optional.of(ENGLISH_END);
    var english = accepted(service.start(command));
    assertThat(readySession(english).startsAtOrPastMediaEnd()).isTrue();
    streams.fixedMediaEnd = Optional.of(FRENCH_END);

    var french =
        accepted(
            service.switchAudioTrack(
                audioSwitchBuilder(english, command)
                    .audioTrackPosition(1)
                    .position(resumedAt)
                    .build()));

    assertThat(readySession(french).startsAtOrPastMediaEnd()).isFalse();
    assertThat(readySession(french).getMediaEnd()).isEqualTo(FRENCH_END);
    var replacement = streams.createdCommands.getLast();
    assertThat(replacement.audioTrackPosition()).hasValue(1);
    assertThat(replacement.fixedMediaEnd()).isEmpty();
  }

  // An encoded rendition plays to the end of its group, including any silence (ADR 0043).
  @Test
  @DisplayName(
      "Should keep the media end of the stream session when a copy with an encoded audio rendition"
          + " fails")
  void shouldKeepTheMediaEndOfTheStreamSessionWhenACopyWithAnEncodedAudioRenditionFails() {
    var command = startCommand().build();
    streams.audioDelivery = anEncodedRendition();
    var copy = accepted(service.start(command));
    assertThat(readySession(copy).getFixedMediaEnd()).isEmpty();

    service.reportFormatFailure(report(copy, command).build()).orElseThrow();

    assertThat(streams.createdCommands.getLast().fixedMediaEnd())
        .contains(readySession(copy).getMediaEnd());
  }

  // The stream session that plays on keeps its own end, and the next format attempt chooses one
  // for the chosen audio track (ADR 0064).
  @Test
  @DisplayName(
      "Should let the next format attempt choose the end of the chosen audio track when an audio"
          + " change kept the stream session")
  void shouldLetTheNextFormatAttemptChooseTheEndOfTheChosenAudioWhenAnAudioChangeKeptTheSession() {
    var command = startCommand().build();
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.fixedMediaEnd = Optional.of(ENGLISH_END);
    var english = accepted(service.start(command));
    var kept = accepted(service.switchAudioTrack(audioSwitch(english, command, 1)));

    service.reportFormatFailure(report(kept, command).build()).orElseThrow();

    var recovery = streams.createdCommands.getLast();
    assertThat(recovery.audioTrackPosition()).hasValue(1);
    assertThat(recovery.fixedMediaEnd()).isEmpty();
  }

  // Recovery keeps the end of a failed stream session only for the audio track that it played.
  @Test
  @DisplayName(
      "Should let the recovery after a failed copy choose the end of the chosen audio track when an"
          + " audio change kept the stream session")
  void shouldLetTheRecoveryAfterAFailedCopyChooseTheEndOfTheChosenAudioWhenAnAudioChangeKeptIt() {
    var command = startCommand().build();
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.fixedMediaEnd = Optional.of(ENGLISH_END);
    var english = accepted(service.start(command));
    var kept = accepted(service.switchAudioTrack(audioSwitch(english, command, 1)));

    service.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            kept.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));

    var recovery = streams.createdCommands.getLast();
    assertThat(recovery.audioTrackPosition()).hasValue(1);
    assertThat(recovery.fixedMediaEnd()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the end of the stream session's own audio track when the viewer changes back to"
          + " it")
  void shouldKeepTheEndOfTheStreamSessionsOwnAudioTrackWhenTheViewerChangesBackToIt() {
    var command = startCommand().build();
    streams.sourceProbe = probeWithTwoAudioTracks();
    streams.fixedMediaEnd = Optional.of(ENGLISH_END);
    var english = accepted(service.start(command));
    accepted(service.switchAudioTrack(audioSwitch(english, command, 1)));
    var back = accepted(service.switchAudioTrack(audioSwitch(english, command, 0)));

    service.reportFormatFailure(report(back, command).build()).orElseThrow();

    var recovery = streams.createdCommands.getLast();
    assertThat(recovery.audioTrackPosition()).hasValue(0);
    assertThat(recovery.fixedMediaEnd()).contains(ENGLISH_END);
  }

  // The copy fails while the stream session for the chosen audio track starts, so the recovery
  // plays that track and chooses its end (ADR 0064).
  @Test
  @DisplayName(
      "Should let the recovery choose the end of the chosen audio track when the copy fails during"
          + " its replacement")
  void shouldLetTheRecoveryChooseTheEndOfTheChosenAudioWhenTheCopyFailsDuringItsReplacement() {
    var command = startCommand().build();
    streams.sourceProbe = probeWithAForcedFrenchPgsTrack();
    streams.fixedMediaEnd = Optional.of(ENGLISH_END);
    var english = accepted(service.start(command));
    streams.duringNextCreation =
        _ ->
            service.onVideoCopyOutputMismatch(
                new VideoCopyOutputMismatchEvent(
                    english.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));

    service.switchAudioTrack(audioSwitch(english, command, 1));

    var recovery = streams.createdCommands.getLast();
    assertThat(streams.createdCommands).hasSize(3);
    assertThat(recovery.audioTrackPosition()).hasValue(1);
    assertThat(recovery.fixedMediaEnd()).isEmpty();
  }

  // The encode ends before its replacement starts, so a refusal restarts the earlier audio track.
  @Test
  @DisplayName(
      "Should restart the earlier audio track with its end when the server refuses the stream"
          + " session for the chosen audio track after an encode")
  void shouldRestartTheEarlierAudioTrackWithItsEndWhenTheServerRefusesTheChosenAudioTrack() {
    var command = startCommand().build();
    streams.sourceProbe = probeWithAForcedFrenchPgsTrack();
    streams.copiesTheSource = false;
    streams.fixedMediaEnd = Optional.of(ENGLISH_END);
    var english = accepted(service.start(command));
    streams.nextRejections.add(new CreateStreamSessionRejection.NoEligibleVideoFormat());

    service.switchAudioTrack(audioSwitch(english, command, 1));

    assertThat(streams.createdCommands)
        .extracting(
            CreateStreamSessionCommand::audioTrackPosition,
            CreateStreamSessionCommand::fixedMediaEnd)
        .containsExactly(
            tuple(OptionalInt.empty(), Optional.empty()),
            tuple(OptionalInt.of(1), Optional.empty()),
            tuple(OptionalInt.empty(), Optional.of(ENGLISH_END)));
  }

  @Test
  @DisplayName("Should report a closed playback session when the viewer switches after it ended")
  void shouldReportAClosedPlaybackSessionWhenTheViewerSwitchesAfterItEnded() {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlayOfTwoAudioTracks(service, command);
    service.close(request(directPlay, command));

    var outcome = service.switchAudioTrack(audioSwitch(directPlay, command, 1));

    assertThat(outcome)
        .isEqualTo(Outcome.rejected(new AudioTrackSwitchRejection.PlaybackSessionClosed()));
  }

  private PlaybackSessionSnapshot startDirectPlayOfTwoAudioTracks(
      PlaybackSessionService playback, StartPlaybackSessionCommand command) {
    streams.sourceProbe = probeWithTwoAudioTracks();
    return startDirectPlay(playback, command);
  }

  private static MediaProbe probeWithTwoAudioTracks() {
    return defaultProbeBuilder()
        .streams(
            List.of(
                audioStreamBuilder("aac").index(1).language(Optional.of("eng")).build(),
                audioStreamBuilder("aac").index(2).language(Optional.of("fra")).build()))
        .build();
  }

  private static MediaProbe probeWithAForcedFrenchPgsTrack() {
    var forcedFrenchPgs =
        StreamInfo.builder()
            .index(3)
            .codecType("subtitle")
            .codec(Optional.of("hdmv_pgs_subtitle"))
            .language(Optional.of("fra"))
            .forcedDisposition(true)
            .build();
    return probeWithTwoAudioTracks().toBuilder()
        .streams(
            Stream.concat(probeWithTwoAudioTracks().streams().stream(), Stream.of(forcedFrenchPgs))
                .toList())
        .build();
  }

  private SwitchPlaybackAudioTrackCommand audioSwitch(
      PlaybackSessionSnapshot snapshot, StartPlaybackSessionCommand command, int trackPosition) {
    return audioSwitchBuilder(snapshot, command).audioTrackPosition(trackPosition).build();
  }

  private SwitchPlaybackAudioTrackCommand.SwitchPlaybackAudioTrackCommandBuilder audioSwitchBuilder(
      PlaybackSessionSnapshot snapshot, StartPlaybackSessionCommand command) {
    return SwitchPlaybackAudioTrackCommand.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .streamSessionId(snapshot.currentFormatAttempt().streamSessionId())
        .identity(command.identity())
        .position(Duration.ZERO);
  }

  private PlaybackSessionSnapshot startDirectPlay(
      PlaybackSessionService playback, StartPlaybackSessionCommand command) {
    streams.coversTheSourceForDirectPlay = true;
    var snapshot = accepted(playback.start(command));
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY));
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    return snapshot;
  }

  // ADR 0052: a rejected Dolby Vision copy on a PQ or HLG base first falls back to the copy with
  // Dolby Vision stripped in every playback choice. Original and a fixed quality stay selected and
  // name the change; Auto's recoveries are not announced.
  @ParameterizedTest
  @CsvSource({
    "AUTO, PROFILE_8_1, DECODE_ERROR,",
    "AUTO, PROFILE_10_4, UNSUPPORTED_FORMAT,",
    "ORIGINAL, PROFILE_8_1, UNSUPPORTED_FORMAT, DOLBY_VISION_STRIPPED",
    "ORIGINAL, PROFILE_8_4, DECODE_ERROR, DOLBY_VISION_STRIPPED",
    "ORIGINAL, PROFILE_10_1, DECODE_ERROR, DOLBY_VISION_STRIPPED",
    "ORIGINAL, PROFILE_10_4, DECODE_ERROR, DOLBY_VISION_STRIPPED",
    "HIGH_720P, PROFILE_8_4, UNSUPPORTED_FORMAT, DOLBY_VISION_STRIPPED",
    "UHD_4K, PROFILE_10_1, DECODE_ERROR, DOLBY_VISION_STRIPPED"
  })
  @DisplayName(
      "Should play the copy with Dolby Vision stripped when the client rejects a Dolby Vision copy"
          + " on an HDR base")
  void shouldPlayTheCopyWithDolbyVisionStrippedWhenTheClientRejectsADolbyVisionCopyOnAnHdrBase(
      VideoQuality quality,
      DolbyVisionProfile profile,
      PlaybackFormatFailure reason,
      PlaybackFormatChange expectedChange) {
    streams.copiedDolbyVision = Optional.of(profile);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(quality)).build();
    var dolbyVisionCopy = accepted(playback.start(command));

    var stripped =
        playback
            .reportFormatFailure(report(dolbyVisionCopy, command).reason(reason).build())
            .orElseThrow();

    assertThat(stripped.formatAttemptCount()).isEqualTo(2);
    assertThat(stripped.playbackChoice()).isEqualTo(quality);
    assertThat(stripped.formatChange()).isEqualTo(Optional.ofNullable(expectedChange));
    assertThatTheCopyWithDolbyVisionStrippedPlays(stripped);
    assertThat(streams.getAllSessions())
        .singleElement()
        .extracting(StreamSession::getStreamSessionId)
        .isEqualTo(stripped.currentFormatAttempt().streamSessionId());
    assertThat(streams.createdCommands.getLast())
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint())
              .isEqualTo(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE);
          assertThat(next.options().quality()).isEqualTo(quality);
        });
  }

  // The worker reports a conversion failure only from a profile 7 copy on a PQ base (#651), so it
  // names a Dolby Vision copy on an HDR base even before its format attempt is ready, and the copy
  // with Dolby Vision stripped follows in every playback choice (ADR 0052).
  @ParameterizedTest
  @CsvSource({"AUTO,", "ORIGINAL, DOLBY_VISION_STRIPPED", "HIGH_720P, DOLBY_VISION_STRIPPED"})
  @DisplayName(
      "Should play the copy with Dolby Vision stripped when the conversion failure arrives before"
          + " creation returns")
  void shouldPlayTheCopyWithDolbyVisionStrippedWhenTheConversionFailureArrivesBeforeCreationReturns(
      VideoQuality quality, PlaybackFormatChange expectedChange) {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    streams.duringNextCreation =
        child ->
            playback.onDolbyVisionConversionFailed(
                new DolbyVisionConversionFailedEvent(
                    child.registration(), UUID.randomUUID(), "default"));
    var command = startCommand().options(qualityOptions(quality)).build();

    var stripped = accepted(playback.start(command));

    assertThat(stripped.formatAttemptCount()).isEqualTo(2);
    assertThat(stripped.playbackChoice()).isEqualTo(quality);
    assertThat(stripped.formatChange()).isEqualTo(Optional.ofNullable(expectedChange));
    assertThatTheCopyWithDolbyVisionStrippedPlays(stripped);
    assertThat(streams.createdCommands.getLast())
        .satisfies(next -> {
          assertThat(next.videoFormatConstraint())
              .isEqualTo(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE);
          assertThat(next.options().quality()).isEqualTo(quality);
        });
  }

  // Profiles 5 and 10.0 have no compatible base, so the server never strips their Dolby Vision.
  @ParameterizedTest
  @CsvSource({
    "AUTO, PROFILE_5, AUTO,",
    "ORIGINAL, PROFILE_5, AUTO, COPY_FAILED",
    "ORIGINAL, PROFILE_10_0, AUTO, COPY_FAILED",
    "FULL_HD_1080P, PROFILE_10_0, FULL_HD_1080P, COPY_FAILED"
  })
  @DisplayName(
      "Should start an encode as the second format attempt when the client rejects a Dolby Vision"
          + " copy without a compatible base")
  void shouldStartAnEncodeAsTheSecondFormatAttemptWhenTheClientRejectsADolbyVisionCopyWithoutABase(
      VideoQuality quality,
      DolbyVisionProfile profile,
      VideoQuality expectedChoice,
      PlaybackFormatChange expectedChange) {
    streams.copiedDolbyVision = Optional.of(profile);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(quality)).build();
    var dolbyVisionCopy = accepted(playback.start(command));

    var encode =
        playback.reportFormatFailure(report(dolbyVisionCopy, command).build()).orElseThrow();

    assertThatAnEncodeIsTheFormatAttempt(encode, 2);
    assertThat(encode.playbackChoice()).isEqualTo(expectedChoice);
    assertThat(encode.formatChange()).isEqualTo(Optional.ofNullable(expectedChange));
  }

  // ADR 0052: the copy with Dolby Vision stripped copies the same video stream, so it would fail as
  // a mismatched or short copy does. Those failures go straight to the encode.
  @ParameterizedTest
  @MethodSource("dolbyVisionCopyWorkerFailures")
  @DisplayName(
      "Should start an encode without the stripped copy when a Dolby Vision copy mismatches or runs"
          + " short")
  void shouldStartAnEncodeWithoutTheStrippedCopyWhenADolbyVisionCopyMismatchesOrRunsShort(
      VideoQuality quality,
      BiConsumer<PlaybackSessionService, StreamSessionRegistration> failCopy,
      VideoQuality expectedChoice,
      Optional<PlaybackFormatChange> expectedChange) {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(quality)).build();
    var dolbyVisionCopy = accepted(playback.start(command));

    failCopy.accept(playback, dolbyVisionCopy.currentFormatAttempt().registration());

    var encode = playback.access(request(dolbyVisionCopy, command)).orElseThrow();
    assertThatAnEncodeIsTheFormatAttempt(encode, 2);
    assertThat(encode.playbackChoice()).isEqualTo(expectedChoice);
    assertThat(encode.formatChange()).isEqualTo(expectedChange);
    assertThat(encode.decisions().getLast().reasons()).containsExactly(DecisionReason.COPY_FAILED);
  }

  static Stream<Arguments> dolbyVisionCopyWorkerFailures() {
    BiConsumer<PlaybackSessionService, StreamSessionRegistration> mismatch =
        (playback, registration) ->
            playback.onVideoCopyOutputMismatch(
                new VideoCopyOutputMismatchEvent(registration, UUID.randomUUID(), "default"));
    BiConsumer<PlaybackSessionService, StreamSessionRegistration> runShort =
        (playback, registration) -> playback.onCopiedVariantRanShort(ranShort(registration));
    var copyFailed = Optional.of(PlaybackFormatChange.COPY_FAILED);
    return Stream.of(
        Arguments.of(
            VideoQuality.AUTO,
            Named.of("output mismatch", mismatch),
            VideoQuality.AUTO,
            Optional.empty()),
        Arguments.of(
            VideoQuality.ORIGINAL,
            Named.of("output mismatch", mismatch),
            VideoQuality.AUTO,
            copyFailed),
        Arguments.of(
            VideoQuality.ORIGINAL, Named.of("short copy", runShort), VideoQuality.AUTO, copyFailed),
        Arguments.of(
            VideoQuality.HIGH_720P,
            Named.of("short copy", runShort),
            VideoQuality.HIGH_720P,
            copyFailed));
  }

  // ADR 0052: a format error during the copy with Dolby Vision stripped falls back to the encode,
  // as during any HLS copy: in Auto for Original, and at the same fixed quality.
  @ParameterizedTest
  @CsvSource({
    "AUTO, AUTO,",
    "ORIGINAL, AUTO, COPY_FAILED",
    "FULL_HD_1080P, FULL_HD_1080P, COPY_FAILED"
  })
  @DisplayName("Should reach an encode when the client rejects the copy with Dolby Vision stripped")
  void shouldReachAnEncodeWhenTheClientRejectsTheCopyWithDolbyVisionStripped(
      VideoQuality quality, VideoQuality expectedChoice, PlaybackFormatChange expectedChange) {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(quality)).build();
    var dolbyVisionCopy = accepted(playback.start(command));
    var stripped =
        playback.reportFormatFailure(report(dolbyVisionCopy, command).build()).orElseThrow();

    var encode = playback.reportFormatFailure(report(stripped, command).build()).orElseThrow();

    assertThatTheCopyWithDolbyVisionStrippedPlays(stripped);
    assertThatAnEncodeIsTheFormatAttempt(encode, 3);
    assertThat(encode.playbackChoice()).isEqualTo(expectedChoice);
    assertThat(encode.formatChange()).isEqualTo(Optional.ofNullable(expectedChange));
    assertThat(streams.createdCommands.getLast().options().quality()).isEqualTo(expectedChoice);
  }

  // ADR 0052: a step that the declaration or the workers rule out is skipped, so a rejected Dolby
  // Vision copy whose stripped copy is not eligible reaches the encode at once.
  @ParameterizedTest
  @CsvSource({
    "AUTO, AUTO,",
    "ORIGINAL, AUTO, COPY_FAILED",
    "MEDIUM_480P, MEDIUM_480P, COPY_FAILED"
  })
  @DisplayName(
      "Should encode the next format attempt when the copy with Dolby Vision stripped is not"
          + " eligible")
  void shouldEncodeTheNextFormatAttemptWhenTheCopyWithDolbyVisionStrippedIsNotEligible(
      VideoQuality quality, VideoQuality expectedChoice, PlaybackFormatChange expectedChange) {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(quality)).build();
    var dolbyVisionCopy = accepted(playback.start(command));
    streams.copiesTheSource = false;

    var encode =
        playback.reportFormatFailure(report(dolbyVisionCopy, command).build()).orElseThrow();

    assertThat(streams.createdCommands.getLast().videoFormatConstraint())
        .isEqualTo(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE);
    assertThatAnEncodeIsTheFormatAttempt(encode, 2);
    assertThat(encode.playbackChoice()).isEqualTo(expectedChoice);
    assertThat(encode.formatChange()).isEqualTo(Optional.ofNullable(expectedChange));
  }

  // The format attempt after a rejected Dolby Vision copy copies with Dolby Vision stripped, or
  // encodes when that copy is not eligible; either way the failed Dolby Vision copy is its cause.
  @ParameterizedTest
  @CsvSource({"true, COPY", "false, ENCODE"})
  @DisplayName(
      "Should name the failed Dolby Vision copy as the cause when the format attempt after it"
          + " strips Dolby Vision or encodes")
  void shouldNameTheFailedDolbyVisionCopyAsTheCauseWhenTheNextFormatAttemptStripsOrEncodes(
      boolean strippedCopyEligible, PlaybackDelivery expectedDelivery) {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(4).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var dolbyVisionCopy = accepted(playback.start(command));
    streams.copiesTheSource = strippedCopyEligible;

    var next = playback.reportFormatFailure(report(dolbyVisionCopy, command).build()).orElseThrow();

    assertThat(next.decisions())
        .extracting(decision -> decision.video().delivery(), PlaybackDecision::reasons)
        .containsExactly(
            tuple(PlaybackDelivery.COPY, List.of()),
            tuple(expectedDelivery, List.of(DecisionReason.DOLBY_VISION_COPY_FAILED)));
  }

  // ADR 0052: four format attempts hold Original's direct play, Dolby Vision copy, stripped copy
  // and encode.
  @Test
  @DisplayName(
      "Should reach an encode in Auto from direct play when the default budget holds every Dolby"
          + " Vision step")
  void shouldReachAnEncodeInAutoFromDirectPlayWhenTheDefaultBudgetHoldsEveryDolbyVisionStep() {
    var steps = failDirectPlayThenTheDolbyVisionCopy(4);

    var encode =
        steps.playback().reportFormatFailure(report(steps.stripped(), steps.command()).build());

    assertThat(encode)
        .hasValueSatisfying(snapshot -> {
          assertThatAnEncodeIsTheFormatAttempt(snapshot, 4);
          assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
          assertThat(snapshot.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
        });
  }

  // ADR 0052: a budget of three ends Original's playback when the stripped copy fails.
  @Test
  @DisplayName(
      "Should end with attempts exhausted from direct play when a budget of three meets a failed"
          + " stripped copy")
  void shouldEndWithAttemptsExhaustedFromDirectPlayWhenABudgetOfThreeMeetsAFailedStrippedCopy() {
    var steps = failDirectPlayThenTheDolbyVisionCopy(3);

    var failed =
        steps.playback().reportFormatFailure(report(steps.stripped(), steps.command()).build());

    assertThat(failed)
        .hasValueSatisfying(snapshot ->
            assertThatAttemptsRanOutAfterTheStrippedCopy(snapshot, steps.stripped(), 3));
  }

  // The stripped copy is a format attempt of its own, so it needs room in the budget: under two,
  // direct play and the Dolby Vision copy use both.
  @Test
  @DisplayName(
      "Should end with attempts exhausted without a stripped copy when the Dolby Vision copy fails"
          + " with no attempt left")
  void
      shouldEndWithAttemptsExhaustedWithoutAStrippedCopyWhenTheDolbyVisionCopyFailsWithNoAttemptLeft() {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(service, command);
    var dolbyVisionCopy =
        service.reportFormatFailure(report(directPlay, command).build()).orElseThrow();

    var failed =
        service.reportFormatFailure(report(dolbyVisionCopy, command).build()).orElseThrow();

    assertThat(failed.formatAttemptCount()).isEqualTo(2);
    assertThat(failed.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(failed.formatChange()).isEmpty();
    assertThat(failed.currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                dolbyVisionCopy.currentFormatAttempt().registration(),
                new PlaybackSessionFailure.AttemptsExhausted()));
    assertThat(streams.createdCommands)
        .extracting(CreateStreamSessionCommand::videoFormatConstraint)
        .doesNotContain(VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // ADR 0052: a client changes its playback choice by creating a playback session. After Original
  // changed to Auto with the whole budget spent, the viewer's pick of Original starts afresh like
  // a reopened media title: it spends no format attempt and keeps none of the failures.
  @Test
  @DisplayName(
      "Should start Original afresh with the full budget when the viewer picks Original again after"
          + " the change to Auto")
  void
      shouldStartOriginalAfreshWithTheFullBudgetWhenTheViewerPicksOriginalAgainAfterTheChangeToAuto() {
    var steps = failDirectPlayThenTheDolbyVisionCopy(4);
    var encode =
        steps
            .playback()
            .reportFormatFailure(report(steps.stripped(), steps.command()).build())
            .orElseThrow();
    assertThat(encode.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(encode.formatAttemptCount()).isEqualTo(4);

    var picked = startDirectPlay(steps.playback(), underANewPlaybackSessionId(steps.command()));
    steps.playback().close(request(encode, steps.command()));

    assertThat(picked.playbackSessionId()).isNotEqualTo(encode.playbackSessionId());
    assertThat(picked.formatAttemptCount()).isEqualTo(1);
    assertThat(picked.maximumFormatAttempts()).isEqualTo(4);
    assertThat(picked.formatChange()).isEmpty();
    assertThat(picked.decisions()).extracting(PlaybackDecision::formatAttempt).containsExactly(1);
    assertThat(streams.getAllSessions()).containsExactly(readySession(picked));
  }

  // ADR 0052: the earlier playback session's failures do not follow the pick, so every step that
  // failed before is tried again, in order, before the encode.
  @Test
  @DisplayName(
      "Should try the Dolby Vision copy, the stripped copy and the encode again when Original"
          + " picked again after the change to Auto fails")
  void shouldTryTheDolbyVisionCopyTheStrippedCopyAndTheEncodeAgainWhenOriginalPickedAgainFails() {
    var steps = failDirectPlayThenTheDolbyVisionCopy(4);
    var encode =
        steps
            .playback()
            .reportFormatFailure(report(steps.stripped(), steps.command()).build())
            .orElseThrow();
    var picked = startDirectPlay(steps.playback(), underANewPlaybackSessionId(steps.command()));
    steps.playback().close(request(encode, steps.command()));

    var dolbyVisionCopy =
        steps.playback().reportFormatFailure(report(picked, steps.command()).build()).orElseThrow();
    var stripped =
        steps
            .playback()
            .reportFormatFailure(report(dolbyVisionCopy, steps.command()).build())
            .orElseThrow();
    var encodeAgain =
        steps.playback().reportFormatFailure(report(stripped, steps.command()).build());

    assertThat(readySession(dolbyVisionCopy).getTranscodeDecision().videoDolbyVisionOutput())
        .isPresent();
    assertThat(dolbyVisionCopy.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThatTheCopyWithDolbyVisionStrippedPlays(stripped);
    assertThat(stripped.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(encodeAgain)
        .hasValueSatisfying(snapshot -> {
          assertThatAnEncodeIsTheFormatAttempt(snapshot, 4);
          assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
        });
  }

  private record DolbyVisionSteps(
      PlaybackSessionService playback,
      StartPlaybackSessionCommand command,
      PlaybackSessionSnapshot stripped) {}

  // Original direct-plays a profile 8.1 file, and the client rejects direct play and then the Dolby
  // Vision copy, so the stripped copy plays as the third format attempt.
  private DolbyVisionSteps failDirectPlayThenTheDolbyVisionCopy(int maximum) {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    var playback = serviceRunning(Runnable::run).maximumFormatAttempts(maximum).build();
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var directPlay = startDirectPlay(playback, command);
    var dolbyVisionCopy =
        playback.reportFormatFailure(report(directPlay, command).build()).orElseThrow();
    assertThat(dolbyVisionCopy.formatChange()).isEmpty();
    assertThat(dolbyVisionCopy.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready ->
                assertThat(ready.session().getTranscodeDecision().videoDolbyVisionOutput())
                    .isPresent());
    var stripped =
        playback.reportFormatFailure(report(dolbyVisionCopy, command).build()).orElseThrow();
    assertThat(stripped.formatAttemptCount()).isEqualTo(3);
    assertThat(stripped.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThatTheCopyWithDolbyVisionStrippedPlays(stripped);
    return new DolbyVisionSteps(playback, command, stripped);
  }

  // ADR 0052: with two format attempts, the stripped copy is the last one.
  @Test
  @DisplayName(
      "Should end with attempts exhausted when the stripped copy fails under a budget of two")
  void shouldEndWithAttemptsExhaustedWhenTheStrippedCopyFailsUnderABudgetOfTwo() {
    streams.copiedDolbyVision = Optional.of(DolbyVisionProfile.PROFILE_8_1);
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var dolbyVisionCopy = accepted(service.start(command));
    var stripped =
        service.reportFormatFailure(report(dolbyVisionCopy, command).build()).orElseThrow();

    var failed = service.reportFormatFailure(report(stripped, command).build()).orElseThrow();

    assertThatTheCopyWithDolbyVisionStrippedPlays(stripped);
    assertThatAttemptsRanOutAfterTheStrippedCopy(failed, stripped, 2);
  }

  private void assertThatTheCopyWithDolbyVisionStrippedPlays(PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              var decision = ready.session().getTranscodeDecision();
              assertThat(decision.transcodeMode().copiesVideo()).isTrue();
              assertThat(decision.videoBitstreamRewrites())
                  .containsExactly(BitstreamRewrite.STRIP_DOLBY_VISION);
              assertThat(decision.videoDolbyVisionOutput()).isEmpty();
            });
  }

  private void assertThatAnEncodeIsTheFormatAttempt(
      PlaybackSessionSnapshot snapshot, int formatAttemptCount) {
    assertThat(snapshot.formatAttemptCount()).isEqualTo(formatAttemptCount);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isFalse();
              assertThat(streams.getAllSessions()).containsExactly(ready.session());
            });
  }

  private void assertThatAttemptsRanOutAfterTheStrippedCopy(
      PlaybackSessionSnapshot failed, PlaybackSessionSnapshot stripped, int maximum) {
    assertThat(failed.formatAttemptCount()).isEqualTo(maximum);
    assertThat(failed.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(failed.formatChange()).contains(PlaybackFormatChange.DOLBY_VISION_STRIPPED);
    assertThat(failed.currentFormatAttempt())
        .isEqualTo(
            new PlaybackFormatAttempt.Failed(
                stripped.currentFormatAttempt().registration(),
                new PlaybackSessionFailure.AttemptsExhausted()));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // ADR 0052: a copy that ran short after every source stream ended ends playback normally, and
  // that end wins over every failure in its stream session.
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL", "HIGH_720P"})
  @DisplayName(
      "Should answer a format failure report with the normal end when the copy ended normally")
  void shouldAnswerAFormatFailureReportWithTheNormalEndWhenTheCopyEndedNormally(
      VideoQuality quality) {
    var command = startCommand().options(qualityOptions(quality)).build();
    var initial = accepted(service.start(command));
    var copy = endNormally(initial);

    var answered = service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThatTheCopyStillPlaysToItsNormalEnd(answered, copy, quality);
  }

  @ParameterizedTest
  @MethodSource("workerFailures")
  @DisplayName("Should keep the normal end when a worker failure follows it")
  void shouldKeepTheNormalEndWhenAWorkerFailureFollowsIt(
      BiConsumer<PlaybackSessionService, StreamSessionRegistration> workerFailure) {
    var command = startCommand().options(qualityOptions(VideoQuality.ORIGINAL)).build();
    var initial = accepted(service.start(command));
    var copy = endNormally(initial);

    workerFailure.accept(service, copy.getRegistration());

    assertThatTheCopyStillPlaysToItsNormalEnd(
        service.access(request(initial, command)).orElseThrow(), copy, VideoQuality.ORIGINAL);
  }

  private static Stream<Arguments> workerFailures() {
    return Stream.of(
        Arguments.of(
            Named.<BiConsumer<PlaybackSessionService, StreamSessionRegistration>>of(
                "copy output mismatch",
                (playback, registration) ->
                    playback.onVideoCopyOutputMismatch(
                        new VideoCopyOutputMismatchEvent(
                            registration, UUID.randomUUID(), "default")))),
        Arguments.of(
            Named.<BiConsumer<PlaybackSessionService, StreamSessionRegistration>>of(
                "invalid specification",
                (playback, registration) ->
                    playback.onTerminalTranscodeFailure(
                        terminalFailure(registration, TranscodeFailure.INVALID_SPECIFICATION)))),
        Arguments.of(
            Named.<BiConsumer<PlaybackSessionService, StreamSessionRegistration>>of(
                "copied audio rendition without samples",
                (playback, registration) ->
                    playback.onCopiedStreamsWithoutSamples(
                        withoutSamples(registration, Set.of(2))))),
        Arguments.of(
            Named.<BiConsumer<PlaybackSessionService, StreamSessionRegistration>>of(
                "copied video without samples",
                (playback, registration) ->
                    playback.onCopiedStreamsWithoutSamples(
                        copiedVideoOrTrackWithoutSamples(registration, Set.of(0))))));
  }

  private static StreamSession endNormally(PlaybackSessionSnapshot snapshot) {
    var copy = ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
    copy.tryMarkShortCopy(new ShortCopy(3, Duration.ofSeconds(24), true));
    return copy;
  }

  private void assertThatTheCopyStillPlaysToItsNormalEnd(
      PlaybackSessionSnapshot snapshot, StreamSession copy, VideoQuality quality) {
    assertThat(snapshot.formatAttemptCount()).isEqualTo(1);
    assertThat(snapshot.playbackChoice()).isEqualTo(quality);
    assertThat(snapshot.formatChange()).isEmpty();
    assertThat(snapshot.currentFormatAttempt()).isEqualTo(new PlaybackFormatAttempt.Ready(copy));
    assertThat(copy.getNormalEnd()).contains(Duration.ofSeconds(24));
    assertThat(streams.getAllSessions()).containsExactly(copy);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  @DisplayName("Should reject the total attempt limit when it is not positive")
  void shouldRejectTheTotalAttemptLimitWhenItIsNotPositive(int maximum) {
    var builder =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(Runnable::run)
            .maximumFormatAttempts(maximum);

    assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
  }

  // Auto's recoveries are not announced; Original's failed copy changes to Auto, and a fixed
  // quality's failed copy keeps the fixed quality (ADR 0052).
  @ParameterizedTest
  @MethodSource("racingCopyFailures")
  @DisplayName("Should reserve one replacement when client and worker failures race")
  void shouldReserveOneReplacementWhenClientAndWorkerFailuresRace(
      VideoQuality quality,
      VideoQuality expectedChoice,
      PlaybackFormatChange expectedChange,
      BiConsumer<PlaybackSessionService, StreamSessionRegistration> workerFailure)
      throws Exception {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(work::add)
            .maximumFormatAttempts(3)
            .clock(clock)
            .build();
    var command = startCommand().options(qualityOptions(quality)).build();
    var initial = accepted(playback.start(command));
    var ready = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var client =
          threads.submit(() -> {
            ready.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return playback.reportFormatFailure(report(initial, command).build());
          });
      var worker =
          threads.submit(() -> {
            ready.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            workerFailure.accept(playback, initial.currentFormatAttempt().registration());
            return true;
          });
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      release.countDown();
      client.get(5, TimeUnit.SECONDS);
      worker.get(5, TimeUnit.SECONDS);
    }

    var pending = playback.access(request(initial, command)).orElseThrow();
    assertThat(pending.formatAttemptCount()).isEqualTo(2);
    assertThat(pending.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(pending.playbackChoice()).isEqualTo(expectedChoice);
    assertThat(pending.formatChange()).isEqualTo(Optional.ofNullable(expectedChange));
    assertThat(playback.reportFormatFailure(report(pending, command).build())).contains(pending);
    drain(work);
    var result = playback.access(request(initial, command)).orElseThrow();
    assertThat(result.formatAttemptCount()).isEqualTo(2);
    assertThat(result.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    assertThat(playback.reportFormatFailure(report(initial, command).build())).contains(result);
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            initial.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));
    assertThat(playback.access(request(initial, command))).contains(result);
    assertThat(streams.getActiveSessionCount()).isEqualTo(1);
  }

  private static Stream<Arguments> racingCopyFailures() {
    var choices =
        List.of(
            Arguments.of(VideoQuality.AUTO, VideoQuality.AUTO, null),
            Arguments.of(
                VideoQuality.ORIGINAL, VideoQuality.AUTO, PlaybackFormatChange.COPY_FAILED),
            Arguments.of(
                VideoQuality.HIGH_720P, VideoQuality.HIGH_720P, PlaybackFormatChange.COPY_FAILED));
    return choices.stream()
        .flatMap(choice ->
            copyFailures()
                .map(failure ->
                    Arguments.of(choice.get()[0], choice.get()[1], choice.get()[2], failure)));
  }

  // The worker's two failures of a copy that every playback choice falls back from.
  private static Stream<Named<BiConsumer<PlaybackSessionService, StreamSessionRegistration>>>
      copyFailures() {
    return Stream.of(
        Named.of(
            "copy output mismatch",
            (playback, registration) ->
                playback.onVideoCopyOutputMismatch(
                    new VideoCopyOutputMismatchEvent(registration, UUID.randomUUID(), "default"))),
        Named.of(
            "copy that runs short while a source stream still has media",
            (playback, registration) -> playback.onCopiedVariantRanShort(ranShort(registration))));
  }

  private static CopiedVariantRanShortEvent ranShort(StreamSessionRegistration registration) {
    return CopiedVariantRanShortEvent.builder()
        .registration(registration)
        .jobAttemptId(UUID.randomUUID())
        .variantLabel("default")
        .build();
  }

  // ADR 0052: a short copy that a source stream outlasts falls back as every failed copy does.
  @ParameterizedTest
  @CsvSource({"AUTO, AUTO,", "ORIGINAL, AUTO, COPY_FAILED", "HIGH_720P, HIGH_720P, COPY_FAILED"})
  @DisplayName(
      "Should fall back to an encode when the copy runs short while a source stream still has media")
  void shouldFallBackToAnEncodeWhenTheCopyRunsShortWhileASourceStreamStillHasMedia(
      VideoQuality quality, VideoQuality expectedChoice, PlaybackFormatChange expectedChange) {
    var command = startCommand().options(qualityOptions(quality)).build();
    var initial = accepted(service.start(command));

    service.onCopiedVariantRanShort(ranShort(initial.currentFormatAttempt().registration()));

    var recovered = service.access(request(initial, command)).orElseThrow();
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.playbackChoice()).isEqualTo(expectedChoice);
    assertThat(recovered.formatChange()).isEqualTo(Optional.ofNullable(expectedChange));
    assertThat(recovered.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isFalse();
              assertThat(streams.getAllSessions()).containsExactly(ready.session());
            });
  }

  @Test
  @DisplayName("Should refuse playback creation when live authority is denied")
  void shouldRefusePlaybackCreationWhenLiveAuthorityIsDenied() {
    authority.deny();
    var start = startCommand().build();
    assertThatThrownBy(() -> service.start(start))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse playback creation as unavailable when no live authority decision is made")
  void shouldRefusePlaybackCreationAsUnavailableWhenNoLiveAuthorityDecisionIsMade() {
    authority.cannotDecide();
    var start = startCommand().build();

    assertThatThrownBy(() -> service.start(start))
        .isInstanceOf(AuthorizationUnavailableException.class);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse a caller when live authority is denied and no playback session is named")
  void shouldRefuseACallerWhenLiveAuthorityIsDeniedAndNoPlaybackSessionIsNamed() {
    var identity = startCommand().build().identity();
    authority.deny();

    assertThatThrownBy(() -> service.requirePlaybackAuthority(identity))
        .isInstanceOf(AuthenticationRequiredException.class);
  }

  @Test
  @DisplayName(
      "Should refuse a caller as unavailable when no decision is made and no playback session is named")
  void shouldRefuseACallerAsUnavailableWhenNoDecisionIsMadeAndNoPlaybackSessionIsNamed() {
    var identity = startCommand().build().identity();
    authority.cannotDecide();

    assertThatThrownBy(() -> service.requirePlaybackAuthority(identity))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  @Test
  @DisplayName(
      "Should refuse a caller without a selected profile when no playback session is named")
  void shouldRefuseACallerWithoutASelectedProfileWhenNoPlaybackSessionIsNamed() {
    var account = accountScopedBuilder().build();

    assertThatThrownBy(() -> service.requirePlaybackAuthority(account))
        .isInstanceOf(ProfileRequiredException.class);
  }

  @Test
  @DisplayName(
      "Should refuse playback status as unavailable when no live authority decision is made")
  void shouldRefusePlaybackStatusAsUnavailableWhenNoLiveAuthorityDecisionIsMade() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    authority.cannotDecide();
    var statusRequest = request(initial, command);

    assertThatThrownBy(() -> service.access(statusRequest))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  @Test
  @DisplayName(
      "Should accept a caller when live authority is allowed and no playback session exists")
  void shouldAcceptACallerWhenLiveAuthorityIsAllowedAndNoPlaybackSessionExists() {
    var identity = startCommand().build().identity();

    assertThatCode(() -> service.requirePlaybackAuthority(identity)).doesNotThrowAnyException();
  }

  @Test
  @DisplayName(
      "Should refuse the owner at the next change when the account is disabled and playback closes"
          + " after the registration check")
  void
      shouldRefuseTheOwnerAtTheNextChangeWhenTheAccountIsDisabledAndPlaybackClosesAfterTheRegistrationCheck() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var owner = request(initial, command);
    authority.afterNextAnswer(() -> disableTheAccountAndFailTheStreamOf(initial));

    var open = service.ownsOpenSession(owner);

    assertThat(open)
        .as("a closed answer ends the subscription before the change that refuses the owner")
        .isTrue();
    assertThatThrownBy(() -> service.observe(owner))
        .isInstanceOf(AuthenticationRequiredException.class);
  }

  @Test
  @DisplayName(
      "Should refuse the owner at the next change when the account is disabled and playback closes"
          + " after a delivery's permission check")
  void
      shouldRefuseTheOwnerAtTheNextChangeWhenTheAccountIsDisabledAndPlaybackClosesAfterADeliverysPermissionCheck() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var owner = request(initial, command);
    authority.afterNextAnswer(() -> disableTheAccountAndFailTheStreamOf(initial));

    var delivered = service.observe(owner);

    assertThat(delivered)
        .as("an empty delivery ends the subscription before the change that refuses the owner")
        .contains(initial);
    assertThatThrownBy(() -> service.observe(owner))
        .isInstanceOf(AuthenticationRequiredException.class);
  }

  @ParameterizedTest
  @MethodSource("subscriptionReads")
  @DisplayName(
      "Should require a selected Profile when a caller names an existing or missing playback"
          + " session")
  void shouldRequireASelectedProfileWhenACallerNamesAnExistingOrMissingPlaybackSession(
      BiConsumer<PlaybackSessionService, PlaybackSessionRequest> read) {
    var initial = accepted(service.start(startCommand().build()));
    var withoutProfile = accountScopedBuilder().build();
    var existing =
        PlaybackSessionRequest.builder()
            .playbackSessionId(initial.playbackSessionId())
            .identity(withoutProfile)
            .build();
    var missing =
        PlaybackSessionRequest.builder()
            .playbackSessionId(UUID.randomUUID())
            .identity(withoutProfile)
            .build();

    assertThatThrownBy(() -> read.accept(service, existing))
        .isInstanceOf(ProfileRequiredException.class);
    assertThatThrownBy(() -> read.accept(service, missing))
        .isInstanceOf(ProfileRequiredException.class);
  }

  static Stream<Named<BiConsumer<PlaybackSessionService, PlaybackSessionRequest>>>
      subscriptionReads() {
    return Stream.of(
        Named.of("the registration check", PlaybackSessionService::ownsOpenSession),
        Named.of("a delivery", PlaybackSessionService::observe));
  }

  // Losing authority closes the playback session at the stream session's failure.
  private void disableTheAccountAndFailTheStreamOf(PlaybackSessionSnapshot playback) {
    authority.deny();
    service.onTerminalTranscodeFailure(
        terminalFailure(
            playback.currentFormatAttempt().registration(),
            TranscodeFailure.INVALID_SPECIFICATION));
    assertThat(service.held(playback.playbackSessionId()))
        .as("the stream session's failure closed the playback session")
        .isEmpty();
  }

  @Test
  @DisplayName("Should refuse pending status and reports when live authority is revoked")
  void shouldRefusePendingStatusAndReportsWhenLiveAuthorityIsRevoked() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(work::add)
            .maximumFormatAttempts(2)
            .clock(clock)
            .build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    var pending = playback.reportFormatFailure(report(initial, command).build()).orElseThrow();
    authority.deny();
    var pendingRequest = request(initial, command);
    var pendingReport = report(pending, command).build();
    assertThatThrownBy(() -> playback.access(pendingRequest))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThatThrownBy(() -> playback.reportFormatFailure(pendingReport))
        .isInstanceOf(AuthenticationRequiredException.class);
    drain(work);
    assertThat(playback.access(request(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"authSessionId", "accountId", "householdId"})
  @DisplayName("Should refuse another authority when its profile matches the playback owner")
  void shouldRefuseAnotherAuthorityWhenItsProfileMatchesThePlaybackOwner(String changedField) {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var owner = command.identity().playbackAuthority();
    var foreignAuthority =
        defaultPlaybackAuthorityBuilder()
            .authSessionId(owner.authSessionId())
            .accountId(owner.accountId())
            .householdId(owner.householdId())
            .profileId(owner.profileId());
    var foreign =
        identityFor(
            switch (changedField) {
              case "authSessionId" -> foreignAuthority.authSessionId(UUID.randomUUID()).build();
              case "accountId" -> foreignAuthority.accountId(UUID.randomUUID()).build();
              case "householdId" -> foreignAuthority.householdId(UUID.randomUUID()).build();
              default -> throw new IllegalArgumentException(changedField);
            });
    var foreignRequest =
        PlaybackSessionRequest.builder()
            .playbackSessionId(initial.playbackSessionId())
            .identity(foreign)
            .build();
    var foreignReport = report(initial, command).identity(foreign).build();
    assertThat(service.access(foreignRequest)).isEmpty();
    assertThat(service.reportFormatFailure(foreignReport)).isEmpty();
    service.close(foreignRequest);

    assertThat(service.access(request(initial, command))).contains(initial);
    assertThat(streams.getActiveSessionCount()).isEqualTo(1);
  }

  @ParameterizedTest
  @CsvSource({"stream,false", "media,true", "media,false", "shutdown,true", "shutdown,false"})
  @DisplayName("Should discard late creation when its logical playback closes during startup")
  void shouldDiscardLateCreationWhenItsLogicalPlaybackClosesDuringStartup(
      String closing, boolean beforeRegistration) {
    Consumer<CreateStreamSessionCommand> close =
        command -> {
          switch (closing) {
            case "stream" ->
                endBySweep(
                    streams,
                    service,
                    defaultSessionBuilder().registration(command.registration()).build());
            case "media" -> service.closeMediaFiles(Set.of(command.mediaFileId()));
            case "shutdown" -> service.closeAll();
            default -> throw new AssertionError(closing);
          }
        };
    if (beforeRegistration) {
      streams.beforeNextCreation = close;
    } else {
      streams.duringNextCreation = close;
    }

    var start = startCommand().build();
    assertThatThrownBy(() -> service.start(start))
        .isInstanceOf(PlaybackSessionClosedException.class);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should keep the current replacement when cleanup names its retired child")
  void shouldKeepTheCurrentReplacementWhenCleanupNamesItsRetiredChild() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(work::add)
            .maximumFormatAttempts(2)
            .clock(clock)
            .build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    var pending = playback.reportFormatFailure(report(initial, command).build()).orElseThrow();
    endBySweep(streams, playback, readySession(initial));
    assertThat(playback.access(request(initial, command))).contains(pending);
    playback.close(request(initial, command));
    drain(work);
    assertThat(playback.access(request(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should settle a terminal failure when replacement scheduling is rejected")
  void shouldSettleATerminalFailureWhenReplacementSchedulingIsRejected() {
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(_ -> {
              throw new RejectedExecutionException();
            })
            .maximumFormatAttempts(2)
            .clock(clock)
            .build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    var result = playback.reportFormatFailure(report(initial, command).build()).orElseThrow();
    assertThat(result.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason()).isEqualTo(new PlaybackSessionFailure.StartupFailed()));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should discard a dispatched child when initial creation throws")
  void shouldDiscardADispatchedChildWhenInitialCreationThrows() {
    streams.duringNextCreation =
        _ -> {
          throw new IllegalStateException("fixture failure");
        };
    var start = startCommand().build();
    assertThatThrownBy(() -> service.start(start)).isInstanceOf(IllegalStateException.class);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should settle a terminal failure when replacement creation throws after dispatch")
  void shouldSettleATerminalFailureWhenReplacementCreationThrowsAfterDispatch() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.duringNextCreation =
        _ -> {
          throw new IllegalStateException("fixture failure");
        };
    var result = service.reportFormatFailure(report(initial, command).build()).orElseThrow();
    assertThat(result.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            failed ->
                assertThat(failed.reason()).isEqualTo(new PlaybackSessionFailure.StartupFailed()));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should expire a terminal playback when it has no child stream")
  void shouldExpireATerminalPlaybackWhenItHasNoChildStream() {
    streams.copiesTheSource = false;
    var command = startCommand().options(qualityOptions(VideoQuality.HIGH_720P)).build();
    var initial = accepted(service.start(command));
    service.reportFormatFailure(report(initial, command).build());
    clock.advance(Duration.ofHours(25));
    service.reapExpired(clock.instant(), RETENTION);
    assertThat(service.access(request(initial, command))).isEmpty();
  }

  @Test
  @DisplayName("Should reject new playback when shutdown has closed registration")
  void shouldRejectNewPlaybackWhenShutdownHasClosedRegistration() {
    service.closeAll();
    var start = startCommand().build();
    assertThatThrownBy(() -> service.start(start))
        .isInstanceOf(PlaybackSessionClosedException.class);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should interrupt a format attempt that still starts when the service closes")
  void shouldInterruptAFormatAttemptThatStillStartsWhenTheServiceCloses() throws Exception {
    var starting = new CountDownLatch(1);
    var interrupted = new CountDownLatch(1);
    var playback =
        playbackWithAFormatAttemptStarting(() -> waitUntilInterrupted(starting, interrupted));
    assertThat(starting.await(5, TimeUnit.SECONDS)).isTrue();

    BoundedTask.runWithin(Duration.ofSeconds(5), playback::close);

    assertThat(interrupted.getCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should return from the close while a format attempt still starts when the start ignores its"
          + " interrupt")
  void shouldReturnFromTheCloseWhileAFormatAttemptStillStartsWhenTheStartIgnoresItsInterrupt()
      throws Exception {
    var start = new StartThatIgnoresItsInterrupt();
    var playback = playbackWithAFormatAttemptStarting(start::run);
    start.awaitStarting();

    try {
      BoundedTask.runWithin(Duration.ofSeconds(5), playback::close);

      assertThat(start.ended.getCount()).as("The close did not wait for the start").isOne();
    } finally {
      start.release();
    }
  }

  @Test
  @DisplayName(
      "Should keep the closing thread's interrupt when that thread is interrupted while a format"
          + " attempt still starts")
  void shouldKeepTheClosingThreadsInterruptWhenItIsInterruptedWhileAFormatAttemptStillStarts()
      throws Exception {
    var start = new StartThatIgnoresItsInterrupt();
    var playback = playbackWithAFormatAttemptStarting(start::run);
    start.awaitStarting();

    try (var closing =
        BoundedTask.start(() -> {
          Thread.currentThread().interrupt();
          playback.close();
          return Thread.currentThread().isInterrupted();
        })) {
      assertThat(closing.await(Duration.ofSeconds(5))).as("The close keeps the interrupt").isTrue();
    } finally {
      start.release();
    }
  }

  // Starts a playback whose format then fails, so a replacement format attempt starts in the
  // service's own executor and runs {@code start} before it creates its stream.
  private PlaybackSessionService playbackWithAFormatAttemptStarting(Runnable start) {
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .maximumFormatAttempts(2)
            .clock(clock)
            .build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    streams.beforeNextCreation = _ -> start.run();
    playback.reportFormatFailure(report(initial, command).build()).orElseThrow();
    return playback;
  }

  // A format attempt's start that waits for its probe or its worker, which only its interrupt ends.
  private static void waitUntilInterrupted(CountDownLatch starting, CountDownLatch interrupted) {
    starting.countDown();
    try {
      new CountDownLatch(1).await();
    } catch (InterruptedException _) {
      interrupted.countDown();
      Thread.currentThread().interrupt();
    }
  }

  /** A format attempt's start that waits through any interrupt until the test releases it. */
  private static final class StartThatIgnoresItsInterrupt {

    private final CountDownLatch starting = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final CountDownLatch ended = new CountDownLatch(1);

    void run() {
      starting.countDown();
      Uninterruptibles.awaitUninterruptibly(released);
      ended.countDown();
    }

    void awaitStarting() throws InterruptedException {
      assertThat(starting.await(5, TimeUnit.SECONDS)).isTrue();
    }

    void release() {
      released.countDown();
    }
  }

  @Test
  @DisplayName(
      "Should replay the initial capability declaration when a replacement format attempt starts")
  void shouldReplayTheInitialCapabilityDeclarationWhenAReplacementFormatAttemptStarts() {
    var declaration =
        defaultDeclarationBuilder()
            .video(List.of(h264EntryBuilder().build(), hevcEntryBuilder().build()))
            .build();
    var command = startCommand().capabilityDeclaration(declaration).build();
    var initial = accepted(service.start(command));

    service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(streams.createdCommands)
        .extracting(CreateStreamSessionCommand::capabilityDeclaration)
        .containsExactly(declaration, declaration);
  }

  @Test
  @DisplayName(
      "Should replay the network route that the client attests when a replacement format attempt"
          + " starts")
  void shouldReplayTheAttestedNetworkRouteWhenAReplacementFormatAttemptStarts() {
    var command = startCommand().networkRoute(NetworkRoute.LOCAL_NETWORK).build();
    var initial = accepted(service.start(command));

    service.reportFormatFailure(report(initial, command).build()).orElseThrow();

    assertThat(streams.createdCommands)
        .extracting(CreateStreamSessionCommand::networkRoute)
        .containsExactly(NetworkRoute.LOCAL_NETWORK, NetworkRoute.LOCAL_NETWORK);
  }

  @Test
  @DisplayName("Should close owned streams when queued recovery cannot check authority")
  void shouldCloseOwnedStreamsWhenQueuedRecoveryCannotCheckAuthority() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(work::add)
            .maximumFormatAttempts(2)
            .clock(clock)
            .build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    playback.reportFormatFailure(report(initial, command).build());
    authority.failWith(new IllegalStateException("Authority unavailable"));

    drain(work);

    assertThat(streams.getAllSessions()).isEmpty();
    assertThat(playback.access(request(initial, command))).isEmpty();
  }

  @Test
  @DisplayName(
      "Should preserve the creation rejection when initial playback has no eligible format")
  void shouldPreserveTheCreationRejectionWhenInitialPlaybackHasNoEligibleFormat() {
    streams.rejection = new CreateStreamSessionRejection.NoEligibleVideoFormat();
    var command = startCommand().build();
    assertThat(service.start(command)).isEqualTo(Outcome.rejected(streams.rejection));
    assertThat(streams.getAllSessions()).isEmpty();
    service.closeAll();
  }

  @Test
  @DisplayName("Should retain the typed rejection when replacement has no eligible format")
  void shouldRetainTheTypedRejectionWhenReplacementHasNoEligibleFormat() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.rejection = new CreateStreamSessionRejection.NoEligibleVideoFormat();
    var failed = service.reportFormatFailure(report(initial, command).build()).orElseThrow();
    assertThat(failed.formatAttemptCount()).isEqualTo(2);
    assertThat(failed.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            attempt ->
                assertThat(attempt.reason())
                    .isEqualTo(new PlaybackSessionFailure.CreationRejected(streams.rejection)));
    assertThat(service.reportFormatFailure(report(failed, command).build())).contains(failed);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // A subscriber reads the playback session at each announced change.
  @Test
  @DisplayName(
      "Should let a subscriber read the refusal last when the server refuses the next format"
          + " attempt")
  void shouldLetASubscriberReadTheRefusalLastWhenTheServerRefusesTheNextFormatAttempt() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.rejection = new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
    var readAtEachChange = new ArrayList<PlaybackFormatAttempt>();
    events.whilePublishing(_ ->
        service
            .observe(request(initial, command))
            .map(PlaybackSessionSnapshot::currentFormatAttempt)
            .ifPresent(readAtEachChange::add));

    service.reportFormatFailure(report(initial, command).build());

    var refused = streams.createdCommands.getLast().registration();
    assertThat(readAtEachChange)
        .containsExactly(
            new PlaybackFormatAttempt.Pending(refused),
            new PlaybackFormatAttempt.Failed(
                refused, new PlaybackSessionFailure.CreationRejected(streams.rejection)));
  }

  @Test
  @DisplayName("Should stop a refused format attempt once when a listener of its refusal throws")
  void shouldStopARefusedFormatAttemptOnceWhenAListenerOfItsRefusalThrows() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    refuseTheNextFormatAttemptTo(() -> {
      throw new IllegalStateException("The subscriptions are unavailable");
    });

    service.reportFormatFailure(report(initial, command).build());

    var refused = streams.createdCommands.getLast().registration();
    assertThat(streams.stopped)
        .containsExactly(initial.currentFormatAttempt().registration(), refused);
  }

  @Test
  @DisplayName(
      "Should keep a listener's failure when the stop of the refused format attempt fails too")
  void shouldKeepAListenersFailureWhenTheStopOfTheRefusedFormatAttemptFailsToo() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var listenerFailure = new IllegalStateException("The subscriptions are unavailable");
    var stopFailure = new IllegalStateException("The stop failed");
    refuseTheNextFormatAttemptTo(() -> {
      streams.endFailure = stopFailure;
      throw listenerFailure;
    });

    service.reportFormatFailure(report(initial, command).build());

    assertThat(listenerFailure.getSuppressed()).containsExactly(stopFailure);
  }

  @Test
  @DisplayName("Should stop nothing more when a listener of a refusal throws an Error")
  void shouldStopNothingMoreWhenAListenerOfARefusalThrowsAnError() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var failure = new StackOverflowError("A listener of the refusal recurses");
    refuseTheNextFormatAttemptTo(() -> {
      throw failure;
    });
    var report = report(initial, command).build();

    assertThatThrownBy(() -> service.reportFormatFailure(report)).isSameAs(failure);

    assertThat(streams.stopped).containsExactly(initial.currentFormatAttempt().registration());
  }

  private void refuseTheNextFormatAttemptTo(Runnable listener) {
    streams.nextRejections.add(new CreateStreamSessionRejection.TranscodeCapacityUnavailable());
    streams.beforeNextCreation = _ -> events.whilePublishing(_ -> listener.run());
  }

  @Test
  @DisplayName(
      "Should keep playback failed when the stream session whose failure ended it cannot be"
          + " stopped")
  void shouldKeepPlaybackFailedWhenTheStreamSessionWhoseFailureEndedItCannotBeStopped() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var failing = initial.currentFormatAttempt().registration();
    streams.failEnd = true;

    service.onTerminalTranscodeFailure(
        terminalFailure(failing, TranscodeFailure.INVALID_SPECIFICATION));

    assertThat(service.access(request(initial, command)))
        .map(PlaybackSessionSnapshot::currentFormatAttempt)
        .contains(
            new PlaybackFormatAttempt.Failed(
                failing, new PlaybackSessionFailure.InvalidSpecification()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName("Should discard a late replacement when its playback closes during creation")
  void shouldDiscardALateReplacementWhenItsPlaybackClosesDuringCreation(
      boolean beforeRegistration) {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    Consumer<CreateStreamSessionCommand> close = _ -> service.close(request(initial, command));
    if (beforeRegistration) {
      streams.beforeNextCreation = close;
    }

    if (!beforeRegistration) {
      streams.duringNextCreation = close;
    }

    assertThat(service.reportFormatFailure(report(initial, command).build())).isEmpty();
    assertThat(service.access(request(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should expire a pending reservation when no replacement has started")
  void shouldExpireAPendingReservationWhenNoReplacementHasStarted() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(work::add)
            .maximumFormatAttempts(2)
            .clock(clock)
            .build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    playback.reportFormatFailure(report(initial, command).build());
    clock.advance(Duration.ofHours(25));
    playback.reapExpired(clock.instant(), RETENTION);
    drain(work);
    assertThat(playback.access(request(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  // Nothing plays while a recovery starts, so the retention counts from the failure.
  @Test
  @DisplayName(
      "Should keep the playback session open when a recovery starts after the client only streamed"
          + " for longer than the retention")
  void
      shouldKeepThePlaybackSessionOpenWhenARecoveryStartsAfterTheClientOnlyStreamedForLongerThanRetained() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback = serviceRunning(work::add).maximumFormatAttempts(2).build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    clock.advance(Duration.ofHours(25));
    readySession(initial).setLastAccessedAt(clock.instant());
    playback.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            initial.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));

    playback.reapExpired(clock.instant(), RETENTION);
    drain(work);

    assertThat(playback.access(request(initial, command)))
        .hasValueSatisfying(recovered -> assertThat(recovered.formatAttemptCount()).isEqualTo(2));
  }

  // The client reads why playback ended with its next request, so the retention counts from the
  // failure.
  @Test
  @DisplayName(
      "Should keep why playback ended when it fails after the client only streamed for longer than"
          + " the retention")
  void shouldKeepWhyPlaybackEndedWhenItFailsAfterTheClientOnlyStreamedForLongerThanRetained() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var registration = initial.currentFormatAttempt().registration();
    clock.advance(Duration.ofHours(25));
    readySession(initial).setLastAccessedAt(clock.instant());
    service.onTerminalTranscodeFailure(
        terminalFailure(registration, TranscodeFailure.INVALID_SPECIFICATION));

    service.reapExpired(clock.instant(), RETENTION);

    assertThat(service.access(request(initial, command)))
        .hasValueSatisfying(failed ->
            assertThat(failed.currentFormatAttempt())
                .isEqualTo(
                    new PlaybackFormatAttempt.Failed(
                        registration, new PlaybackSessionFailure.InvalidSpecification())));
  }

  @Test
  @DisplayName("Should expire idle playback when only a subscription observes its state")
  void shouldExpireIdlePlaybackWhenOnlyASubscriptionObservesItsState() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var owner = request(initial, command);
    streams.getAllSessions().iterator().next().setLastAccessedAt(clock.instant());

    clock.advance(Duration.ofHours(23));
    assertThat(service.observe(owner)).contains(initial);
    clock.advance(Duration.ofHours(2));
    service.reapExpired(clock.instant(), RETENTION);

    assertThat(service.observe(owner)).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should retain active playback when its child was accessed after logical status")
  void shouldRetainActivePlaybackWhenItsChildWasAccessedAfterLogicalStatus() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var child = streams.getAllSessions().iterator().next();
    clock.advance(Duration.ofHours(23));
    child.setLastAccessedAt(clock.instant());
    clock.advance(Duration.ofHours(2));
    service.reapExpired(clock.instant(), RETENTION);
    assertThat(service.access(request(initial, command))).contains(initial);
    clock.advance(Duration.ofHours(25));
    service.reapExpired(clock.instant(), RETENTION);
    assertThat(service.access(request(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should remove all ownership when one child cleanup fails during shutdown")
  void shouldRemoveAllOwnershipWhenOneChildCleanupFailsDuringShutdown() {
    var command = startCommand().build();
    var first = accepted(service.start(command));
    var second = accepted(service.start(underANewPlaybackSessionId(command)));
    streams.failEnd = true;
    assertThatThrownBy(service::closeAll)
        .isInstanceOf(IllegalStateException.class)
        .satisfies(failure -> assertThat(failure.getSuppressed()).hasSize(1));
    assertThat(service.access(request(first, command))).isEmpty();
    assertThat(service.access(request(second, command))).isEmpty();
    assertThat(service.holds(first.playbackSessionId())).isFalse();
    assertThat(service.holds(second.playbackSessionId())).isFalse();
    assertThat(streams.getAllSessions()).isEmpty();
    service.closeAll();
  }

  @Test
  @DisplayName("Should preserve startup failure when cleanup also fails")
  void shouldPreserveStartupFailureWhenCleanupAlsoFails() {
    var failure = new IllegalArgumentException("Startup failed");
    streams.duringNextCreation =
        _ -> {
          throw failure;
        };
    streams.failEnd = true;
    var start = startCommand().build();
    assertThatThrownBy(() -> service.start(start))
        .isSameAs(failure)
        .satisfies(result -> assertThat(result.getSuppressed()).hasSize(1));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should settle a replacement when retirement cleanup fails")
  void shouldSettleAReplacementWhenRetirementCleanupFails() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.failEnd = true;
    var failed = service.reportFormatFailure(report(initial, command).build()).orElseThrow();
    assertThat(failed.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Failed.class,
            attempt ->
                assertThat(attempt.reason()).isEqualTo(new PlaybackSessionFailure.StartupFailed()));
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should ignore stale reports when logical playback is already closed")
  void shouldIgnoreStaleReportsWhenLogicalPlaybackIsAlreadyClosed() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    service.close(request(initial, command));
    service.close(request(initial, command));
    endBySweep(streams, service, readySession(initial));
    service.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            initial.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));
    assertThat(service.reportFormatFailure(report(initial, command).build())).isEmpty();
    assertThat(service.access(request(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should recover with defaults when the client omits quality and codec lists")
  void shouldRecoverWithDefaultsWhenTheClientOmitsQualityAndCodecLists() {
    var command = startCommand().options(StreamingOptions.builder().build()).build();
    var initial = accepted(service.start(command));
    assertThat(
            service
                .reportFormatFailure(report(initial, command).build())
                .orElseThrow()
                .formatAttemptCount())
        .isEqualTo(2);
  }

  @Test
  @DisplayName("Should require a selected profile when starting or accessing logical playback")
  void shouldRequireASelectedProfileWhenStartingOrAccessingLogicalPlayback() {
    var account = accountScopedBuilder().build();
    var withoutProfile = startCommand().identity(account).build();
    assertThatThrownBy(() -> service.start(withoutProfile))
        .isInstanceOf(AuthenticationRequiredException.class);
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    var accountRequest =
        PlaybackSessionRequest.builder()
            .playbackSessionId(initial.playbackSessionId())
            .identity(account)
            .build();
    assertThatThrownBy(() -> service.access(accountRequest))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(service.access(request(initial, command))).contains(initial);
  }

  @Test
  @DisplayName("Should reject an absent creation command before registering logical playback")
  void shouldRejectAnAbsentCreationCommandBeforeRegisteringLogicalPlayback() {
    assertThatThrownBy(() -> service.start(null)).isInstanceOf(NullPointerException.class);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("authorityRefusals")
  @DisplayName("Should close logical playback when a worker mismatch cannot pass live authority")
  void shouldCloseLogicalPlaybackWhenAWorkerMismatchCannotPassLiveAuthority(
      Consumer<FakePlaybackAuthorityGate> refusal) {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    refusal.accept(authority);

    service.onVideoCopyOutputMismatch(
        new VideoCopyOutputMismatchEvent(
            initial.currentFormatAttempt().registration(), UUID.randomUUID(), "default"));
    authority.allow();
    assertThat(service.access(request(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  static Stream<Named<Consumer<FakePlaybackAuthorityGate>>> authorityRefusals() {
    return Stream.of(
        Named.of("a denial", FakePlaybackAuthorityGate::deny),
        Named.of("no decision", FakePlaybackAuthorityGate::cannotDecide),
        Named.of(
            "a thrown failure",
            gate -> gate.failWith(new IllegalStateException("Authority unavailable"))));
  }

  @Test
  @DisplayName("Should discard a failure claim when playback closes during its authority check")
  void shouldDiscardAFailureClaimWhenPlaybackClosesDuringItsAuthorityCheck() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    authority.onNextCheck(() -> endBySweep(streams, service, readySession(initial)));
    assertThat(service.reportFormatFailure(report(initial, command).build())).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should discard reserved creation when playback closes while its old child retires")
  void shouldDiscardReservedCreationWhenPlaybackClosesWhileItsOldChildRetires() {
    var command = startCommand().build();
    var initial = accepted(service.start(command));
    streams.afterNextEnd = () -> service.close(request(initial, command));
    assertThat(service.reportFormatFailure(report(initial, command).build())).isEmpty();
    assertThat(streams.createdCommands).hasSize(1);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should preserve the original failure when creation and cleanup throw the same object")
  void shouldPreserveTheOriginalFailureWhenCreationAndCleanupThrowTheSameObject() {
    var failure = new IllegalStateException("Shared failure");
    streams.duringNextCreation =
        _ -> {
          throw failure;
        };
    streams.endFailure = failure;
    var start = startCommand().build();
    assertThatThrownBy(() -> service.start(start))
        .isSameAs(failure)
        .satisfies(result -> assertThat(result.getSuppressed()).isEmpty());
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should return the new pending reservation when initial copy fails before creation returns")
  void shouldReturnTheNewPendingReservationWhenInitialCopyFailsBeforeCreationReturns() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    streams.fixedMediaEnd = Optional.of(Duration.ofSeconds(13));
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(work::add)
            .maximumFormatAttempts(2)
            .clock(clock)
            .build();
    streams.duringNextCreation =
        child -> {
          streams.fixedMediaEnd = Optional.of(Duration.ofSeconds(12));
          playback.onVideoCopyOutputMismatch(
              new VideoCopyOutputMismatchEvent(child.registration(), UUID.randomUUID(), "default"));
        };
    var command = startCommand().build();
    var pending = accepted(playback.start(command));
    assertThat(pending.formatAttemptCount()).isEqualTo(2);
    assertThat(pending.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(streams.getAllSessions()).isEmpty();
    drain(work);
    assertThat(playback.access(request(pending, command)).orElseThrow().currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> assertThat(ready.session().getMediaEnd()).isEqualTo(Duration.ofSeconds(13)));
    assertThat(streams.getActiveSessionCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should abandon the logical owner when its unpublished initial child has been replaced")
  void shouldAbandonTheLogicalOwnerWhenItsUnpublishedInitialChildHasBeenReplaced() {
    var work = new ConcurrentLinkedQueue<Runnable>();
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .executor(work::add)
            .maximumFormatAttempts(2)
            .clock(clock)
            .build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    var started = initial.currentFormatAttempt().registration();
    playback.reportFormatFailure(report(initial, command).build());
    authority.deny();

    playback.rollbackUnpublishedStart(initial.playbackSessionId(), started);

    assertThat(playback.access(request(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
    drain(work);
    playback.rollbackUnpublishedStart(initial.playbackSessionId(), started);
    assertThat(streams.getAllSessions()).isEmpty();
  }

  @Test
  @DisplayName("Should finish asynchronous replacement and cleanup when its owned executor closes")
  void shouldFinishAsynchronousReplacementAndCleanupWhenItsOwnedExecutorCloses() {
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streams)
            .authorityGate(authority)
            .maximumFormatAttempts(2)
            .clock(clock)
            .build();
    var command = startCommand().build();
    var initial = accepted(playback.start(command));
    try (playback) {
      playback.reportFormatFailure(report(initial, command).build());
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> {
            var current = playback.access(request(initial, command)).orElseThrow();
            assertThat(current.formatAttemptCount()).isEqualTo(2);
            assertThat(current.currentFormatAttempt())
                .isInstanceOf(PlaybackFormatAttempt.Ready.class);
            assertThat(streams.getActiveSessionCount()).isEqualTo(1);
          });
    }

    assertThat(playback.access(request(initial, command))).isEmpty();
    assertThat(streams.getAllSessions()).isEmpty();
  }

  private static void drain(ConcurrentLinkedQueue<Runnable> work) {
    for (var next = work.poll(); next != null; next = work.poll()) {
      next.run();
    }
  }

  private PlaybackSessionRequest request(
      PlaybackSessionSnapshot snapshot, StartPlaybackSessionCommand command) {
    return PlaybackSessionRequest.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .identity(command.identity())
        .build();
  }

  private static StreamSession readySession(PlaybackSessionSnapshot snapshot) {
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }

  private ReportPlaybackFormatFailureCommand.ReportPlaybackFormatFailureCommandBuilder report(
      PlaybackSessionSnapshot snapshot, StartPlaybackSessionCommand command) {
    return ReportPlaybackFormatFailureCommand.builder()
        .playbackSessionId(snapshot.playbackSessionId())
        .streamSessionId(snapshot.currentFormatAttempt().streamSessionId())
        .identity(command.identity())
        .reason(PlaybackFormatFailure.DECODE_ERROR);
  }

  private static void assertThatOriginalPlaysAnEncodeInAutoAfterItsCopyFailed(
      PlaybackSessionSnapshot snapshot) {
    assertThat(snapshot.requestedChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(snapshot.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(snapshot.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(snapshot.formatAttemptCount()).isEqualTo(2);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isFalse();
              assertThat(ready.session().getOptions().quality()).isEqualTo(VideoQuality.AUTO);
            });
  }

  private static void assertThatTheFixedQualityPlaysAnEncodeAfterItsCopyFailed(
      PlaybackSessionSnapshot snapshot, VideoQuality quality) {
    assertThat(snapshot.requestedChoice()).isEqualTo(quality);
    assertThat(snapshot.playbackChoice()).isEqualTo(quality);
    assertThat(snapshot.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(snapshot.formatAttemptCount()).isEqualTo(2);
    assertThat(snapshot.currentFormatAttempt())
        .isInstanceOfSatisfying(
            PlaybackFormatAttempt.Ready.class,
            ready -> {
              assertThat(ready.session().getTranscodeDecision().transcodeMode().copiesVideo())
                  .isFalse();
              assertThat(ready.session().getOptions().quality()).isEqualTo(quality);
            });
  }

  private PlaybackSessionService.PlaybackSessionServiceBuilder serviceRunning(Executor executor) {
    return PlaybackSessionService.builder()
        .eventPublisher(_ -> {})
        .streamingService(streams)
        .authorityGate(authority)
        .executor(executor)
        .clock(clock);
  }

  private static StreamingOptions qualityOptions(VideoQuality quality) {
    return StreamingOptions.builder().quality(quality).build();
  }

  private StartPlaybackSessionCommand.StartPlaybackSessionCommandBuilder startCommand() {
    return StartPlaybackSessionCommand.builder()
        .networkRoute(NetworkRoute.INTERNET)
        .playbackSessionId(UUID.randomUUID())
        .mediaFileId(UUID.randomUUID())
        .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
        .options(StreamingOptions.builder().quality(VideoQuality.AUTO).build())
        .capabilityDeclaration(declarationBuilderFor(H264, HEVC).build());
  }

  private static <R> PlaybackSessionSnapshot accepted(Outcome<PlaybackSessionSnapshot, R> outcome) {
    return outcome.fold(
        result -> result,
        rejections -> {
          throw new AssertionError(rejections);
        });
  }

  private static final QualityVariant ENCODED_720P =
      defaultVariantBuilder()
          .width(1280)
          .height(720)
          .videoBitrate(3_000_000L)
          .label("720p")
          .build();

  private static class ChildStreams implements StreamingService {
    private final ConcurrentHashMap<UUID, StreamSession> sessions = new ConcurrentHashMap<>();
    private final List<CreateStreamSessionCommand> createdCommands = new CopyOnWriteArrayList<>();
    private final List<StreamSessionRegistration> stopped = new CopyOnWriteArrayList<>();
    private Consumer<CreateStreamSessionCommand> duringNextCreation;
    private Consumer<CreateStreamSessionCommand> beforeNextCreation;
    private CreateStreamSessionRejection rejection;
    // Each refuses one creation, in order, before the standing rejection applies.
    private final Queue<CreateStreamSessionRejection> nextRejections =
        new ConcurrentLinkedQueue<>();
    private boolean failEnd;
    private Runnable afterNextEnd;
    private RuntimeException endFailure;
    // Whether a capability entry accepts a copy of the source, as the transcode decision finds.
    private boolean copiesTheSource = true;
    private boolean copiesTheAudioBesideAnEncode;
    private String encodedCodecFamily = "h264";
    private EncodeFormat encodeFormat = EncodeFormat.SDR_8_BIT;
    // Whether the declaration covers the source for direct play, as the transcode decision finds.
    private boolean coversTheSourceForDirectPlay;
    private List<DecisionReason> copyReasons = List.of();
    private List<DecisionReason> encodeReasons = List.of();
    private MediaProbe sourceProbe = defaultProbeBuilder().build();
    private Optional<Duration> fixedMediaEnd = Optional.empty();
    // The Dolby Vision that a copy keeps when the format attempt may keep it, as the transcode
    // decision finds for a client that declares the profile.
    private Optional<DolbyVisionProfile> copiedDolbyVision = Optional.empty();
    private SessionAudioDelivery audioDelivery = new SessionAudioDelivery.Multiplexed();

    @Override
    public Outcome<StreamSession, CreateStreamSessionRejection> createSession(
        CreateStreamSessionCommand command) {
      createdCommands.add(command);
      if (beforeNextCreation != null) {
        var callback = beforeNextCreation;
        beforeNextCreation = null;
        callback.accept(command);
      }

      var refusal = Optional.ofNullable(nextRejections.poll()).orElse(rejection);
      if (refusal != null) {
        return Outcome.rejected(refusal);
      }

      var session =
          sessionFor(command)
              .registration(command.registration())
              .playbackSessionId(command.playbackSessionId())
              .mediaFileId(command.mediaFileId())
              .authority(command.identity().playbackAuthority())
              .options(command.options())
              .mediaProbe(sourceProbe)
              .fixedMediaEnd(
                  Stream.concat(
                          command.fixedMediaEnd().or(() -> fixedMediaEnd).stream(),
                          command.foundMediaEnd().stream())
                      .min(Comparator.naturalOrder()))
              .startPosition(command.startPosition().orElse(null))
              .build();
      sessions.put(session.getStreamSessionId(), session);
      if (duringNextCreation != null) {
        var callback = duringNextCreation;
        duringNextCreation = null;
        callback.accept(command);
      }

      return Outcome.accepted(session);
    }

    // A direct-play stream session carries no transcode decision, because nothing transcodes.
    private StreamSession.StreamSessionBuilder sessionFor(CreateStreamSessionCommand command) {
      var constraint = command.videoFormatConstraint();
      if (coversTheSourceForDirectPlay
          && constraint == VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE) {
        return directPlaySessionBuilder()
            .transcodeDecision(null)
            .directPlayAudioTrackPosition(sourceProbe.sessionAudioTrackPosition());
      }

      if (constraint == VideoFormatConstraint.ENCODE_ONLY || !copiesTheSource) {
        return defaultSessionBuilder()
            .transcodeDecision(
                encodedVideo().reasons(encodeReasons).audioDelivery(audioDelivery).build())
            .variants(List.of(ENCODED_720P));
      }

      if (constraint == VideoFormatConstraint.COPY_WITH_DOLBY_VISION_STRIPPED_OR_ENCODE) {
        return defaultSessionBuilder()
            .transcodeDecision(
                remuxDecisionBuilder()
                    .videoBitstreamRewrites(List.of(BitstreamRewrite.STRIP_DOLBY_VISION))
                    .reasons(copyReasons)
                    .audioDelivery(audioDelivery)
                    .build())
            .variants(List.of());
      }

      var copy =
          copiedDolbyVision
              .map(ChildStreams::keepingDolbyVision)
              .orElseGet(StreamSessionFixture::remuxDecisionBuilder);
      return defaultSessionBuilder()
          .transcodeDecision(copy.reasons(copyReasons).audioDelivery(audioDelivery).build())
          .variants(List.of());
    }

    private TranscodeDecision.TranscodeDecisionBuilder encodedVideo() {
      var encode =
          fullTranscodeDecision(encodedCodecFamily).toBuilder().videoEncodeFormat(encodeFormat);
      if (!copiesTheAudioBesideAnEncode) {
        return encode;
      }

      return encode
          .transcodeMode(TranscodeMode.VIDEO_TRANSCODE)
          .audioDecision(remuxDecisionBuilder().build().audioDecision());
    }

    // A copy that keeps Dolby Vision copies a source that carries it, on the profile's base.
    private static TranscodeDecision.TranscodeDecisionBuilder keepingDolbyVision(
        DolbyVisionProfile profile) {
      var range =
          new VideoDynamicRange(
              profile.compatibleBase(),
              Presence.ABSENT,
              new DolbyVision.Present(Optional.empty(), Presence.PRESENT));
      var facts =
          VideoPlaybackFactsFixture.sdrH264FactsBuilder()
              .streamIndex(0)
              .frameRateRule(VideoPlaybackFactsFixture.declaredRateRule(new Fraction(24, 1)))
              .dynamicRange(range)
              .build();
      return remuxDecisionBuilder()
          .videoSource(Optional.of(facts))
          .videoDolbyVisionOutput(Optional.of(new DolbyVisionOutput(profile, 6)));
    }

    @Override
    public StreamSessionAccess accessSession(PlaybackRequest request) {
      var session = sessions.get(request.streamSessionId());
      return session == null
          ? new StreamSessionAccess.Missing()
          : new StreamSessionAccess.Granted(session);
    }

    @Override
    public boolean startAgain(StreamSession session) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void endStreamSessions(Collection<StreamSessionRegistration> registrations) {
      // The real service has nothing to clean up then, so nothing can fail.
      if (registrations.isEmpty()) {
        return;
      }

      stopped.addAll(registrations);
      registrations.forEach(registration -> sessions.remove(registration.streamSessionId()));
      if (afterNextEnd != null) {
        var callback = afterNextEnd;
        afterNextEnd = null;
        callback.run();
      }

      if (endFailure != null) {
        throw endFailure;
      }

      if (failEnd) {
        throw new IllegalStateException("Cleanup failed");
      }
    }

    @Override
    public boolean endSessionIfLastAccessedBefore(
        StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close) {
      var removed =
          close.inOneStepWith(
              () -> Optional.ofNullable(sessions.remove(registration.streamSessionId())));
      removed.ifPresent(session -> {
        close.afterTheRemovalOf(session);
        endStreamSessions(close.othersToEnd());
      });
      return removed.isPresent();
    }

    @Override
    public boolean evictSessionIfLastAccessedBefore(
        StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean hasConnectedWorker() {
      return true;
    }

    @Override
    public Collection<StreamSession> getAllSessions() {
      return List.copyOf(sessions.values());
    }

    @Override
    public int getActiveSessionCount() {
      return sessions.size();
    }
  }
}
