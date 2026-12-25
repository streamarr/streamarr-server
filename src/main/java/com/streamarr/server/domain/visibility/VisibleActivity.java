package com.streamarr.server.domain.visibility;

import java.util.UUID;
import lombok.NonNull;

/** What one Profile watched, as far as the policy of the Profile that asks shows the titles. */
public record VisibleActivity(
    @NonNull UUID profileId, @NonNull ContentVisibilityPolicy visibility) {}
