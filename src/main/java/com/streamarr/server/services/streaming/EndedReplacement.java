package com.streamarr.server.services.streaming;

import java.util.Optional;

/**
 * A replacement that ended. {@code recovery} is the format attempt that recovers from a failure of
 * the replaced stream session, which a replacement that did not complete held back.
 */
record EndedReplacement(
    PendingReplacement replacement, Optional<FormatAttemptReservation> recovery) {}
