package com.streamarr.server.services.streaming.subtitle;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.PgsDocument;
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
import com.streamarr.server.domain.subtitle.SubtitleFileName;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
import com.streamarr.server.services.subtitle.SubtitleExtractionReader;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Names each extracted track of a stored subtitle extraction as a rendition of its subtitle group
 * (ADR 0114), with the media file's fonts and the SUP documents of its PGS tracks, which keep no
 * rendition. A failed track has no rendition; a damaged text track and one without cues do.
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
        .map(extraction -> subtitlesOf(extraction, mediaFile, probe))
        .orElseGet(StreamSessionSubtitles::none);
  }

  private StreamSessionSubtitles subtitlesOf(
      SubtitleExtraction extraction, MediaFile mediaFile, MediaProbe probe) {
    if (!(extraction.outcome()
        instanceof SubtitleExtractionOutcome.Extracted(var results, var fonts))) {
      return StreamSessionSubtitles.of(extraction.attemptId(), List.of());
    }

    return StreamSessionSubtitles.of(
            extraction.attemptId(), renditionsOf(results, mediaFile, probe))
        .withFonts(fonts)
        .withPgsDocuments(pgsDocumentsOf(results, probe));
  }

  // A PGS track keeps its SUP document in the attempt's folder, which the session names by number,
  // and a client finds the track by its position.
  private static List<PgsDocument> pgsDocumentsOf(
      List<SubtitleTrackResult> results, MediaProbe probe) {
    return results.stream()
        .filter(StoredSubtitleRenditions::holdsOriginalDocument)
        .flatMap(result -> pgsDocumentOf(result.track(), probe).stream())
        .toList();
  }

  private static boolean holdsOriginalDocument(SubtitleTrackResult result) {
    return result.outcome() instanceof SubtitleTrackOutcome.Extracted extracted
        && extracted.originalDocument().isPresent();
  }

  private static Optional<PgsDocument> pgsDocumentOf(
      SubtitleExtractionTrack track, MediaProbe probe) {
    if (!(track.source() instanceof SubtitleTrackSource.InFilePgsStream(var streamIndex))) {
      return Optional.empty();
    }

    var position = probe.subtitleTracksInStreamOrder().indexOf(probedStream(probe, streamIndex));
    return Optional.of(new PgsDocument(track.trackNumber(), position));
  }

  private List<SubtitleRendition> renditionsOf(
      List<SubtitleTrackResult> results, MediaFile mediaFile, MediaProbe probe) {
    var kept = keptTracks(results, mediaFile, probe);
    var names = RenditionNames.forSubtitleTracks(kept.stream().map(KeptTrack::stream).toList());
    var inFileTracks = probe.subtitleTracksInStreamOrder();
    var beyondTheProbe = tracksBeyondTheProbeOf(results);
    return IntStream.range(0, kept.size())
        .mapToObj(
            index ->
                renditionOf(
                    kept.get(index),
                    names.get(index),
                    positionOf(kept.get(index), inFileTracks, beyondTheProbe)))
        .toList();
  }

  private static List<SubtitleExtractionTrack> tracksBeyondTheProbeOf(
      List<SubtitleTrackResult> results) {
    return results.stream()
        .map(SubtitleTrackResult::track)
        .filter(track -> liesBeyondTheProbe(track.source()))
        .toList();
  }

  private static boolean liesBeyondTheProbe(SubtitleTrackSource source) {
    return switch (source) {
      case SubtitleTrackSource.InFileStream _, SubtitleTrackSource.InFilePgsStream _ -> false;
      case SubtitleTrackSource.VideoStreamCaptions _, SubtitleTrackSource.SubtitleFile _ -> true;
    };
  }

  // A video stream's captions and the subtitle files beside the media file follow every subtitle
  // track that the probe lists, in the extraction's order.
  private static int positionOf(
      KeptTrack kept, List<StreamInfo> inFileTracks, List<SubtitleExtractionTrack> beyondTheProbe) {
    return switch (kept.track().source()) {
      case SubtitleTrackSource.InFileStream _, SubtitleTrackSource.InFilePgsStream _ ->
          inFileTracks.indexOf(kept.stream());
      case SubtitleTrackSource.VideoStreamCaptions _, SubtitleTrackSource.SubtitleFile _ ->
          inFileTracks.size() + beyondTheProbe.indexOf(kept.track());
    };
  }

  private List<KeptTrack> keptTracks(
      List<SubtitleTrackResult> results, MediaFile mediaFile, MediaProbe probe) {
    return results.stream()
        .flatMap(result -> keptTrackOf(result, mediaFile, probe).stream())
        .toList();
  }

  // A track keeps its rendition when it extracted, and captions only with a cue: a broadcast can
  // send caption data without text.
  private static Optional<KeptTrack> keptTrackOf(
      SubtitleTrackResult result, MediaFile mediaFile, MediaProbe probe) {
    if (!(result.outcome() instanceof SubtitleTrackOutcome.Extracted extracted)) {
      return Optional.empty();
    }

    var track = result.track();
    var originalDocument = extracted.originalDocument();
    return switch (track.source()) {
      case SubtitleTrackSource.InFileStream(var streamIndex) ->
          Optional.of(new KeptTrack(track, probedStream(probe, streamIndex), originalDocument));
      case SubtitleTrackSource.SubtitleFile(var uri) ->
          Optional.of(new KeptTrack(track, subtitleFileStream(mediaFile, uri), originalDocument));
      case SubtitleTrackSource.VideoStreamCaptions _ when extracted.cueCount() > 0 ->
          Optional.of(new KeptTrack(track, captionsOf(track), originalDocument));
      case SubtitleTrackSource.InFilePgsStream _, SubtitleTrackSource.VideoStreamCaptions _ ->
          Optional.empty();
    };
  }

  // Captions serve the deaf and hard of hearing, in the language that the extraction gave them.
  private static StreamInfo captionsOf(SubtitleExtractionTrack track) {
    return StreamInfo.builder()
        .codecType("subtitle")
        .codec(Optional.of("eia_608"))
        .language(track.languageTag())
        .hearingImpaired(Optional.of(true))
        .build();
  }

  // The extraction read the probe's source snapshot, so the probe holds every stream it names.
  private static StreamInfo probedStream(MediaProbe probe, int streamIndex) {
    return probe.streams().stream()
        .filter(candidate -> candidate.index() == streamIndex)
        .findFirst()
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "The probe lacks stream " + streamIndex + ", which the extraction read"));
  }

  // The extraction listed the subtitle file because its name belongs to the media file, whose path
  // never changes. The name gives the track's format, language, title and flags.
  private static StreamInfo subtitleFileStream(MediaFile mediaFile, URI uri) {
    var fileName = FilepathCodec.filenameOf(uri.toString());
    var name =
        SubtitleFileName.belongingTo(FilepathCodec.filenameOf(mediaFile.getFilepathUri()), fileName)
            .orElseThrow();
    return StreamInfo.builder()
        .codecType("subtitle")
        .codec(SubtitleFileName.codecOf(fileName))
        .language(name.language())
        .title(name.title())
        .isDefault(name.isDefault())
        .forcedDisposition(name.isForced())
        .hearingImpaired(Optional.of(name.hearingImpaired()))
        .build();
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
        .videoStreamCaptions(
            kept.track().source() instanceof SubtitleTrackSource.VideoStreamCaptions)
        .build();
  }

  /**
   * One kept track with its probed stream, a stream that its subtitle file's name gives, or one for
   * its captions, and the format of its original document when the extraction wrote one.
   */
  private record KeptTrack(
      SubtitleExtractionTrack track,
      StreamInfo stream,
      Optional<OriginalDocumentFormat> originalDocument) {}
}
