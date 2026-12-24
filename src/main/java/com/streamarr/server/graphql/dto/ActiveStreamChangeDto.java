package com.streamarr.server.graphql.dto;

/** What a change left of an active stream: the stream now, or its end. */
public sealed interface ActiveStreamChangeDto permits ActiveStreamDto, EndedActiveStreamDto {
  String playbackSessionId();
}
