package com.streamarr.server.services.streaming.local;

import static com.streamarr.server.fixtures.Registrations.reg;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("In-Memory Stream Session Registry Tests")
class InMemoryStreamSessionRegistryTest {

  private static final Instant CUTOFF = Instant.parse("2026-01-01T00:00:00Z");

  private InMemoryStreamSessionRegistry registry;

  @BeforeEach
  void setUp() {
    registry = new InMemoryStreamSessionRegistry();
  }

  @Test
  @DisplayName("Should return empty when session not found")
  void shouldReturnEmptyWhenSessionNotFound() {
    var found = registry.findById(UUID.randomUUID());

    assertThat(found).isEmpty();
  }

  @Test
  @DisplayName("Should remove and return the session when its registration is removed")
  void shouldRemoveAndReturnTheSessionWhenItsRegistrationIsRemoved() {
    var session = StreamSessionFixture.buildActiveSession();
    registry.register(session);

    var removed = registry.remove(session.getRegistration());

    assertThat(removed).isPresent().contains(session);
    assertThat(registry.findById(session.getStreamSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should remove a session when its last access is before the cutoff")
  void shouldRemoveSessionWhenItsLastAccessIsBeforeCutoff() {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(CUTOFF.minusSeconds(1));
    registry.register(session);

    var removed = registry.removeIfLastAccessedBefore(session.getRegistration(), CUTOFF);

    assertThat(removed).containsSame(session);
    assertThat(registry.findById(session.getStreamSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should keep a session when a request touched it at or after the cutoff")
  void shouldKeepSessionWhenRequestTouchedItAtOrAfterCutoff() {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(CUTOFF.minusSeconds(60));
    registry.register(session);
    registry.touch(session.getRegistration(), CUTOFF);

    var removed = registry.removeIfLastAccessedBefore(session.getRegistration(), CUTOFF);

    assertThat(removed).isEmpty();
    assertThat(registry.findById(session.getStreamSessionId())).contains(session);
  }

  @Test
  @DisplayName("Should count an access when the stream session admits the request")
  void shouldCountAnAccessWhenTheStreamSessionAdmitsTheRequest() {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(CUTOFF.minusSeconds(60));
    registry.register(session);

    var access = registry.access(session.getStreamSessionId(), session::equals, CUTOFF);

    assertThat(access).isEqualTo(new StreamSessionAccess.Granted(session));
    assertThat(session.getLastAccessedAt()).isEqualTo(CUTOFF);
  }

  @Test
  @DisplayName("Should count no access when the stream session does not admit the request")
  void shouldCountNoAccessWhenTheStreamSessionDoesNotAdmitTheRequest() {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(CUTOFF.minusSeconds(60));
    registry.register(session);

    var access = registry.access(session.getStreamSessionId(), _ -> false, CUTOFF);

    assertThat(access).isEqualTo(new StreamSessionAccess.Refused());
    assertThat(session.getLastAccessedAt()).isEqualTo(CUTOFF.minusSeconds(60));
  }

  @Test
  @DisplayName("Should answer that the stream session is missing when an access finds none")
  void shouldAnswerThatTheStreamSessionIsMissingWhenAnAccessFindsNone() {
    assertThat(registry.access(UUID.randomUUID(), _ -> true, CUTOFF))
        .isEqualTo(new StreamSessionAccess.Missing());
  }

  @Test
  @DisplayName("Should keep a session when a timeline report reached it at or after the cutoff")
  void shouldKeepSessionWhenTimelineReportReachedItAtOrAfterCutoff() {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(Instant.now().minus(Duration.ofHours(1)));
    registry.register(session);
    var cutoff = Instant.now();
    registry.updatePlaybackState(session.getRegistration(), 300, PlaybackState.PLAYING);

    var removed = registry.removeIfLastAccessedBefore(session.getRegistration(), cutoff);

    assertThat(removed).isEmpty();
    assertThat(registry.findById(session.getStreamSessionId())).contains(session);
    assertThat(session.getPlaybackSnapshot().positionSeconds()).isEqualTo(300);
  }

  @Test
  @DisplayName("Should not register a session again when a timeline report arrives after removal")
  void shouldNotRegisterSessionAgainWhenTimelineReportArrivesAfterRemoval() {
    var session = StreamSessionFixture.buildActiveSession();
    registry.register(session);
    registry.remove(session.getRegistration());

    registry.updatePlaybackState(session.getRegistration(), 300, PlaybackState.PLAYING);

    assertThat(registry.findById(session.getStreamSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should report nothing removed when the session is not registered")
  void shouldReportNothingRemovedWhenSessionIsNotRegistered() {
    assertThat(registry.removeIfLastAccessedBefore(reg(UUID.randomUUID()), CUTOFF)).isEmpty();
  }

  @Test
  @DisplayName("Should track count when sessions are registered and removed")
  void shouldTrackCountWhenSessionsAreRegisteredAndRemoved() {
    var session1 = StreamSessionFixture.buildActiveSession();
    var session2 = StreamSessionFixture.buildActiveSession();

    assertThat(registry.count()).isZero();

    registry.register(session1);
    assertThat(registry.count()).isEqualTo(1);

    registry.register(session2);
    assertThat(registry.count()).isEqualTo(2);

    registry.remove(session1.getRegistration());
    assertThat(registry.count()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should register a start when no stream session holds its identifier")
  void shouldRegisterAStartWhenNoStreamSessionHoldsItsIdentifier() {
    var session = StreamSessionFixture.buildActiveSession();

    assertThat(registry.register(session)).isTrue();

    assertThat(registry.findById(session.getStreamSessionId())).containsSame(session);
  }

  @Test
  @DisplayName("Should keep the registered start when another start takes its identifier")
  void shouldKeepTheRegisteredStartWhenAnotherStartTakesItsIdentifier() {
    var registered = StreamSessionFixture.buildActiveSession();
    registry.register(registered);

    assertThat(registry.register(anotherStartOf(registered))).isFalse();

    assertThat(registry.findById(registered.getStreamSessionId())).containsSame(registered);
  }

  @Test
  @DisplayName("Should answer the replacement when it takes the place of a registered start")
  void shouldAnswerTheReplacementWhenItTakesThePlaceOfARegisteredStart() {
    var registered = StreamSessionFixture.buildActiveSession();
    var replacement = sameStartAs(registered);
    registry.register(registered);

    registry.replace(replacement);

    assertThat(registry.find(registered.getRegistration())).containsSame(replacement);
  }

  @Test
  @DisplayName("Should register nothing when a replacement comes after the start has ended")
  void shouldRegisterNothingWhenAReplacementComesAfterTheStartHasEnded() {
    var ended = StreamSessionFixture.buildActiveSession();
    registry.register(ended);
    registry.remove(ended.getRegistration());

    registry.replace(sameStartAs(ended));

    assertThat(registry.findAll()).isEmpty();
  }

  private static StreamSession sameStartAs(StreamSession session) {
    return StreamSessionFixture.defaultSessionBuilder()
        .registration(session.getRegistration())
        .build();
  }

  private static StreamSession anotherStartOf(StreamSession session) {
    var restarted =
        StreamSessionFixture.defaultSessionBuilder()
            .registration(StreamSessionRegistration.forStartOf(session.getStreamSessionId()))
            .build();
    restarted.setLastAccessedAt(CUTOFF.minusSeconds(1));
    return restarted;
  }

  @Nested
  @DisplayName("Restarted stream sessions")
  class RestartedStreamSessions {

    private StreamSession ended;
    private StreamSession restarted;

    @BeforeEach
    void startAgain() {
      ended = StreamSessionFixture.buildActiveSession();
      restarted = anotherStartOf(ended);
      registry.register(ended);
      registry.remove(ended.getRegistration());
      registry.register(restarted);
    }

    @Test
    @DisplayName("Should find only the restarted stream session when its registration is looked up")
    void shouldFindOnlyTheRestartedStreamSessionWhenItsRegistrationIsLookedUp() {
      assertThat(registry.find(restarted.getRegistration())).containsSame(restarted);
      assertThat(registry.find(ended.getRegistration())).isEmpty();
    }

    @Test
    @DisplayName("Should keep the restarted stream session when a replacement is of an ended start")
    void shouldKeepTheRestartedStreamSessionWhenAReplacementIsOfAnEndedStart() {
      registry.replace(sameStartAs(ended));

      assertThat(registry.findById(restarted.getStreamSessionId())).containsSame(restarted);
    }

    @Test
    @DisplayName("Should count an access only when it names the current registration")
    void shouldCountAnAccessOnlyWhenItNamesTheCurrentRegistration() {
      registry.touch(ended.getRegistration(), CUTOFF.plusSeconds(1));

      assertThat(restarted.getLastAccessedAt()).isEqualTo(CUTOFF.minusSeconds(1));

      registry.touch(restarted.getRegistration(), CUTOFF.plusSeconds(2));

      assertThat(restarted.getLastAccessedAt()).isEqualTo(CUTOFF.plusSeconds(2));
    }

    @Test
    @DisplayName("Should keep the later access when an earlier one of its registration comes after")
    void shouldKeepTheLaterAccessWhenAnEarlierOneOfItsRegistrationComesAfter() {
      registry.touch(restarted.getRegistration(), CUTOFF.plusSeconds(2));

      registry.touch(restarted.getRegistration(), CUTOFF.plusSeconds(1));

      assertThat(restarted.getLastAccessedAt()).isEqualTo(CUTOFF.plusSeconds(2));
    }

    @Test
    @DisplayName("Should record a timeline report only when it names the current registration")
    void shouldRecordATimelineReportOnlyWhenItNamesTheCurrentRegistration() {
      registry.updatePlaybackState(ended.getRegistration(), 300, PlaybackState.PLAYING);
      assertThat(restarted.getLatestTimelineReport()).isEmpty();
      assertThat(restarted.getLastAccessedAt()).isEqualTo(CUTOFF.minusSeconds(1));

      registry.updatePlaybackState(restarted.getRegistration(), 400, PlaybackState.PLAYING);
      assertThat(restarted.getPlaybackSnapshot().positionSeconds()).isEqualTo(400);
    }

    @Test
    @DisplayName("Should remove a stream session only when the removal names its registration")
    void shouldRemoveAStreamSessionOnlyWhenTheRemovalNamesItsRegistration() {
      assertThat(registry.remove(ended.getRegistration())).isEmpty();
      assertThat(registry.findById(restarted.getStreamSessionId())).containsSame(restarted);

      assertThat(registry.remove(restarted.getRegistration())).containsSame(restarted);
      assertThat(registry.findById(restarted.getStreamSessionId())).isEmpty();
    }

    @Test
    @DisplayName("Should end an idle stream session only when the removal names its registration")
    void shouldEndAnIdleStreamSessionOnlyWhenTheRemovalNamesItsRegistration() {
      assertThat(registry.removeIfLastAccessedBefore(ended.getRegistration(), CUTOFF)).isEmpty();
      assertThat(registry.findById(restarted.getStreamSessionId())).containsSame(restarted);

      assertThat(registry.removeIfLastAccessedBefore(restarted.getRegistration(), CUTOFF))
          .containsSame(restarted);
      assertThat(registry.findById(restarted.getStreamSessionId())).isEmpty();
    }
  }
}
