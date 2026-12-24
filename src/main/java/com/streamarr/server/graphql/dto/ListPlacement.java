package com.streamarr.server.graphql.dto;

/** Where a changed item is in a list now. */
public sealed interface ListPlacement permits OrderedEdge, RemovedFromList {}
