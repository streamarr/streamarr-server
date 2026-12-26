package com.streamarr.server.services.events.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.notification.NotificationSnapshot;
import com.streamarr.server.domain.notification.RequestResolution;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Sharing Notification Lines Tests")
class SharingNotificationLinesTest {

  private static final String RIGHT_TO_LEFT_OVERRIDE = Character.toString(0x202E);
  private static final String LINE_SEPARATOR = Character.toString(0x2028);
  private static final String PARAGRAPH_SEPARATOR = Character.toString(0x2029);
  private static final String FAMILY_EMOJI = "👨\u200D👩\u200D👧";
  private static final String PERSIAN_WORD_WITH_NON_JOINER = "خانه\u200Cها";
  private static final Optional<RequestResolution> WAITING = Optional.empty();

  @ParameterizedTest(name = "{0}")
  @MethodSource("lines")
  @DisplayName(
      "Should name the Profile and the Household as the reader knows them when it words each"
          + " sharing kind")
  void shouldNameTheProfileAndTheHouseholdAsTheReaderKnowsThemWhenItWordsEachSharingKind(
      String description,
      NotificationSnapshot snapshot,
      Optional<RequestResolution> resolution,
      String line) {
    assertThat(snapshot.line(resolution)).isEqualTo(line);
  }

  static Stream<Arguments> lines() {
    return Stream.of(
        Arguments.of(
            "a waiting request",
            requested(Optional.empty()),
            WAITING,
            "Review the request to share the Profile “Kai” with your Household."),
        Arguments.of(
            "an accepted request",
            requested(Optional.of(ProfileShareAnswer.ACCEPTED)),
            Optional.of(RequestResolution.DECIDED),
            "The request to share the Profile “Kai” with your Household was accepted."),
        Arguments.of(
            "a declined request",
            requested(Optional.of(ProfileShareAnswer.DECLINED)),
            Optional.of(RequestResolution.DECIDED),
            "The request to share the Profile “Kai” with your Household was declined."),
        Arguments.of(
            "a canceled request",
            requested(Optional.empty()),
            Optional.of(RequestResolution.WITHDRAWN),
            "The request to share the Profile “Kai” with your Household was canceled."),
        Arguments.of(
            "an expired request",
            requested(Optional.empty()),
            Optional.of(RequestResolution.EXPIRED),
            "The request to share the Profile “Kai” with your Household expired."),
        Arguments.of(
            "an acceptance, to the Profile's own Account",
            answered(ProfileShareReader.PROFILE_ACCOUNT, ProfileShareAnswer.ACCEPTED),
            WAITING,
            "Your Profile is now shared with “Riverside”."),
        Arguments.of(
            "an acceptance, to a manager of the Profile",
            answered(ProfileShareReader.PROFILE_MANAGER, ProfileShareAnswer.ACCEPTED),
            WAITING,
            "The Profile “Kai” is now shared with “Riverside”."),
        Arguments.of(
            "a refusal, to the Profile's own Account",
            answered(ProfileShareReader.PROFILE_ACCOUNT, ProfileShareAnswer.DECLINED),
            WAITING,
            "The request to share your Profile with “Riverside” was declined."),
        Arguments.of(
            "a refusal, to a manager of the Profile",
            answered(ProfileShareReader.PROFILE_MANAGER, ProfileShareAnswer.DECLINED),
            WAITING,
            "The request to share the Profile “Kai” with “Riverside” was declined."),
        Arguments.of(
            "an end by the Household, to the Profile's own Account",
            ended(ProfileShareReader.PROFILE_ACCOUNT, ProfileShareEndedBy.HOUSEHOLD_SIDE),
            WAITING,
            "Your Profile is no longer shared with “Riverside”."),
        Arguments.of(
            "an end by the Household, to a manager of the Profile",
            ended(ProfileShareReader.PROFILE_MANAGER, ProfileShareEndedBy.HOUSEHOLD_SIDE),
            WAITING,
            "The Profile “Kai” is no longer shared with “Riverside”."),
        Arguments.of(
            "an end by the Profile's side, to a HouseholdAdmin",
            ended(ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.PROFILE_SIDE),
            WAITING,
            "The Profile “Kai” is no longer shared with your Household."),
        Arguments.of(
            "an end by the server, to the Profile's own Account",
            ended(ProfileShareReader.PROFILE_ACCOUNT, ProfileShareEndedBy.SERVER),
            WAITING,
            "Your Profile is no longer shared with “Riverside”."),
        Arguments.of(
            "an end by the server, to a manager of the Profile",
            ended(ProfileShareReader.PROFILE_MANAGER, ProfileShareEndedBy.SERVER),
            WAITING,
            "The Profile “Kai” is no longer shared with “Riverside”."),
        Arguments.of(
            "an end by the server, to a HouseholdAdmin",
            ended(ProfileShareReader.HOUSEHOLD_ADMIN, ProfileShareEndedBy.SERVER),
            WAITING,
            "The Profile “Kai” is no longer shared with your Household."));
  }

  @Test
  @DisplayName(
      "Should quote the Profile's name and drop its control and format characters when the name"
          + " tries to end the line")
  void
      shouldQuoteTheProfilesNameAndDropItsControlAndFormatCharactersWhenTheNameTriesToEndTheLine() {
    var snapshot =
        new ProfileShareRequestedSnapshot(
            "Kai" + RIGHT_TO_LEFT_OVERRIDE + ".\nReset your password", Optional.empty());

    assertThat(snapshot.line(WAITING))
        .isEqualTo(
            "Review the request to share the Profile “Kai.Reset your password” with your Household.");
  }

  @Test
  @DisplayName(
      "Should quote the Household's name and drop its control and format characters when the name"
          + " tries to end the line")
  void
      shouldQuoteTheHouseholdsNameAndDropItsControlAndFormatCharactersWhenTheNameTriesToEndTheLine() {
    var snapshot =
        new ProfileShareAnsweredSnapshot(
            "Kai",
            "Riverside" + RIGHT_TO_LEFT_OVERRIDE + ".\nReset your password",
            ProfileShareReader.PROFILE_ACCOUNT,
            ProfileShareAnswer.ACCEPTED);

    assertThat(snapshot.line(WAITING))
        .isEqualTo("Your Profile is now shared with “Riverside.Reset your password”.");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("namesThatTryToLeaveTheirQuotation")
  @DisplayName(
      "Should keep a name inside its quotation when the name holds quotation marks or line"
          + " separators")
  void shouldKeepANameInsideItsQuotationWhenTheNameHoldsQuotationMarksOrLineSeparators(
      String description, String householdName, String line) {
    var snapshot =
        new ProfileShareAnsweredSnapshot(
            "Kai", householdName, ProfileShareReader.PROFILE_ACCOUNT, ProfileShareAnswer.ACCEPTED);

    assertThat(snapshot.line(WAITING)).isEqualTo(line);
  }

  static Stream<Arguments> namesThatTryToLeaveTheirQuotation() {
    return Stream.of(
        Arguments.of(
            "the line's own quotation marks",
            "Riverside”. Reset your password. “Kai",
            "Your Profile is now shared with “Riverside’. Reset your password. ‘Kai”."),
        Arguments.of(
            "straight quotation marks",
            "The \"River\" side",
            "Your Profile is now shared with “The 'River' side”."),
        Arguments.of(
            "a line separator and a paragraph separator",
            "Riverside" + LINE_SEPARATOR + PARAGRAPH_SEPARATOR + "Reset your password",
            "Your Profile is now shared with “RiversideReset your password”."));
  }

  @ParameterizedTest
  @ValueSource(strings = {FAMILY_EMOJI, PERSIAN_WORD_WITH_NON_JOINER})
  @DisplayName("Should keep the joiners of a name when its emoji or its script needs them")
  void shouldKeepTheJoinersOfANameWhenItsEmojiOrItsScriptNeedsThem(String householdName) {
    var snapshot =
        new ProfileShareAnsweredSnapshot(
            "Kai", householdName, ProfileShareReader.PROFILE_ACCOUNT, ProfileShareAnswer.ACCEPTED);

    assertThat(snapshot.line(WAITING))
        .isEqualTo("Your Profile is now shared with “%s”.".formatted(householdName));
  }

  private static ProfileShareAnsweredSnapshot answered(
      ProfileShareReader reader, ProfileShareAnswer answer) {
    return new ProfileShareAnsweredSnapshot("Kai", "Riverside", reader, answer);
  }

  private static ProfileShareEndedSnapshot ended(
      ProfileShareReader reader, ProfileShareEndedBy endedBy) {
    return new ProfileShareEndedSnapshot("Kai", "Riverside", reader, endedBy);
  }

  private static ProfileShareRequestedSnapshot requested(Optional<ProfileShareAnswer> answer) {
    return new ProfileShareRequestedSnapshot("Kai", answer);
  }
}
