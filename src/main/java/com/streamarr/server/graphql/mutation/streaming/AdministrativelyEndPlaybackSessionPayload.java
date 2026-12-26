package com.streamarr.server.graphql.mutation.streaming;

import java.util.List;
import java.util.Optional;

public record AdministrativelyEndPlaybackSessionPayload(
    Optional<String> playbackSessionId, List<AdministrativelyEndPlaybackSessionError> userErrors) {}
