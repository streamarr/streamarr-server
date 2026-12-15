package com.streamarr.server.services.streaming.remote.subtitle.architecturefixture;

import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadCalls;

public record SubtitleSessionBackEdge(WorkerSessions sessions, SegmentUploadCalls uploads) {}
