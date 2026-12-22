package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import java.util.Optional;
import lombok.Builder;

/**
 * The probe with the stream session's audio, its subtitles, its starting subtitle rendition, the
 * track it counts as selected, the subtitle mode that applies to its choice and the mode once
 * subtitles are off.
 */
@Builder
public record SessionMedia(
    MediaProbe probe,
    StreamSessionSubtitles subtitles,
    Optional<SubtitleRendition> startingSubtitleRendition,
    Optional<StreamInfo> selectedSubtitle,
    SubtitlePreferenceMode subtitleMode,
    SubtitlePreferenceMode subtitleModeAfterOff) {

  @FunctionalInterface
  public interface Chooser {
    SessionMedia chooseFor(CreateStreamSessionCommand command, MediaFile file, MediaProbe probe);
  }
}
