package com.streamarr.server.services.events.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.streamarr.server.domain.playbackreport.ReportedMedia;
import com.streamarr.server.domain.playbackreport.ReportedMedia.EpisodePlace;
import java.util.Optional;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Playback Report Notification Lines Tests")
class PlaybackReportNotificationLinesTest {

  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("sharedReports")
  @DisplayName("Should say who shared the report and what it is about when it was shared")
  void shouldSayWhoSharedTheReportAndWhatItIsAboutWhenItWasShared(
      String profileName, Optional<ReportedMedia> media, String line) {
    var snapshot = new PlaybackReportSharedSnapshot(profileName, media);

    assertThat(snapshot.line(Optional.empty())).isEqualTo(line);
  }

  static Stream<Arguments> sharedReports() {
    return Stream.of(
        Arguments.argumentSet(
            "a movie",
            "Robin",
            Optional.of(new ReportedMedia("Everlight", Optional.empty())),
            "“Robin” shared a playback report about “Everlight”."),
        Arguments.argumentSet(
            "an episode",
            "Robin",
            Optional.of(new ReportedMedia("Northern Line", Optional.of(new EpisodePlace(2, 5)))),
            "“Robin” shared a playback report about “Northern Line” S2 E5."),
        Arguments.argumentSet(
            "a file without a matched title",
            "Robin",
            Optional.empty(),
            "“Robin” shared a playback report."),
        Arguments.argumentSet(
            "names with quotation marks and a line break",
            "Rob\"in\n",
            Optional.of(new ReportedMedia("The “Last” Tide\n", Optional.empty())),
            "“Rob'in” shared a playback report about “The ‘Last’ Tide”."));
  }

  @ParameterizedTest(name = "{1}")
  @MethodSource("incompleteSnapshots")
  @DisplayName("Should refuse what the ServerAdmins are told when a part is missing")
  void shouldRefuseWhatTheServerAdminsAreToldWhenAPartIsMissing(
      ThrowingCallable snapshot, String missing) {
    assertThatNullPointerException().isThrownBy(snapshot).withMessageContaining(missing);
  }

  static Stream<Arguments> incompleteSnapshots() {
    return Stream.of(
        incomplete(() -> new PlaybackReportSharedSnapshot(null, Optional.empty()), "profileName"),
        incomplete(() -> new PlaybackReportSharedSnapshot("Robin", null), "media"),
        incomplete(() -> new ReportedMedia(null, Optional.empty()), "title"),
        incomplete(() -> new ReportedMedia("Everlight", null), "episode"));
  }

  private static Arguments incomplete(ThrowingCallable snapshot, String missing) {
    return Arguments.of(snapshot, missing);
  }
}
