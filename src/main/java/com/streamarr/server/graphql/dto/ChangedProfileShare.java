package com.streamarr.server.graphql.dto;

/** What a change left of a share: the share now, or its removal. */
public sealed interface ChangedProfileShare permits ProfileShareDetails, RemovedProfileShare {}
