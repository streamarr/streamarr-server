package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.subtitle.RightToLeftScripts;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.subtitle.SubtitleFileName;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.PersistedProbeReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Reads what a media file's subtitle extraction reads: its stored probe and the subtitle files
 * beside it.
 */
@Service
@RequiredArgsConstructor
public class SubtitleExtractionInputsReader {

  private static final Set<String> TEXT_SUBTITLE_CODECS =
      Set.of("subrip", "ass", "ssa", "webvtt", "mov_text");

  private final PersistedProbeReader probes;
  private final FileSystem fileSystem;

  /**
   * The stored outcome's source snapshot, the current extraction version, and a track for each text
   * subtitle stream in stream order, then each subtitle file beside the media file in name order.
   * Empty without a successful stored outcome. A subtitle file that is a soft link is left out.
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

    var textStreams = textStreamsOf(success.streams());
    var subtitleFiles = subtitleFilesBeside(FilepathCodec.decode(fileSystem, filepathUri));
    var tracks =
        Stream.concat(
                IntStream.range(0, textStreams.size())
                    .mapToObj(trackNumber -> trackOf(trackNumber, textStreams.get(trackNumber))),
                IntStream.range(0, subtitleFiles.size())
                    .mapToObj(
                        index -> trackOf(textStreams.size() + index, subtitleFiles.get(index))))
            .toList();
    return Optional.of(
        SubtitleExtractionInputs.builder()
            .snapshot(stored.get().snapshot())
            .extractionVersion(SubtitleExtractionVersion.CURRENT)
            .tracks(tracks)
            .subtitleFileSnapshots(
                subtitleFiles.stream()
                    .collect(
                        Collectors.toUnmodifiableMap(
                            SubtitleFileBeside::uri, SubtitleFileBeside::snapshot)))
            .build());
  }

  private static List<StreamInfo> textStreamsOf(List<StreamInfo> streams) {
    return streams.stream()
        .filter(SubtitleExtractionInputsReader::isTextSubtitle)
        .sorted(Comparator.comparingInt(StreamInfo::index))
        .toList();
  }

  private static List<SubtitleFileBeside> subtitleFilesBeside(Path mediaFile) {
    return FolderEntries.beside(mediaFile).stream()
        .flatMap(entry -> subtitleFileBeside(mediaFile, entry).stream())
        .toList();
  }

  private static Optional<SubtitleFileBeside> subtitleFileBeside(Path mediaFile, Path entry) {
    var uri = FilepathCodec.encode(entry);
    var name =
        utf8NameOf(uri)
            .flatMap(
                entryName ->
                    SubtitleFileName.belongingTo(mediaFile.getFileName().toString(), entryName));
    if (name.isEmpty()) {
      return Optional.empty();
    }

    return regularFileSnapshotOf(entry)
        .map(snapshot -> new SubtitleFileBeside(URI.create(uri), name.get(), snapshot));
  }

  // The worker contract names a file in UTF-8, so a file whose name is not valid UTF-8 is no
  // track.
  private static Optional<String> utf8NameOf(String filepathUri) {
    try {
      return Optional.of(FilepathCodec.filenameOf(filepathUri));
    } catch (IllegalArgumentException _) {
      return Optional.empty();
    }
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
