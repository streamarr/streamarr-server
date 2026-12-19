package com.streamarr.server.services.streaming;

/**
 * Why a playback session did not start: the request's capability declaration is invalid, the first
 * stream session was refused, the named subtitle track is neither an image track nor extracted, or
 * another playback session already uses the playback session ID.
 */
public sealed interface StartPlaybackSessionRejection
    permits CapabilityDeclarationRejection,
        CreateStreamSessionRejection,
        StartPlaybackSessionRejection.SubtitleTrackNotExtracted,
        StartPlaybackSessionRejection.PlaybackSessionIdInUse {

  record SubtitleTrackNotExtracted() implements StartPlaybackSessionRejection {}

  record PlaybackSessionIdInUse() implements StartPlaybackSessionRejection {}
}
