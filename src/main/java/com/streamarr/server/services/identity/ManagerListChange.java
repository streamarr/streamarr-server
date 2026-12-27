package com.streamarr.server.services.identity;

import com.streamarr.server.domain.pagination.Row;
import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * One committed change of a list of a Profile's managers or manager invitations, as a reader may
 * read it: the changed item's row in the list now, or no row once the list does not hold it.
 */
public record ManagerListChange<T>(
    @NonNull UUID profileId, @NonNull UUID itemId, @NonNull Optional<Row<T>> row) {}
