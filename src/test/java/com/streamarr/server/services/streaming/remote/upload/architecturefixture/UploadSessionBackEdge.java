package com.streamarr.server.services.streaming.remote.upload.architecturefixture;

import com.streamarr.server.services.streaming.remote.WorkerSessionServer;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportObserver;

public record UploadSessionBackEdge(WorkerSessionServer session, SubtitleReportObserver report) {}
