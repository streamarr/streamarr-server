package com.streamarr.server.graphql.dto;

import java.util.UUID;
import lombok.NonNull;

/** A committed change of one item of a list that belongs to a Profile, as the schema shows it. */
public record ProfileListChange(@NonNull UUID profileId, @NonNull KeyedPlacement placement) {}
