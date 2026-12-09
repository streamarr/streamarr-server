package com.streamarr.server.services.streaming;

import java.io.InputStream;
import java.nio.channels.FileChannel;
import lombok.NonNull;

/**
 * A file that a client's subtitle layer reads: an original document or a font, opened for one
 * request. Every read comes from the file opened then. The caller closes it when its answer ends.
 */
public final class SubtitleLayerFile implements AutoCloseable {

  private final FileChannel file;
  private final long length;

  SubtitleLayerFile(@NonNull FileChannel file, long length) {
    this.file = file;
    this.length = length;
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
    throw new UnsupportedOperationException("Not written yet");
  }

  /** Closes the file. Closing it again does nothing. */
  @Override
  public void close() {
    throw new UnsupportedOperationException("Not written yet");
  }
}
