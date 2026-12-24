package com.streamarr.server.graphql.dto;

import java.util.UUID;
import lombok.NonNull;

/** The list does not hold the item whose edges carry {@code nodeId} as their node's id. */
public record NotInList(@NonNull UUID nodeId) implements ListPlacement {}
