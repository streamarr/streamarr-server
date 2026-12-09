package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.subtitle.RightToLeftScripts;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.probe.PersistedProbeReader;
import java.nio.file.FileSystem;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Reads what a media file's subtitle extraction reads from the media file's stored probe. */
@Service
@RequiredArgsConstructor
public class SubtitleExtractionInputsReader {

  private static final Set<String> TEXT_SUBTITLE_CODECS =
      Set.of("subrip", "ass", "ssa", "webvtt", "mov_text");

  private final PersistedProbeReader probes;
  private final FileSystem fileSystem;

  /**
   * The stored outcome's source snapshot, the current extraction version and each text subtitle
   * stream as a track numbered from 0 in stream order. Empty without a successful stored outcome.
   */
  public Optional<SubtitleExtractionInputs> inputsOf(UUID mediaFileId, String filepathUri) {
    var stored = probes.find(mediaFileId);
    if (stored.isEmpty()) {
      return Optional.empty();
    }

    var outcome = stored.get().outcome();
    if (!(outcome instanceof ProbeOutcome.Success success)) {
      return Optional.empty();
    }

    return Optional.of(
        SubtitleExtractionInputs.builder()
            .snapshot(stored.get().snapshot())
            .extractionVersion(SubtitleExtractionVersion.CURRENT)
            .tracks(tracksOf(success.streams()))
            .build());
  }

  private static List<SubtitleExtractionTrack> tracksOf(List<StreamInfo> streams) {
    var textStreams =
        streams.stream()
            .filter(SubtitleExtractionInputsReader::isTextSubtitle)
            .sorted(Comparator.comparingInt(StreamInfo::index))
            .toList();

    return IntStream.range(0, textStreams.size())
        .mapToObj(trackNumber -> trackOf(trackNumber, textStreams.get(trackNumber)))
        .toList();
  }

  private static boolean isTextSubtitle(StreamInfo stream) {
    return "subtitle".equals(stream.codecType())
        && stream.codec().filter(TEXT_SUBTITLE_CODECS::contains).isPresent();
  }

  private static SubtitleExtractionTrack trackOf(int trackNumber, StreamInfo stream) {
    return SubtitleExtractionTrack.builder()
        .trackNumber(trackNumber)
        .source(new SubtitleTrackSource.InFileStream(stream.index()))
        .languageTag(stream.language().flatMap(Language::ofFileCode).map(Language::tag))
        .rightToLeft(stream.language().map(RightToLeftScripts::isRightToLeft).orElse(false))
        .build();
  }
}
