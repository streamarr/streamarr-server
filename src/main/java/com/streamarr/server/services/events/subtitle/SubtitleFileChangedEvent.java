package com.streamarr.server.services.events.subtitle;

import lombok.NonNull;

/** The file watcher saw a subtitle file appear, change or disappear. */
public record SubtitleFileChangedEvent(@NonNull String filepathUri) {}
