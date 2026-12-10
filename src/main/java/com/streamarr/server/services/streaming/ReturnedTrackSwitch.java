package com.streamarr.server.services.streaming;

import java.util.UUID;

// A switch that returned to the earlier track after its new stream session failed (ADR 0106).
record ReturnedTrackSwitch(UUID attemptStreamId, SwitchedTrack track) {}
