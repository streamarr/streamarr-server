package com.streamarr.server.services.identity;

/**
 * Which names an Account, a Profile or a Household may have. Other people see them, and invitations
 * and Notifications store copies, so the length has a limit.
 */
public final class NameRule {

  public static final int MAXIMUM_LENGTH = 100;

  private NameRule() {}

  static boolean accepts(String name) {
    if (name == null || name.isBlank()) {
      return false;
    }

    var given = name.strip();
    return given.codePointCount(0, given.length()) <= MAXIMUM_LENGTH;
  }
}
