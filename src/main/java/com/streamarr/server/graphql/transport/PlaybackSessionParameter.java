package com.streamarr.server.graphql.transport;

import lombok.NonNull;

/** The ps query parameter of a GraphQL request, which names a playback session (ADR 0119). */
record PlaybackSessionParameter(@NonNull String value) {}
