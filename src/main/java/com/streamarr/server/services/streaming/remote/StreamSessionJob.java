package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.transcode.v1.VariantJob;
import lombok.NonNull;

/** A variant's job with the registration of its stream session, which the worker does not learn. */
public record StreamSessionJob(
    @NonNull StreamSessionRegistration registration, @NonNull VariantJob job) {}
