package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.playback.v1.PlaybackSessionProto.PlaybackSessionChanged;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("NATS Subject Tests")
class NatsSubjectTest {

  @Test
  @DisplayName("Should give each subject its own pattern when the subjects are defined")
  void shouldGiveEachSubjectItsOwnPatternWhenTheSubjectsAreDefined() {
    var patterns =
        Arrays.stream(NatsSubject.class.getFields())
            .filter(field -> Modifier.isStatic(field.getModifiers()))
            .map(NatsSubjectTest::subject)
            .map(Object::toString)
            .toList();

    assertThat(patterns).isNotEmpty().doesNotHaveDuplicates();
  }

  @Test
  @DisplayName(
      "Should name a playback session's subject after its id when the subject carries its changes")
  void shouldNameAPlaybackSessionsSubjectAfterItsIdWhenTheSubjectCarriesItsChanges() {
    var playbackSessionId = UUID.randomUUID();

    var subject = NatsSubject.playback(playbackSessionId);

    assertThat(subject.name()).isEqualTo("streamarr.playback." + playbackSessionId);
    assertThat(subject.parser()).isSameAs(PlaybackSessionChanged.parser());
  }

  @Test
  @DisplayName(
      "Should name a playback session's finished extractions subject after its id when the subject"
          + " carries them")
  void shouldNameAPlaybackSessionsFinishedExtractionsSubjectAfterItsIdWhenItCarriesThem() {
    var playbackSessionId = UUID.randomUUID();

    var subject = NatsSubject.playbackSubtitles(playbackSessionId);

    assertThat(subject.name()).isEqualTo("streamarr.playback." + playbackSessionId + ".subtitles");
    assertThat(subject.parser()).isSameAs(PlaybackSessionChanged.parser());
  }

  @Test
  @DisplayName("Should refuse a playback session's subject when the playback session id is missing")
  void shouldRefuseAPlaybackSessionsSubjectWhenThePlaybackSessionIdIsMissing() {
    assertThatThrownBy(() -> NatsSubject.playback(null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> NatsSubject.playbackSubtitles(null))
        .isInstanceOf(NullPointerException.class);
  }

  @Test
  @DisplayName(
      "Should name a scheduler's wake-up subject after the scheduler when the subject carries its"
          + " wake-ups")
  void shouldNameASchedulersWakeUpSubjectAfterTheSchedulerWhenTheSubjectCarriesItsWakeUps() {
    var subject = NatsSubject.schedulerWakeUps("probe");

    assertThat(subject.name()).isEqualTo("streamarr.scheduler.wake.probe");
    assertThat(subject.parser()).isSameAs(SchedulerWakeUp.parser());
    assertThat(NatsSubject.SCHEDULER_WAKE_UPS.name()).isEqualTo("streamarr.scheduler.wake.*");
  }

  private static Object subject(Field field) {
    try {
      return field.get(null);
    } catch (IllegalAccessException e) {
      throw new AssertionError("Could not read the subject " + field.getName(), e);
    }
  }
}
