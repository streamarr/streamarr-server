package com.streamarr.server.repositories.auth;

import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/** The transfer whose shares and sessions are locked before it changes them. */
@Builder
public record AccountTransferLockCommand(
    @NonNull UUID accountId,
    @NonNull UUID personalProfileId,
    @NonNull UUID sourceHouseholdId,
    @NonNull UUID destinationHouseholdId,
    @NonNull SourceHouseholdAccess sourceHouseholdAccess) {}
