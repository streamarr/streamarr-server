package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import lombok.NonNull;

/** An open playback session that this server instance holds, and the authority that owns it. */
public record HeldPlaybackSession(
    @NonNull PlaybackAuthority owner, @NonNull PlaybackSessionSnapshot snapshot) {}
