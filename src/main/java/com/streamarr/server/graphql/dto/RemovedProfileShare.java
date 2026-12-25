package com.streamarr.server.graphql.dto;

import java.util.UUID;
import lombok.NonNull;

/** The share was deleted, for example with its Profile or its Household. */
public record RemovedProfileShare(@NonNull UUID shareId) implements ChangedProfileShare {}
