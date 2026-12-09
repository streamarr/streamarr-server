package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.RenditionLanguage;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.RenditionNames;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.subtitle.SubtitleExtractionReader;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Names each extracted text track of a stored subtitle extraction as a rendition of its subtitle
 * group (ADR 0114). A failed track has no rendition; a damaged track and a track without cues do.
 */
@Service
@RequiredArgsConstructor
public class StoredSubtitleRenditions implements SubtitleRenditionSource {

  private final SubtitleExtractionReader extractions;

  @Override
  public StreamSessionSubtitles subtitlesOf(UUID mediaFileId, MediaProbe probe) {
    return probe
        .sourceSnapshot()
        .flatMap(snapshot -> extractions.findCurrent(mediaFileId, snapshot))
        .map(
            extraction ->
                StreamSessionSubtitles.of(extraction.attemptId(), renditionsOf(extraction, probe)))
        .orElseGet(StreamSessionSubtitles::none);
  }

  private List<SubtitleRendition> renditionsOf(SubtitleExtraction extraction, MediaProbe probe) {
    if (!(extraction.outcome() instanceof SubtitleExtractionOutcome.Extracted(var results, _))) {
      return List.of();
    }

    var kept = keptTracks(results, probe);
    var names = RenditionNames.forSubtitleTracks(kept.stream().map(KeptTrack::stream).toList());
    return IntStream.range(0, kept.size())
        .mapToObj(index -> renditionOf(kept.get(index), names.get(index)))
        .toList();
  }

  // A track keeps its rendition when it extracted. A subtitle file beside the media file has no
  // rendition yet (#60).
  private List<KeptTrack> keptTracks(List<SubtitleTrackResult> results, MediaProbe probe) {
    return results.stream()
        .filter(result -> result.outcome() instanceof SubtitleTrackOutcome.Extracted)
        .flatMap(result -> keptTrackOf(result.track(), probe).stream())
        .toList();
  }

  private Optional<KeptTrack> keptTrackOf(SubtitleExtractionTrack track, MediaProbe probe) {
    if (!(track.source() instanceof SubtitleTrackSource.InFileStream(var streamIndex))) {
      return Optional.empty();
    }

    // The extraction read the probe's source snapshot, so the probe holds every stream it names.
    var stream =
        probe.streams().stream()
            .filter(candidate -> candidate.index() == streamIndex)
            .findFirst()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "The probe lacks stream " + streamIndex + ", which the extraction read"));
    return Optional.of(new KeptTrack(track, stream));
  }

  private static SubtitleRendition renditionOf(KeptTrack kept, RenditionName name) {
    return SubtitleRendition.builder()
        .trackNumber(kept.track().trackNumber())
        .name(name)
        .languageTag(RenditionLanguage.of(kept.stream()).map(RenditionLanguage::tag))
        .forced(kept.stream().isForced())
        .isDefault(kept.stream().isDefault())
        .build();
  }

  /** One kept track with the stream of the probe that its subtitle stream index names. */
  private record KeptTrack(SubtitleExtractionTrack track, StreamInfo stream) {}
}
