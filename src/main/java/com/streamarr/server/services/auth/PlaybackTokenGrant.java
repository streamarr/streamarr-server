package com.streamarr.server.services.auth;

import java.time.Duration;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * The stream session that a playback token opens, the Profile that owns it, and the token's life.
 */
@Builder
public record PlaybackTokenGrant(
    @NonNull UUID streamSessionId, @NonNull UUID ownerProfileId, @NonNull Duration validity) {}
