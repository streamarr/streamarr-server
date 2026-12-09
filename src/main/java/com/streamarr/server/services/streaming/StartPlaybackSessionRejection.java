package com.streamarr.server.services.streaming;

/**
 * Why a playback session did not start: the request's capability declaration is invalid, the first
 * stream session was refused, or the named subtitle track is neither an image track nor extracted.
 */
public sealed interface StartPlaybackSessionRejection
    permits CapabilityDeclarationRejection,
        CreateStreamSessionRejection,
        StartPlaybackSessionRejection.SubtitleTrackNotExtracted {

  record SubtitleTrackNotExtracted() implements StartPlaybackSessionRejection {}
}
