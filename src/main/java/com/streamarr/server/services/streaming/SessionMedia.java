package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import java.util.Optional;

/** The probe with the stream session's audio, its subtitles and its starting subtitle rendition. */
record SessionMedia(
    MediaProbe probe,
    StreamSessionSubtitles subtitles,
    Optional<SubtitleRendition> startingSubtitleRendition) {}
