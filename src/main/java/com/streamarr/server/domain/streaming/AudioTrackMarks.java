package com.streamarr.server.domain.streaming;

import lombok.NonNull;

/**
 * The marks that an audio track's written name gives it when no disposition does (ADR 0043): a
 * whole word of the name, whatever its case, marks a commentary or an audio description. The
 * written name is the title, or the handler name when the title is blank, unless the handler name
 * is generic, such as "SoundHandler".
 */
public final class AudioTrackMarks {

  private AudioTrackMarks() {}

  public static boolean isNamedCommentaryOrAudioDescription(@NonNull StreamInfo stream) {
    return WrittenNames.writtenName(stream)
        .filter(name -> WrittenNames.isCommentary(name) || WrittenNames.isAudioDescription(name))
        .isPresent();
  }
}
