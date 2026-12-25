package com.streamarr.server.graphql.dataloaders;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.UUID;

public record LibraryItemCountLoaderKey(AuthenticatedIdentity viewer, UUID libraryId) {}
