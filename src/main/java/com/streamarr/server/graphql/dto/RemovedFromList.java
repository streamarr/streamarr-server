package com.streamarr.server.graphql.dto;

import java.util.UUID;
import lombok.NonNull;

/** The item is not in the list now, even if it never was. Its edges carry this id in their node. */
public record RemovedFromList(@NonNull UUID nodeId) implements ListPlacement, KeyedPlacement {}
