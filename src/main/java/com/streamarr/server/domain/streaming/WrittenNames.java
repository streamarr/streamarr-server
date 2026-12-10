package com.streamarr.server.domain.streaming;

import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;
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

  private static final Pattern MUSIC_AND_EFFECTS =
      Pattern.compile("\\b(music and effects|music & effects|m&e)\\b", MARK_FLAGS);

  private static final Pattern SDH = Pattern.compile("\\b(SDH|CC|HoH)\\b", MARK_FLAGS);

  private static final Pattern FORCED = Pattern.compile("\\bforced\\b", MARK_FLAGS);

  private static final Pattern NEGATED_FORCED =
      Pattern.compile("\\b(?:no|non|not)[\\s\\p{Pd}]+forced\\b", MARK_FLAGS);

  private WrittenNames() {}

  static Optional<String> writtenName(@NonNull StreamInfo stream) {
    return writtenTitle(stream).or(() -> writtenHandlerName(stream));
  }

  // Unlike the other marks, an SDH word in the handler name counts even when a title names the
  // track.
  static boolean hasSdhWord(@NonNull StreamInfo stream) {
    return Stream.of(writtenTitle(stream), writtenHandlerName(stream))
        .flatMap(Optional::stream)
        .anyMatch(name -> SDH.matcher(name).find());
  }

  static boolean isCommentary(@NonNull String name) {
    return COMMENTARY.matcher(name).find();
  }

  // A negated forced word marks nothing (ADR 0114), yet a plain forced word in the same name does.
  static boolean isForced(@NonNull String name) {
    return FORCED.matcher(NEGATED_FORCED.matcher(name).replaceAll(" ")).find();
  }

  static boolean isAudioDescription(@NonNull String name) {
    return AUDIO_DESCRIPTION.matcher(name).find();
  }

  static boolean isMusicAndEffects(@NonNull String name) {
    return MUSIC_AND_EFFECTS.matcher(name).find();
  }

  private static Optional<String> writtenTitle(StreamInfo stream) {
    return stream.title().map(String::strip).filter(title -> !title.isEmpty());
  }

  private static Optional<String> writtenHandlerName(StreamInfo stream) {
    return stream
        .handlerName()
        .map(String::strip)
        .filter(name -> !name.isEmpty() && !HandlerNames.isGeneric(name));
  }
}
