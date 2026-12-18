package com.streamarr.server.fixtures;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * The JetStream subject on which the library watcher reports a change to a path, computed as {@code
 * docs/architecture.adoc} defines it for the library watcher.
 */
public final class LibraryFileSubject {

  private LibraryFileSubject() {}

  public static String of(UUID libraryId, byte[] path) {
    return "streamarr.library.files." + libraryId + "." + pathHash(path);
  }

  /** The lowercase hexadecimal SHA-256 digest of the path's bytes. */
  public static String pathHash(byte[] path) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(path));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("Every Java runtime provides SHA-256.", e);
    }
  }
}
