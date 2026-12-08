package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.properties.SubtitleProperties;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.Optional;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Stores subtitle documents and fonts on disk under {@code subtitle.storage-path}, one folder per
 * subtitle extraction attempt inside one folder per media file. Files never live in PostgreSQL.
 */
@Component
public class SubtitleDocumentStore {

  private final Path root;

  public SubtitleDocumentStore(@NonNull SubtitleProperties properties) {
    this.root = Path.of(properties.storagePath());
  }

  /**
   * Creates the file in the attempt's folder and opens it for writing. Throws {@link
   * java.io.UncheckedIOException} when the attempt already wrote the file or the file cannot be
   * created. The caller closes the stream.
   */
  public OutputStream create(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
    throw new UnsupportedOperationException("Not implemented yet: " + root);
  }

  /**
   * Opens the attempt's file for reading, or answers empty when the attempt's folder holds no such
   * file. The caller closes the stream.
   */
  public Optional<InputStream> open(SubtitleAttemptFolder folder, SubtitleAttemptFile file) {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  /**
   * Whether the folder of the extraction's attempt holds the WebVTT document of every extracted
   * track, the original document of every extracted track that names one, and every delivered font.
   * A failed track, a failed font and a failed extraction need no file.
   */
  public boolean holdsEveryFile(SubtitleExtraction extraction) {
    throw new UnsupportedOperationException("Not implemented yet");
  }

  /**
   * Deletes the attempt's folder with every file in it, without following a symbolic link. Does
   * nothing when the folder does not exist, and leaves the media file's other attempts alone.
   */
  public void deleteAttempt(SubtitleAttemptFolder folder) {
    throw new UnsupportedOperationException("Not implemented yet");
  }
}
