package com.streamarr.server.services.events.notification;

import com.streamarr.server.domain.notification.RequestResolution;
import java.util.Optional;

/** The words the Notifications' lines share. */
final class NotificationLines {

  private NotificationLines() {}

  /**
   * A name a person chose, in quotation marks and without its control and format characters, so it
   * cannot pass for the line's own words or reorder them.
   */
  static String quoted(String name) {
    var printable = new StringBuilder();
    name.codePoints()
        .filter(codePoint ->
            switch (Character.getType(codePoint)) {
              case Character.CONTROL, Character.FORMAT -> false;
              default -> true;
            })
        .forEach(printable::appendCodePoint);
    return "“" + printable + "”";
  }

  /** The shared Profile in a sentence: the reader's own, or one it knows by name. */
  static String profileAsKnownTo(ProfileShareReader reader, String profileName) {
    return switch (reader) {
      case PROFILE_ACCOUNT -> "your Profile";
      case PROFILE_MANAGER, HOUSEHOLD_ADMIN -> "the Profile " + quoted(profileName);
    };
  }

  /** The Household a Profile is shared with in a sentence: the reader's own, or one by name. */
  static String householdAsKnownTo(ProfileShareReader reader, String householdName) {
    return switch (reader) {
      case HOUSEHOLD_ADMIN -> "your Household";
      case PROFILE_ACCOUNT, PROFILE_MANAGER -> quoted(householdName);
    };
  }

  /** How an offer's answer reads; a Household declines an offer it rejects. */
  static String answered(ProfileShareAnswer answer) {
    return switch (answer) {
      case ACCEPTED -> "accepted";
      case REJECTED -> "declined";
    };
  }

  /** How the invited Account's answer to an invitation to manage a Profile reads. */
  static String answered(ProfileManagerInvitationAnswer answer) {
    return switch (answer) {
      case ACCEPTED -> "accepted";
      case DECLINED -> "declined";
    };
  }

  /**
   * How the request about a subject resolved, after the words that name the subject: decided with
   * the answer, which reads as decided while it is unknown, canceled, or expired.
   */
  static String resolved(String subject, RequestResolution resolution, Optional<String> answer) {
    return switch (resolution) {
      case DECIDED -> "%s was %s.".formatted(subject, answer.orElse("decided"));
      case WITHDRAWN -> "%s was canceled.".formatted(subject);
      case EXPIRED -> "%s expired.".formatted(subject);
    };
  }
}
