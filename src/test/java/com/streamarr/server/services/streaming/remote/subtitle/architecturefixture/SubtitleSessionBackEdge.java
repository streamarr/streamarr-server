package com.streamarr.server.services.streaming.remote.subtitle.architecturefixture;

import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadCalls;

public record SubtitleSessionBackEdge(WorkerSessionServer session, SegmentUploadCalls uploads) {}
