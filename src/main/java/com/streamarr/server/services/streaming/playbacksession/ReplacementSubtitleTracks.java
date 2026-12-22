package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * The text tracks of a media file's stored subtitle extraction that a stream session does not serve
 * as subtitle renditions. A replacement stream session serves them (ADR 0097).
 */
@Service
@RequiredArgsConstructor
public class ReplacementSubtitleTracks {

  private final SubtitleRenditionSource subtitleRenditions;
  private final MediaFileRepository mediaFileRepository;

  /**
   * A stream session that started with no stored extraction lists the tracks of the one stored now.
   * One that named its extraction keeps it (ADR 0112): an HLS stream session serves each of its
   * text tracks, so it lists none, and a direct-play stream session serves none of them.
   */
  public List<SubtitleRendition> of(@NonNull StreamSession session) {
    var started = session.getSubtitles();
    if (started.attemptId().isEmpty()) {
      return mediaFileRepository
          .findById(session.getMediaFileId())
          .map(file -> subtitleRenditions.subtitlesOf(file, session.getMediaProbe()).renditions())
          .orElseGet(List::of);
    }

    if (session.getDelivery() == StreamDelivery.DIRECT_PLAY) {
      return started.renditions();
    }

    return List.of();
  }
}
