package com.streamarr.server.domain.subtitle;

import lombok.NonNull;

/** Whether a subtitle extraction delivered a font of the media file (ADR 0112). */
public sealed interface SubtitleFontOutcome {

  record Delivered(long lengthBytes) implements SubtitleFontOutcome {}

  record Failed(@NonNull SubtitleFontFailureReason reason) implements SubtitleFontOutcome {}
}
