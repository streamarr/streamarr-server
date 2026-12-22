package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * A playback session as the server instance that holds it publishes each change, with the authority
 * that owns it and the text tracks that a replacement stream session can serve.
 */
@Builder
public record PlaybackSessionChange(
    @NonNull PlaybackAuthority owner,
    @NonNull PlaybackSessionDetails details,
    @NonNull List<StreamSessionDetails.ReplacementSubtitleTrack> replacementSubtitleTracks) {}
