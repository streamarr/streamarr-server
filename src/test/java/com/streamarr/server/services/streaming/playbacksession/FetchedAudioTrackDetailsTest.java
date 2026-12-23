package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.audioStreamBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.streaming.AudioFormat;
import com.streamarr.server.services.streaming.PlaybackDecision;
import com.streamarr.server.services.streaming.PlaybackDelivery;
import com.streamarr.server.services.streaming.events.FetchedAudioTrackChangedEvent;
import com.streamarr.server.services.streaming.events.PlaybackSessionChangedEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Fetched Audio Track Details Tests")
class FetchedAudioTrackDetailsTest {
  private static final int ENGLISH_AAC = 1;
  private static final int FRENCH_AC3 = 2;
  private static final int GERMAN_TRUEHD = 3;
  private static final int SPANISH_AAC = 4;

  private static final StreamInfo ENGLISH_AAC_STEREO =
      audioStreamBuilder("aac")
          .index(ENGLISH_AAC)
          .language(Optional.of("eng"))
          .channels(OptionalInt.of(2))
          .bitrate(OptionalLong.of(160_000L))
          .isDefault(true)
          .build();
  private static final StreamInfo FRENCH_AC3_SURROUND =
      audioStreamBuilder("ac3")
          .index(FRENCH_AC3)
          .language(Optional.of("fre"))
          .channels(OptionalInt.of(6))
          .bitrate(OptionalLong.of(384_000L))
          .build();
  private static final StreamInfo GERMAN_TRUEHD_SURROUND =
      audioStreamBuilder("truehd")
          .index(GERMAN_TRUEHD)
          .language(Optional.of("ger"))
          .channels(OptionalInt.of(8))
          .bitrate(OptionalLong.of(4_000_000L))
          .build();
  private static final StreamInfo SPANISH_AAC_SURROUND =
      audioStreamBuilder("aac")
          .index(SPANISH_AAC)
          .language(Optional.of("spa"))
          .channels(OptionalInt.of(6))
          .bitrate(OptionalLong.of(256_000L))
          .build();

  // The session's probe lists its default track first and takes its audio facts from it.
  private static final MediaProbe SOURCE =
      defaultProbeBuilder()
          .streams(
              List.of(
                  ENGLISH_AAC_STEREO,
                  FRENCH_AC3_SURROUND,
                  GERMAN_TRUEHD_SURROUND,
                  SPANISH_AAC_SURROUND))
          .audioCodec("aac")
          .audioChannels(OptionalInt.of(2))
          .audioBitrate(OptionalLong.of(160_000L))
          .build();

  private static final AudioDecision AAC_COPY =
      AudioDecision.builder()
          .mode(AudioMode.COPY)
          .codec("aac")
          .channels(2)
          .bitrate(0)
          .sourceCodecString(Optional.of("mp4a.40.2"))
          .build();
  private static final AudioDecision SURROUND_AAC_COPY = AAC_COPY.toBuilder().channels(6).build();

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService();
  private final PlaybackSessionService service =
      playbackServiceBuilder(streams).eventPublisher(events).build();
  private final StartPlaybackSessionCommand command = startPlaybackBuilder().build();

  @Test
  @DisplayName("Should show the default track when the client has fetched no audio rendition yet")
  void shouldShowTheDefaultTrackWhenTheClientHasFetchedNoAudioRenditionYet() {
    var playback = startWith(renditionsDecision());

    var audio = audioOf(playback);

    assertThat(audio.delivery()).isEqualTo(PlaybackDelivery.COPY);
    assertThat(audio.source()).isEqualTo(format("aac", 2, 160_000L));
    assertThat(audio.output()).isEqualTo(audio.source());
  }

  @Test
  @DisplayName(
      "Should show the fetched track's source and its rendition's encode when the client fetches"
          + " another track")
  void shouldShowTheFetchedTracksSourceAndItsRenditionsEncodeWhenTheClientFetchesAnotherTrack() {
    var playback = startWith(renditionsDecision());
    events.clear();

    service.onFetchedAudioTrackChanged(fetched(playback, FRENCH_AC3));

    var audio = audioOf(playback);
    assertThat(audio.delivery()).isEqualTo(PlaybackDelivery.ENCODE);
    assertThat(audio.source()).isEqualTo(format("ac3", 6, 384_000L));
    assertThat(audio.output()).isEqualTo(format("aac", 2, 128_000L));
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class))
        .containsExactly(new PlaybackSessionChangedEvent(playback.playbackSessionId()));
  }

  @ParameterizedTest
  @MethodSource("defaultTrackRenditions")
  @DisplayName(
      "Should restore the default track's audio when the client fetches the default track again")
  void shouldRestoreTheDefaultTracksAudioWhenTheClientFetchesTheDefaultTrackAgain(
      AudioDecision defaultRendition) {
    var playback = startWith(renditionsDecision(defaultRendition));
    var beforeAnyFetch = audioOf(playback);
    events.clear();

    service.onFetchedAudioTrackChanged(fetched(playback, FRENCH_AC3));
    service.onFetchedAudioTrackChanged(fetched(playback, ENGLISH_AAC));

    assertThat(audioOf(playback)).isEqualTo(beforeAnyFetch);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).hasSize(2);
  }

  @Test
  @DisplayName(
      "Should show the copied track as its own output when the fetched rendition copies it")
  void shouldShowTheCopiedTrackAsItsOwnOutputWhenTheFetchedRenditionCopiesIt() {
    var playback = startWith(renditionsDecision());

    service.onFetchedAudioTrackChanged(fetched(playback, SPANISH_AAC));

    var audio = audioOf(playback);
    assertThat(audio.delivery()).isEqualTo(PlaybackDelivery.COPY);
    assertThat(audio.source()).isEqualTo(format("aac", 6, 256_000L));
    assertThat(audio.output()).isEqualTo(audio.source());
  }

  @Test
  @DisplayName("Should announce the change once when the client fetches the same track twice")
  void shouldAnnounceTheChangeOnceWhenTheClientFetchesTheSameTrackTwice() {
    var playback = startWith(renditionsDecision());
    events.clear();

    service.onFetchedAudioTrackChanged(fetched(playback, FRENCH_AC3));
    service.onFetchedAudioTrackChanged(fetched(playback, FRENCH_AC3));

    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).hasSize(1);
    assertThat(audioOf(playback).source()).isEqualTo(format("ac3", 6, 384_000L));
  }

  @ParameterizedTest
  @MethodSource("defaultTrackRenditions")
  @DisplayName("Should announce nothing when the first track the client fetches is the default")
  void shouldAnnounceNothingWhenTheFirstTrackTheClientFetchesIsTheDefault(
      AudioDecision defaultRendition) {
    var playback = startWith(renditionsDecision(defaultRendition));
    var beforeAnyFetch = audioOf(playback);
    events.clear();

    service.onFetchedAudioTrackChanged(fetched(playback, ENGLISH_AAC));

    assertThat(audioOf(playback)).isEqualTo(beforeAnyFetch);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  // A default track whose copy ends early gets an encode as its audio rendition, while the
  // session's audio decision still copies it.
  static Stream<Named<AudioDecision>> defaultTrackRenditions() {
    return Stream.of(
        Named.of("a copied default track", AAC_COPY),
        Named.of("a default track whose copy ends early", AudioDecision.stereoAac()));
  }

  @Test
  @DisplayName(
      "Should change only the fetched stream session's decision when an earlier format attempt"
          + " has its own")
  void shouldChangeOnlyTheFetchedStreamSessionsDecisionWhenAnEarlierFormatAttemptHasItsOwn() {
    var first = startWith(renditionsDecision());
    var recovered = service.reportFormatFailure(failureOf(first)).orElseThrow();
    var earlier = recovered.decisions().getFirst();
    events.clear();

    service.onFetchedAudioTrackChanged(fetched(recovered, FRENCH_AC3));

    var decisions = decisionsOf(service, recovered);
    assertThat(decisions).hasSize(2);
    assertThat(decisions.getFirst()).isEqualTo(earlier);
    assertThat(decisions.getLast().audio().orElseThrow().source())
        .isEqualTo(format("ac3", 6, 384_000L));
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).hasSize(1);
  }

  @Test
  @DisplayName("Should change nothing when the fetched stream session has not started yet")
  void shouldChangeNothingWhenTheFetchedStreamSessionHasNotStartedYet() {
    var queued = new ArrayList<Runnable>();
    var queuing =
        playbackServiceBuilder(streams).eventPublisher(events).executor(queued::add).build();
    shapeSessionsWith(renditionsDecision());
    var first = acceptedPlayback(queuing.start(command));
    var pending = queuing.reportFormatFailure(failureOf(first)).orElseThrow();
    events.clear();

    queuing.onFetchedAudioTrackChanged(fetched(pending, FRENCH_AC3));

    assertThat(pending.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Pending.class);
    assertThat(decisionsOf(queuing, pending)).isEqualTo(pending.decisions());
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName("Should change nothing when no playback session owns the stream session")
  void shouldChangeNothingWhenNoPlaybackSessionOwnsTheStreamSession() {
    var playback = startWith(renditionsDecision());
    var beforeAnyFetch = audioOf(playback);
    events.clear();

    service.onFetchedAudioTrackChanged(
        new FetchedAudioTrackChangedEvent(reg(UUID.randomUUID()), FRENCH_AC3));

    assertThat(audioOf(playback)).isEqualTo(beforeAnyFetch);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("tracksWithoutARendition")
  @DisplayName("Should change nothing when the fetched stream index has no audio rendition")
  void shouldChangeNothingWhenTheFetchedStreamIndexHasNoAudioRendition(int streamIndex) {
    var playback = startWith(renditionsDecision());
    var beforeAnyFetch = audioOf(playback);
    events.clear();

    service.onFetchedAudioTrackChanged(fetched(playback, streamIndex));

    assertThat(audioOf(playback)).isEqualTo(beforeAnyFetch);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  static Stream<Named<Integer>> tracksWithoutARendition() {
    return Stream.of(
        Named.of("a replacement audio track", GERMAN_TRUEHD),
        Named.of("a stream index the file does not hold", 9));
  }

  @Test
  @DisplayName("Should change nothing when the stream session multiplexes its audio")
  void shouldChangeNothingWhenTheStreamSessionMultiplexesItsAudio() {
    var playback = startWith(remuxDecisionBuilder().audioDecision(AAC_COPY).build());
    var beforeAnyFetch = audioOf(playback);
    events.clear();

    service.onFetchedAudioTrackChanged(fetched(playback, FRENCH_AC3));

    assertThat(audioOf(playback)).isEqualTo(beforeAnyFetch);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName("Should show no audio before or after a fetch when the stream session plays none")
  void shouldShowNoAudioBeforeOrAfterAFetchWhenTheStreamSessionPlaysNone() {
    var playback = startWith(remuxDecisionBuilder().audioDecision(AudioDecision.none()).build());
    events.clear();

    service.onFetchedAudioTrackChanged(fetched(playback, FRENCH_AC3));

    assertThat(playback.decisions().getFirst().audio()).isEmpty();
    assertThat(decisionsOf(service, playback).getFirst().audio()).isEmpty();
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  @Test
  @DisplayName("Should change nothing when the stream session plays the file directly")
  void shouldChangeNothingWhenTheStreamSessionPlaysTheFileDirectly() {
    streams.shapeSessions(session ->
        session.delivery(StreamDelivery.DIRECT_PLAY).mediaProbe(SOURCE).transcodeDecision(null));
    var playback = acceptedPlayback(service.start(command));
    var beforeAnyFetch = audioOf(playback);
    events.clear();

    service.onFetchedAudioTrackChanged(fetched(playback, FRENCH_AC3));

    assertThat(audioOf(playback)).isEqualTo(beforeAnyFetch);
    assertThat(events.getEventsOfType(PlaybackSessionChangedEvent.class)).isEmpty();
  }

  // The French AC-3 track encodes to the session's AAC and the Spanish AAC track copies, while the
  // German TrueHD track is a replacement audio track.
  private static TranscodeDecision renditionsDecision() {
    return renditionsDecision(AAC_COPY);
  }

  private static TranscodeDecision renditionsDecision(AudioDecision defaultRendition) {
    return remuxDecisionBuilder()
        .audioDecision(AAC_COPY)
        .audioDelivery(
            SessionAudioDelivery.Renditions.builder()
                .defaultTrackStreamIndex(ENGLISH_AAC)
                .renditions(
                    List.of(
                        new AudioRendition(ENGLISH_AAC, defaultRendition),
                        new AudioRendition(FRENCH_AC3, AudioDecision.stereoAac()),
                        new AudioRendition(SPANISH_AAC, SURROUND_AAC_COPY)))
                .replacementAudioTrackStreamIndexes(List.of(GERMAN_TRUEHD))
                .build())
        .build();
  }

  private PlaybackSessionSnapshot startWith(TranscodeDecision decision) {
    shapeSessionsWith(decision);
    return acceptedPlayback(service.start(command));
  }

  private void shapeSessionsWith(TranscodeDecision decision) {
    streams.shapeSessions(session -> session.mediaProbe(SOURCE).transcodeDecision(decision));
  }

  private ReportPlaybackFormatFailureCommand failureOf(PlaybackSessionSnapshot playback) {
    return ReportPlaybackFormatFailureCommand.builder()
        .playbackSessionId(playback.playbackSessionId())
        .streamSessionId(playback.currentFormatAttempt().streamSessionId())
        .identity(command.identity())
        .reason(PlaybackFormatFailure.DECODE_ERROR)
        .build();
  }

  private List<PlaybackDecision> decisionsOf(
      PlaybackSessionService playbackService, PlaybackSessionSnapshot playback) {
    return playbackService.access(playbackRequest(playback, command)).orElseThrow().decisions();
  }

  private static FetchedAudioTrackChangedEvent fetched(
      PlaybackSessionSnapshot playback, int streamIndex) {
    return new FetchedAudioTrackChangedEvent(
        reg(playback.currentFormatAttempt().streamSessionId()), streamIndex);
  }

  private PlaybackDecision.TrackDelivery<AudioFormat> audioOf(PlaybackSessionSnapshot playback) {
    return decisionsOf(service, playback).getFirst().audio().orElseThrow();
  }

  private static AudioFormat format(String codec, int channels, long bitrate) {
    return AudioFormat.builder()
        .codec(codec)
        .channels(OptionalInt.of(channels))
        .bitrate(OptionalLong.of(bitrate))
        .build();
  }
}
