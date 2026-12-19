package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.PlaybackSessionDetailsFixture.hlsStreamSessionDetailsBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionDetailsFixture.playbackSessionDetailsBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionEventBridgeFixture.unconnectedBridgeBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.PlaybackSubtitleBroadcasterFixture.broadcasterDeliveringAtOnce;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.services.streaming.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.PlaybackSessionChange;
import com.streamarr.server.services.streaming.PlaybackSessionDetails;
import com.streamarr.server.services.streaming.PlaybackSessionService;
import com.streamarr.server.services.streaming.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.events.PlaybackSubtitleExtractionFinishedEvent;
import com.streamarr.server.services.streaming.events.TerminalTranscodeFailureEvent;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

@Tag("UnitTest")
@DisplayName("Playback Subtitle Event Listener Tests")
class PlaybackSubtitleEventListenerTest {

  private final PlaybackSessionService playbackSessions =
      playbackServiceBuilder(new FakeCreatingStreamingService()).build();
  private final StaticListableBeanFactory bridges = new StaticListableBeanFactory();
  private final FinishedSubtitleExtractions extractions =
      new FinishedSubtitleExtractions(
          broadcasterDeliveringAtOnce(),
          bridges.getBeanProvider(PlaybackSessionEventBridge.class),
          playbackSessions);
  private final PlaybackSubtitleEventListener listener =
      new PlaybackSubtitleEventListener(extractions);

  @Test
  @DisplayName(
      "Should pass the finished extraction only to its owner's operations when several callers"
          + " follow playback sessions")
  void shouldPassTheFinishedExtractionOnlyToItsOwnersOperationsWhenSeveralCallersFollow() {
    var start = startPlaybackBuilder().build();
    var owner = start.identity().playbackAuthority();
    var finished = finishedExtractionOf(start);
    var received = subscribe(finished.playbackSessionId(), owner);
    var secondOperation = subscribe(finished.playbackSessionId(), owner);
    var anotherSignIn = subscribe(finished.playbackSessionId(), anotherSignInOf(owner));
    var otherPlaybackSession = subscribe(UUID.randomUUID(), owner);

    listener.onPlaybackSubtitleExtractionFinished(finished);

    var told = new FinishedSubtitleExtractions.Notice.FinishedHere(finished.streamSessionId());
    assertThat(received).containsExactly(told);
    assertThat(secondOperation).containsExactly(told);
    assertThat(anotherSignIn).isEmpty();
    assertThat(otherPlaybackSession).isEmpty();
  }

  // ADR 0120: playback never depends on NATS, so local subscribers hear of it regardless. The
  // announcer that published the notice reads it again at the playback session's next change.
  @Test
  @DisplayName(
      "Should pass the finished extraction to its owner's operation and fail the notice when"
          + " reading it to publish through NATS fails")
  void shouldPassTheFinishedExtractionToItsOwnersOperationAndFailWhenReadingItToPublishFails() {
    bridges.addBean(
        "bridge", unconnectedBridgeBuilder(playbackSessions, new UnavailableMediaFiles()).build());
    var start = startPlaybackBuilder().build();
    var finished = finishedExtractionOf(start);
    var received = subscribe(finished.playbackSessionId(), start.identity().playbackAuthority());

    assertThatThrownBy(() -> listener.onPlaybackSubtitleExtractionFinished(finished))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("The database is unavailable");

    assertThat(received)
        .containsExactly(
            new FinishedSubtitleExtractions.Notice.FinishedHere(finished.streamSessionId()));
  }

  @Test
  @DisplayName(
      "Should pass nothing to the owner's operations when the stream session that was told failed"
          + " before the notice was handled")
  void shouldPassNothingWhenTheStreamSessionThatWasToldFailedBeforeTheNoticeWasHandled() {
    var start = startPlaybackBuilder().build();
    var finished = finishedExtractionOf(start);
    var received = subscribe(finished.playbackSessionId(), start.identity().playbackAuthority());
    playbackSessions.onTerminalTranscodeFailure(invalidSpecificationOf(finished.streamSessionId()));
    assertThat(playbackSessions.held(finished.playbackSessionId()))
        .get()
        .extracting(held -> held.snapshot().currentFormatAttempt())
        .isInstanceOf(PlaybackFormatAttempt.Failed.class);

    listener.onPlaybackSubtitleExtractionFinished(finished);

    assertThat(received).isEmpty();
  }

  @Test
  @DisplayName(
      "Should pass a finished extraction that another server instance published only to its"
          + " owner's operations when several callers follow its playback session")
  void shouldPassAPublishedFinishedExtractionOnlyToItsOwnersOperationsWhenSeveralCallersFollow() {
    var owner = startPlaybackBuilder().build().identity().playbackAuthority();
    var published = publishedBy(owner);
    var playbackSessionId = published.details().id();
    var received = subscribe(playbackSessionId, owner);
    var anotherSignIn = subscribe(playbackSessionId, anotherSignInOf(owner));
    var otherPlaybackSession = subscribe(UUID.randomUUID(), owner);

    extractions.published(published);

    assertThat(received)
        .containsExactly(new FinishedSubtitleExtractions.Notice.Published(published));
    assertThat(anotherSignIn).isEmpty();
    assertThat(otherPlaybackSession).isEmpty();
  }

  @Test
  @DisplayName("Should refuse a registration or a finished extraction when a part of it is missing")
  void shouldRefuseARegistrationOrAFinishedExtractionWhenAPartOfItIsMissing() {
    var owner = startPlaybackBuilder().build().identity().playbackAuthority();
    var playbackSessionId = UUID.randomUUID();
    var finished = new FinishedSubtitleExtractions.Notice.FinishedHere(UUID.randomUUID());

    assertThatThrownBy(() -> extractions.owned(null, owner))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> extractions.owned(playbackSessionId, null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> extractions.finishedHere(null))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> extractions.published(null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> finished.playedBy(null)).isInstanceOf(NullPointerException.class);
  }

  // The notice that the announcer publishes for the current stream session of the playback session.
  private PlaybackSubtitleExtractionFinishedEvent finishedExtractionOf(
      StartPlaybackSessionCommand start) {
    var playback = acceptedPlayback(playbackSessions.start(start));
    return new PlaybackSubtitleExtractionFinishedEvent(
        playback.playbackSessionId(), playback.currentFormatAttempt().streamSessionId());
  }

  // Another server instance holds the playback session and published it.
  private static PlaybackSessionChange publishedBy(PlaybackAuthority owner) {
    return PlaybackSessionChange.builder()
        .owner(owner)
        .details(
            playbackSessionDetailsBuilder()
                .currentFormatAttempt(
                    new PlaybackSessionDetails.FormatAttempt.Ready(
                        hlsStreamSessionDetailsBuilder(owner.profileId()).build()))
                .build())
        .replacementSubtitleTracks(List.of())
        .build();
  }

  private static TerminalTranscodeFailureEvent invalidSpecificationOf(UUID streamSessionId) {
    return TerminalTranscodeFailureEvent.builder()
        .streamSessionId(streamSessionId)
        .jobAttemptId(UUID.randomUUID())
        .variantLabel("default")
        .failure(TranscodeFailure.INVALID_SPECIFICATION)
        .build();
  }

  private static PlaybackAuthority anotherSignInOf(PlaybackAuthority owner) {
    return PlaybackAuthority.builder()
        .authSessionId(UUID.randomUUID())
        .accountId(owner.accountId())
        .householdId(owner.householdId())
        .profileId(owner.profileId())
        .build();
  }

  private List<FinishedSubtitleExtractions.Notice> subscribe(
      UUID playbackSessionId, PlaybackAuthority caller) {
    var received = new CopyOnWriteArrayList<FinishedSubtitleExtractions.Notice>();
    extractions.owned(playbackSessionId, caller).subscribe(received::add);
    return received;
  }
}
