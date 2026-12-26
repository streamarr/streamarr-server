package com.streamarr.server.graphql.mutation.sharing;

import com.streamarr.server.graphql.mutation.MutationError;

/**
 * The {@code DeclineProfileShareError} union; record names are the schema type names DGS resolves
 * by.
 */
public sealed interface DeclineProfileShareError extends MutationError
    permits ShareNotFoundError, ShareRequestNotPendingError {}
