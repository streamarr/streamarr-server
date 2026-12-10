package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.RenditionLanguage;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.subtitle.RightToLeftScripts;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.subtitle.SubtitleFileName;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.PersistedProbeReader;
import com.streamarr.server.services.subtitle.FolderEntries.FolderEntry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Reads what a media file's subtitle extraction reads: its stored probe and the subtitle files
 * beside it.
 */
@Service
@RequiredArgsConstructor
public class SubtitleExtractionInputsReader {

  private static final String PGS_SUBTITLE_CODEC = "hdmv_pgs_subtitle";

  private final PersistedProbeReader probes;
  private final FileSystem fileSystem;

  /**
   * A track for each text and PGS subtitle stream in stream order, then for a video stream's
   * captions, then for each subtitle file beside the media file in name order, soft links left out.
   * Empty without a successful stored outcome.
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

    var streams = inStreamOrder(success.streams());
    var captionedVideo =
        streams.stream().filter(SubtitleExtractionInputsReader::carriesCaptions).findFirst();
    var tracks = new ArrayList<>(subtitleTracksOf(streams));
    if (captionedVideo.isPresent()) {
      tracks.add(captionTrackOf(tracks.size(), captionedVideo.get(), streams));
    }

    var subtitleFiles = subtitleFilesBeside(filepathUri);
    for (var subtitleFile : subtitleFiles) {
      tracks.add(trackOf(tracks.size(), subtitleFile));
    }

    return Optional.of(
        SubtitleExtractionInputs.builder()
            .snapshot(stored.get().snapshot())
            .extractionVersion(versionOf(tracks, captionedVideo.isPresent()))
            .tracks(tracks)
            .subtitleFileSnapshots(
                subtitleFiles.stream()
                    .collect(
                        Collectors.toUnmodifiableMap(
                            SubtitleFileBeside::uri, SubtitleFileBeside::snapshot)))
            .build());
  }

  private static List<StreamInfo> inStreamOrder(List<StreamInfo> streams) {
    return streams.stream().sorted(Comparator.comparingInt(StreamInfo::index)).toList();
  }

  private static List<SubtitleExtractionTrack> subtitleTracksOf(List<StreamInfo> streams) {
    var subtitleStreams =
        streams.stream().filter(SubtitleExtractionInputsReader::isSubtitle).toList();
    return IntStream.range(0, subtitleStreams.size())
        .mapToObj(trackNumber -> trackOf(trackNumber, subtitleStreams.get(trackNumber)))
        .toList();
  }

  // Version 3 when a listed track reads a PGS stream, else 2 with captions, else 1.
  private static int versionOf(List<SubtitleExtractionTrack> tracks, boolean hasCaptions) {
    if (tracks.stream()
        .anyMatch(track -> track.source() instanceof SubtitleTrackSource.InFilePgsStream)) {
      return SubtitleExtractionVersion.PGS_TRACKS;
    }

    if (hasCaptions) {
      return SubtitleExtractionVersion.CAPTIONS;
    }

    return SubtitleExtractionVersion.TEXT_SUBTITLES;
  }

  private static boolean carriesCaptions(StreamInfo stream) {
    return stream.captionData() == Presence.PRESENT;
  }

  // CEA-608 states no language and writes left to right. The track takes the language that a
  // rendition of the video stream would name, else that of the default or the first audio stream.
  private static SubtitleExtractionTrack captionTrackOf(
      int trackNumber, StreamInfo video, List<StreamInfo> streams) {
    var audio = streams.stream().filter(stream -> "audio".equals(stream.codecType())).toList();
    var spoken =
        audio.stream()
            .filter(StreamInfo::isDefault)
            .findFirst()
            .or(() -> audio.stream().findFirst());
    return SubtitleExtractionTrack.builder()
        .trackNumber(trackNumber)
        .source(new SubtitleTrackSource.VideoStreamCaptions(video.index()))
        .languageTag(
            renditionLanguageOf(video)
                .or(() -> spoken.flatMap(SubtitleExtractionInputsReader::renditionLanguageOf)))
        .rightToLeft(false)
        .build();
  }

  private static Optional<String> renditionLanguageOf(StreamInfo stream) {
    return RenditionLanguage.of(stream).map(RenditionLanguage::tag);
  }

  private List<SubtitleFileBeside> subtitleFilesBeside(String mediaFileUri) {
    var mediaFileName = FolderEntries.utf8NameOf(mediaFileUri);
    if (mediaFileName.isEmpty()) {
      return List.of();
    }

    return FolderEntries.beside(FilepathCodec.decode(fileSystem, mediaFileUri)).stream()
        .flatMap(entry -> subtitleFileBeside(mediaFileName.get(), entry).stream())
        .toList();
  }

  private static Optional<SubtitleFileBeside> subtitleFileBeside(
      String mediaFileName, FolderEntry entry) {
    var name = SubtitleFileName.belongingTo(mediaFileName, entry.name());
    if (name.isEmpty()) {
      return Optional.empty();
    }

    return regularFileSnapshotOf(entry.path())
        .map(
            snapshot ->
                new SubtitleFileBeside(URI.create(entry.filepathUri()), name.get(), snapshot));
  }

  private static Optional<SourceFileSnapshot> regularFileSnapshotOf(Path entry) {
    try {
      var attributes =
          Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attributes.isRegularFile()) {
        return Optional.empty();
      }

      return Optional.of(SourceFileSnapshot.of(attributes));
    } catch (NoSuchFileException _) {
      return Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static SubtitleExtractionTrack trackOf(int trackNumber, StreamInfo stream) {
    if (isPgsSubtitle(stream)) {
      return pgsTrackOf(trackNumber, stream);
    }

    return textTrackOf(trackNumber, stream);
  }

  // A PGS track has no lines to wrap, so its language never marks it right to left.
  private static SubtitleExtractionTrack pgsTrackOf(int trackNumber, StreamInfo stream) {
    return SubtitleExtractionTrack.builder()
        .trackNumber(trackNumber)
        .source(new SubtitleTrackSource.InFilePgsStream(stream.index()))
        .languageTag(languageTagOf(stream))
        .rightToLeft(false)
        .build();
  }

  private static SubtitleExtractionTrack textTrackOf(int trackNumber, StreamInfo stream) {
    return SubtitleExtractionTrack.builder()
        .trackNumber(trackNumber)
        .source(new SubtitleTrackSource.InFileStream(stream.index()))
        .languageTag(languageTagOf(stream))
        .rightToLeft(stream.language().map(RightToLeftScripts::isRightToLeft).orElse(false))
        .build();
  }

  private static Optional<String> languageTagOf(StreamInfo stream) {
    return stream.language().flatMap(Language::ofFileCode).map(Language::tag);
  }

  private static boolean isSubtitle(StreamInfo stream) {
    return stream.isTextSubtitle() || isPgsSubtitle(stream);
  }

  private static boolean isPgsSubtitle(StreamInfo stream) {
    return "subtitle".equals(stream.codecType())
        && stream.codec().filter(PGS_SUBTITLE_CODEC::equals).isPresent();
  }

  private static SubtitleExtractionTrack trackOf(int trackNumber, SubtitleFileBeside file) {
    var language = file.name().language();
    return SubtitleExtractionTrack.builder()
        .trackNumber(trackNumber)
        .source(new SubtitleTrackSource.SubtitleFile(file.uri()))
        .languageTag(language.flatMap(Language::ofFileCode).map(Language::tag))
        .rightToLeft(language.map(RightToLeftScripts::isRightToLeft).orElse(false))
        .build();
  }

  private record SubtitleFileBeside(URI uri, SubtitleFileName name, SourceFileSnapshot snapshot) {}
}
