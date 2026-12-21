package com.streamarr.server.services.streaming.subtitle;

import com.streamarr.server.services.streaming.directplay.BoundedFileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import lombok.NonNull;

/**
 * A file that a client's subtitle layer reads: an original document or a font, opened for one
 * request. Every read comes from the file opened then. The caller closes it when its answer ends.
 */
public final class SubtitleLayerFile implements AutoCloseable {

  private final FileChannel file;
  private final long length;

  private SubtitleLayerFile(FileChannel file, long length) {
    this.file = file;
    this.length = length;
  }

  // Takes the opened file, and closes it when its length cannot be read.
  static SubtitleLayerFile of(@NonNull FileChannel file) {
    try {
      return new SubtitleLayerFile(file, file.size());
    } catch (IOException e) {
      closeQuietly(file);
      throw new UncheckedIOException("Failed to read the length of an opened subtitle file", e);
    }
  }

  /** The file's length when it was opened. */
  public long length() {
    return length;
  }

  /**
   * A stream over the opened file from its first byte to its length at open. Each stream keeps its
   * own position, and closing one leaves the file open for the next.
   */
  public InputStream newInputStream() {
    return new BoundedFileInputStream(length, file::read);
  }

  /** Closes the file. Closing it again does nothing. */
  @Override
  public void close() {
    closeQuietly(file);
  }

  private static void closeQuietly(FileChannel file) {
    try {
      file.close();
    } catch (IOException _) {
      // The file was opened for reading alone, so a failed close loses nothing.
    }
  }
}
