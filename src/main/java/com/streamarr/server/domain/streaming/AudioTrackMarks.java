package com.streamarr.server.domain.streaming;

import lombok.NonNull;

/**
 * The marks that an audio track's name gives it when no disposition does (ADR 0043): its title, or
 * its handler name when it has no title, marks a commentary or an audio description by a whole
 * word, whatever the case. A generic handler name, such as "SoundHandler", holds none of these
 * words.
 */
public final class AudioTrackMarks {

  private AudioTrackMarks() {}

  public static boolean isNamedCommentaryOrAudioDescription(@NonNull StreamInfo stream) {
    return WrittenNames.writtenName(stream)
        .filter(name -> WrittenNames.isCommentary(name) || WrittenNames.isAudioDescription(name))
        .isPresent();
  }
}
