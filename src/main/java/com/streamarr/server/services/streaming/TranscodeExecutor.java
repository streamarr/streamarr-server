package com.streamarr.server.services.streaming;

public interface TranscodeExecutor
    extends ConnectedWorkers, JobAttemptControl, JobAttemptPauseCommands {}
