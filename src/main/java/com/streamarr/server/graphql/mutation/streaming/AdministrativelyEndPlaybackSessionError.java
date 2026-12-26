package com.streamarr.server.graphql.mutation.streaming;

import com.streamarr.server.graphql.mutation.InputMutationError;
import java.util.List;

public sealed interface AdministrativelyEndPlaybackSessionError extends InputMutationError {

  record InvalidIdError(String message, List<String> inputPath)
      implements AdministrativelyEndPlaybackSessionError {}
}
