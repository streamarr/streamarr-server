package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.regex.Pattern;
import lombok.NonNull;

/**
 * The name a track writes for itself, and the marks that name holds (ADR 0043). The title is the
 * written name; without a title, the handler name is. The marks are whole words, whatever the case.
 */
final class WrittenNames {

  private static final int MARK_FLAGS =
      Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;

  private static final Pattern COMMENTARY =
      Pattern.compile("\\b(commentary|commentaire|kommentar|comentario|commento)\\b", MARK_FLAGS);

  private static final Pattern AUDIO_DESCRIPTION =
      Pattern.compile(
          "\\b(audio description|descriptive|described|dvs|visually impaired)\\b", MARK_FLAGS);

  private WrittenNames() {}

  static Optional<String> writtenName(@NonNull StreamInfo stream) {
    return stream.title().or(stream::handlerName);
  }

  static boolean isCommentary(@NonNull String name) {
    return COMMENTARY.matcher(name).find();
  }

  static boolean isAudioDescription(@NonNull String name) {
    return AUDIO_DESCRIPTION.matcher(name).find();
  }
}
