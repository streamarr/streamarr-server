package com.streamarr.server.services.streaming;

import java.util.UUID;

// A track switch whose new stream session has not stored its first media segment. The switch
// returns to the earlier choice when that stream session fails before it does (ADR 0106).
record StartingTrackSwitch(UUID streamId, ChosenTrack track, TrackChoice earlier) {}
