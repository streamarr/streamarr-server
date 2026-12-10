package com.streamarr.server.graphql.dto;

/** A track switch whose new stream session failed before its first media segment (ADR 0106). */
public record TrackSwitchFailureDto(String track, String message) {}
