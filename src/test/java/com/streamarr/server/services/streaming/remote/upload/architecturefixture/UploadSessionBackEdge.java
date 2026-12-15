package com.streamarr.server.services.streaming.remote.upload.architecturefixture;

import com.streamarr.server.services.streaming.remote.WorkerSessions;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportObserver;

public record UploadSessionBackEdge(WorkerSessions sessions, SubtitleReportObserver report) {}
