package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.RenditionLanguage;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.RenditionNames;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.subtitle.SubtitleExtractionReader;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Names each extracted text track of a stored subtitle extraction as a rendition of its subtitle
 * group (ADR 0114), with the media file's fonts. A failed track has no rendition; a damaged track
 * and a track without cues do.
 */
@Service
@RequiredArgsConstructor
public class StoredSubtitleRenditions implements SubtitleRenditionSource {

  private final SubtitleExtractionReader extractions;

  @Override
  public StreamSessionSubtitles subtitlesOf(MediaFile mediaFile, MediaProbe probe) {
    return probe
        .sourceSnapshot()
        .flatMap(snapshot -> extractions.findCurrent(mediaFile.getId(), snapshot))
        .map(extraction -> subtitlesOf(extraction, probe))
        .orElseGet(StreamSessionSubtitles::none);
  }

  private StreamSessionSubtitles subtitlesOf(SubtitleExtraction extraction, MediaProbe probe) {
    if (!(extraction.outcome()
        instanceof SubtitleExtractionOutcome.Extracted(var results, var fonts))) {
      return StreamSessionSubtitles.of(extraction.attemptId(), List.of());
    }

    return StreamSessionSubtitles.of(extraction.attemptId(), renditionsOf(results, probe))
        .withFonts(fonts);
  }

  private List<SubtitleRendition> renditionsOf(
      List<SubtitleTrackResult> results, MediaProbe probe) {
    var kept = keptTracks(results, probe);
    var names = RenditionNames.forSubtitleTracks(kept.stream().map(KeptTrack::stream).toList());
    var ordered = probe.subtitleTracksInStreamOrder();
    return IntStream.range(0, kept.size())
        .mapToObj(
            index ->
                renditionOf(
                    kept.get(index), names.get(index), ordered.indexOf(kept.get(index).stream())))
        .toList();
  }

  // A track keeps its rendition when it extracted. A subtitle file beside the media file has no
  // rendition yet (#60).
  private List<KeptTrack> keptTracks(List<SubtitleTrackResult> results, MediaProbe probe) {
    return results.stream().flatMap(result -> keptTrackOf(result, probe).stream()).toList();
  }

  private Optional<KeptTrack> keptTrackOf(SubtitleTrackResult result, MediaProbe probe) {
    if (!(result.outcome() instanceof SubtitleTrackOutcome.Extracted extracted)) {
      return Optional.empty();
    }

    var track = result.track();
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
    return Optional.of(new KeptTrack(track, stream, extracted.originalDocument()));
  }

  private static SubtitleRendition renditionOf(KeptTrack kept, RenditionName name, int position) {
    return SubtitleRendition.builder()
        .trackNumber(kept.track().trackNumber())
        .position(position)
        .name(name)
        .originalDocument(kept.originalDocument())
        .languageTag(RenditionLanguage.of(kept.stream()).map(RenditionLanguage::tag))
        .forced(kept.stream().isForced())
        .isDefault(kept.stream().isDefault())
        .build();
  }

  /**
   * One kept track with the stream of the probe that its subtitle stream index names, and the
   * format of its original document when the extraction wrote one.
   */
  private record KeptTrack(
      SubtitleExtractionTrack track,
      StreamInfo stream,
      Optional<OriginalDocumentFormat> originalDocument) {}
}
