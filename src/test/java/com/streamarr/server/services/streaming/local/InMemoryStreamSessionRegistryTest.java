package com.streamarr.server.services.streaming.local;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fixtures.StreamSessionFixture;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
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
  @DisplayName("Should remove and return session when removed by id")
  void shouldRemoveAndReturnSessionWhenRemovedById() {
    var session = StreamSessionFixture.buildActiveSession();
    registry.save(session);

    var removed = registry.removeById(session.getSessionId());

    assertThat(removed).isPresent().contains(session);
    assertThat(registry.findById(session.getSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should remove a session when its last access is before the cutoff")
  void shouldRemoveSessionWhenItsLastAccessIsBeforeCutoff() {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(CUTOFF.minusSeconds(1));
    registry.save(session);

    var removed = registry.removeIfLastAccessedBefore(session.getSessionId(), CUTOFF);

    assertThat(removed).containsSame(session);
    assertThat(registry.findById(session.getSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should keep a session when a request touched it at or after the cutoff")
  void shouldKeepSessionWhenRequestTouchedItAtOrAfterCutoff() {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(CUTOFF.minusSeconds(60));
    registry.save(session);
    registry.touch(session.getRegistration(), CUTOFF);

    var removed = registry.removeIfLastAccessedBefore(session.getSessionId(), CUTOFF);

    assertThat(removed).isEmpty();
    assertThat(registry.findById(session.getSessionId())).contains(session);
  }

  @Test
  @DisplayName("Should keep the later access when an earlier one is recorded after it")
  void shouldKeepTheLaterAccessWhenAnEarlierOneIsRecordedAfterIt() {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(CUTOFF);
    registry.save(session);

    registry.touch(session.getRegistration(), CUTOFF.minusMillis(1));

    assertThat(session.getLastAccessedAt()).isEqualTo(CUTOFF);
  }

  @Test
  @DisplayName("Should keep a session when a timeline report reached it at or after the cutoff")
  void shouldKeepSessionWhenTimelineReportReachedItAtOrAfterCutoff() {
    var session = StreamSessionFixture.buildActiveSession();
    session.setLastAccessedAt(Instant.now().minus(Duration.ofHours(1)));
    registry.save(session);
    var cutoff = Instant.now();
    registry.updatePlaybackState(session.getSessionId(), 300, PlaybackState.PLAYING);

    var removed = registry.removeIfLastAccessedBefore(session.getSessionId(), cutoff);

    assertThat(removed).isEmpty();
    assertThat(registry.findById(session.getSessionId())).contains(session);
    assertThat(session.getPlaybackSnapshot().positionSeconds()).isEqualTo(300);
  }

  @Test
  @DisplayName("Should not register a session again when a timeline report arrives after removal")
  void shouldNotRegisterSessionAgainWhenTimelineReportArrivesAfterRemoval() {
    var session = StreamSessionFixture.buildActiveSession();
    registry.save(session);
    registry.removeById(session.getSessionId());

    registry.updatePlaybackState(session.getSessionId(), 300, PlaybackState.PLAYING);

    assertThat(registry.findById(session.getSessionId())).isEmpty();
  }

  @Test
  @DisplayName("Should report nothing removed when the session is not registered")
  void shouldReportNothingRemovedWhenSessionIsNotRegistered() {
    assertThat(registry.removeIfLastAccessedBefore(UUID.randomUUID(), CUTOFF)).isEmpty();
  }

  @Test
  @DisplayName("Should track count when sessions are saved and removed")
  void shouldTrackCountWhenSessionsAreSavedAndRemoved() {
    var session1 = StreamSessionFixture.buildActiveSession();
    var session2 = StreamSessionFixture.buildActiveSession();

    assertThat(registry.count()).isZero();

    registry.save(session1);
    assertThat(registry.count()).isEqualTo(1);

    registry.save(session2);
    assertThat(registry.count()).isEqualTo(2);

    registry.removeById(session1.getSessionId());
    assertThat(registry.count()).isEqualTo(1);
  }

  @Test
  @DisplayName("Should register a start when no stream session holds its identifier")
  void shouldRegisterAStartWhenNoStreamSessionHoldsItsIdentifier() {
    var session = StreamSessionFixture.buildActiveSession();

    assertThat(registry.register(session)).isTrue();

    assertThat(registry.findById(session.getSessionId())).containsSame(session);
  }

  @Test
  @DisplayName("Should keep the registered start when another start takes its identifier")
  void shouldKeepTheRegisteredStartWhenAnotherStartTakesItsIdentifier() {
    var registered = StreamSessionFixture.buildActiveSession();
    registry.register(registered);

    assertThat(registry.register(anotherStartOf(registered))).isFalse();

    assertThat(registry.findById(registered.getSessionId())).containsSame(registered);
  }

  @Test
  @DisplayName("Should register one start when another start arrives after a look-up")
  void shouldRegisterOneStartWhenAnotherStartArrivesAfterALookUp() {
    var first = StreamSessionFixture.buildActiveSession();
    var second = anotherStartOf(first);
    var contended = new RegistryWithAStartAfterTheNextLookUp(second);

    var firstRegistered = contended.register(first);
    var secondRegistered = contended.registerTheOtherStart();

    assertThat(firstRegistered).isNotEqualTo(secondRegistered);
    assertThat(contended.findById(first.getSessionId()))
        .containsSame(firstRegistered ? first : second);
  }

  private static StreamSession anotherStartOf(StreamSession session) {
    var restarted =
        StreamSessionFixture.defaultSessionBuilder().sessionId(session.getSessionId()).build();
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
      registry.removeById(ended.getSessionId());
      registry.register(restarted);
    }

    @Test
    @DisplayName("Should find only the restarted stream session when its registration is looked up")
    void shouldFindOnlyTheRestartedStreamSessionWhenItsRegistrationIsLookedUp() {
      assertThat(registry.find(restarted.getRegistration())).containsSame(restarted);
      assertThat(registry.find(ended.getRegistration())).isEmpty();
    }

    @Test
    @DisplayName("Should count an access only when it names the current registration")
    void shouldCountAnAccessOnlyWhenItNamesTheCurrentRegistration() {
      assertThat(registry.touch(ended.getRegistration(), CUTOFF.plusSeconds(1))).isFalse();
      assertThat(restarted.getLastAccessedAt()).isEqualTo(CUTOFF.minusSeconds(1));

      assertThat(registry.touch(restarted.getRegistration(), CUTOFF.plusSeconds(2))).isTrue();
      assertThat(restarted.getLastAccessedAt()).isEqualTo(CUTOFF.plusSeconds(2));
    }

    @Test
    @DisplayName("Should keep the later access when an earlier one of its registration comes after")
    void shouldKeepTheLaterAccessWhenAnEarlierOneOfItsRegistrationComesAfter() {
      registry.touch(restarted.getRegistration(), CUTOFF.plusSeconds(2));

      assertThat(registry.touch(restarted.getRegistration(), CUTOFF.plusSeconds(1))).isTrue();

      assertThat(restarted.getLastAccessedAt()).isEqualTo(CUTOFF.plusSeconds(2));
    }
  }

  // The other start registers between a look-up and what its caller does with the answer.
  private static final class RegistryWithAStartAfterTheNextLookUp
      extends InMemoryStreamSessionRegistry {

    private final AtomicReference<StreamSession> otherStart;
    private boolean otherStartRegistered;

    private RegistryWithAStartAfterTheNextLookUp(StreamSession otherStart) {
      this.otherStart = new AtomicReference<>(otherStart);
    }

    @Override
    public Optional<StreamSession> findById(UUID sessionId) {
      var found = super.findById(sessionId);
      registerTheOtherStart();
      return found;
    }

    private boolean registerTheOtherStart() {
      Optional.ofNullable(otherStart.getAndSet(null))
          .ifPresent(start -> otherStartRegistered = register(start));
      return otherStartRegistered;
    }
  }
}
