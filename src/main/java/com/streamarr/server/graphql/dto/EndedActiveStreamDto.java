package com.streamarr.server.graphql.dto;

public record EndedActiveStreamDto(String playbackSessionId) implements ActiveStreamChangeDto {}
