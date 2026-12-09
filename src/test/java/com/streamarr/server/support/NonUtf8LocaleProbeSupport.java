package com.streamarr.server.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * Prints every value as base64 of its UTF-8 bytes: under an ASCII locale {@code System.out} would
 * turn the U+FFFD characters the probes observe into question marks.
 */
public final class NonUtf8LocaleProbeSupport {

  private NonUtf8LocaleProbeSupport() {}

  public static Path firstRegularFileUnder(Path root) throws IOException {
    try (var entries = Files.walk(root)) {
      return entries.filter(Files::isRegularFile).findFirst().orElseThrow();
    }
  }

  public static void report(String key, String value) {
    System.out.println(
        key + "=" + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
  }
}
