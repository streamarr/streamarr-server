package com.streamarr.server.services.streaming.playbacksession;

import java.util.Optional;
import java.util.UUID;

/** What the service ends and starts once a switch's stream session beside the replaced one ends. */
sealed interface EndedReplacement {

  /**
   * The switch's stream session became current, so {@code replacedId} ends. {@code continuation}
   * continues its encode in software when its hardware encoder failed as it started (ADR 0100).
   */
  record Completed(UUID replacedId, Optional<FormatAttemptReservation> continuation)
      implements EndedReplacement {}

  /**
   * The switch's stream session ends. {@code recovery} recovers from a failure of the replaced
   * stream session that the switch held back.
   */
  record Abandoned(UUID streamSessionId, Optional<FormatAttemptReservation> recovery)
      implements EndedReplacement {}
}
