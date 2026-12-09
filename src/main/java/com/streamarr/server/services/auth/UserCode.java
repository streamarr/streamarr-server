package com.streamarr.server.services.auth;

import com.streamarr.server.exceptions.InvalidUserCodeException;
import java.util.Locale;

/**
 * RFC 8628 §6.1's twenty-consonant alphabet: no code spells a word or holds 0/O or 1/I. The grouped
 * display form ({@code BCDF-GHJK}) differs from the wire and storage form ({@code BCDFGHJK}).
 */
public final class UserCode {

  static final String ALPHABET = "BCDFGHJKLMNPQRSTVWXZ";
  static final int LENGTH = 8;

  private static final int GROUP_SIZE = 4;

  private UserCode() {}

  /**
   * Accepts either case, hyphens, spaces, and surrounding whitespace. Returns a validated uppercase
   * code.
   */
  public static String normalize(String typed) {
    if (typed == null) {
      throw new InvalidUserCodeException();
    }

    var normalized = typed.replace("-", "").replace(" ", "").strip().toUpperCase(Locale.ROOT);
    requireValid(normalized);

    return normalized;
  }

  /** Groups a normalized code for display: {@code BCDFGHJK} becomes {@code BCDF-GHJK}. */
  public static String forDisplay(String normalized) {
    var groups = new StringBuilder();
    for (var start = 0; start < normalized.length(); start += GROUP_SIZE) {
      if (start > 0) {
        groups.append('-');
      }
      groups.append(normalized, start, Math.min(start + GROUP_SIZE, normalized.length()));
    }
    return groups.toString();
  }

  private static void requireValid(String normalized) {
    if (normalized.length() != LENGTH) {
      throw new InvalidUserCodeException();
    }
    if (!normalized.chars().allMatch(character -> ALPHABET.indexOf(character) >= 0)) {
      throw new InvalidUserCodeException();
    }
  }
}
