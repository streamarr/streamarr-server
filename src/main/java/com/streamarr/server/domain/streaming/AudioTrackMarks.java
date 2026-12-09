package com.streamarr.server.domain.streaming;

import lombok.NonNull;

/**
 * The commentary, audio description and music and effects marks that a track's written name gives
 * by a whole word in any case, when no disposition does (ADR 0043). The written name is the title,
 * or else a handler name that is not generic, such as "SoundHandler".
 */
public final class AudioTrackMarks {

  private AudioTrackMarks() {}

  public static boolean isNamedCommentaryOrAudioDescription(@NonNull StreamInfo stream) {
    return WrittenNames.writtenName(stream)
        .filter(name -> WrittenNames.isCommentary(name) || WrittenNames.isAudioDescription(name))
        .isPresent();
  }

  public static boolean isNamedMusicAndEffects(@NonNull StreamInfo stream) {
    return WrittenNames.writtenName(stream).filter(WrittenNames::isMusicAndEffects).isPresent();
  }

  /**
   * The music and effects mark: the clean-effects disposition, or the written name's word when no
   * disposition marks the track (ADR 0114).
   */
  public static boolean isMusicAndEffects(@NonNull StreamInfo stream) {
    return stream.audioProperties().filter(AudioStreamProperties::cleanEffects).isPresent()
        || (!hasMarkingDisposition(stream) && isNamedMusicAndEffects(stream));
  }

  /** Whether a disposition marks the track, so that no word of its written name does (ADR 0114). */
  public static boolean hasMarkingDisposition(@NonNull StreamInfo stream) {
    return stream.comment().orElse(false)
        || stream
            .audioProperties()
            .filter(
                properties ->
                    properties.visualImpaired()
                        || properties.descriptions()
                        || properties.cleanEffects())
            .isPresent();
  }
}
