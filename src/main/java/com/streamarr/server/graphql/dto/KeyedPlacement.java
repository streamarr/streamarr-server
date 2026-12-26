package com.streamarr.server.graphql.dto;

/** Where a changed item is now in a list whose order key needs no further read to encode. */
public sealed interface KeyedPlacement permits KeyedEdge, RemovedFromList {}
