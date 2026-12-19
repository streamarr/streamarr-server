package com.streamarr.server.graphql.dataloaders;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.pagination.PageRequest;
import java.util.UUID;

public record LibraryOperationHistoryLoaderKey(
    AuthenticatedIdentity identity, UUID libraryId, PageRequest request) {}
