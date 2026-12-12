package com.streamarr.server.services.streaming.remote.variant.architecturefixture;

import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;

public record VariantUsingProbe(RemoteFfprobeService probe) {}
