package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.regex.Pattern;
import lombok.NonNull;

/**
 * The name a track writes for itself, and the marks that name holds (ADR 0043). The title,
 * stripped, is the written name when it is not blank. Otherwise the handler name, stripped, is the
 * written name when it is not blank and not generic. The marks are whole words, whatever the case.
 */
final class WrittenNames {

  private static final int MARK_FLAGS =
      Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;

  private static final Pattern COMMENTARY =
      Pattern.compile("\\b(commentary|commentaire|kommentar|comentario|commento)\\b", MARK_FLAGS);

  private static final Pattern AUDIO_DESCRIPTION =
      Pattern.compile(
          "\\b(audio description|descriptive|described|dvs|visually impaired)\\b", MARK_FLAGS);

  private static final Pattern SDH = Pattern.compile("\\b(SDH|CC|HoH)\\b", MARK_FLAGS);

  private WrittenNames() {}

  static Optional<String> writtenName(@NonNull StreamInfo stream) {
    var title = stream.title().map(String::strip).filter(name -> !name.isEmpty());
    if (title.isPresent()) {
      return title;
    }

    return stream
        .handlerName()
        .map(String::strip)
        .filter(name -> !name.isEmpty() && !HandlerNames.isGeneric(name));
  }

  static boolean isCommentary(@NonNull String name) {
    return COMMENTARY.matcher(name).find();
  }

  static boolean isAudioDescription(@NonNull String name) {
    return AUDIO_DESCRIPTION.matcher(name).find();
  }

  static boolean isSdh(@NonNull String name) {
    return SDH.matcher(name).find();
  }
}
