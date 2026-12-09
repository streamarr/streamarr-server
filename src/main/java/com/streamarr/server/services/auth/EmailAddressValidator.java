package com.streamarr.server.services.auth;

import java.util.Arrays;

/**
 * Validates an email address's format, not its deliverability, wherever one is stored or looked up.
 * A valid address is trimmed and keeps its case; every lookup ignores case.
 */
public final class EmailAddressValidator {

  private EmailAddressValidator() {}

  public static Result validate(String candidate) {
    if (candidate == null || candidate.isBlank()) {
      return new Blank();
    }

    var address = candidate.strip();
    if (!isPlausible(address)) {
      return new Malformed();
    }

    return new Valid(address);
  }

  /** Iterative checks, so a long domain costs no stack. */
  private static boolean isPlausible(String address) {
    var at = address.indexOf('@');
    if (at < 1 || at != address.lastIndexOf('@')) {
      return false;
    }

    if (address.chars().anyMatch(Character::isWhitespace)) {
      return false;
    }

    var labels = address.substring(at + 1).split("\\.", -1);
    return labels.length > 1 && Arrays.stream(labels).noneMatch(String::isEmpty);
  }

  public sealed interface Result permits Valid, Blank, Malformed {}

  /** The address with surrounding whitespace removed; case is preserved. */
  public record Valid(String address) implements Result {}

  public record Blank() implements Result {}

  public record Malformed() implements Result {}
}
