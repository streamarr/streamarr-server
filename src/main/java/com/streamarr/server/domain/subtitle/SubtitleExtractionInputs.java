package com.streamarr.server.domain.subtitle;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a subtitle extraction is asked to read: the media file's source snapshot, the subtitle
 * extraction version, every track in track number order, and each subtitle file's snapshot.
 */
@Builder
public record SubtitleExtractionInputs(
    @NonNull SourceFileSnapshot snapshot,
    int extractionVersion,
    @NonNull List<SubtitleExtractionTrack> tracks,
    @NonNull Map<URI, SourceFileSnapshot> subtitleFileSnapshots) {

  public SubtitleExtractionInputs {
    tracks =
        tracks.stream()
            .sorted(Comparator.comparingInt(SubtitleExtractionTrack::trackNumber))
            .toList();
    subtitleFileSnapshots = Map.copyOf(subtitleFileSnapshots);
  }

  // Lombok skips its own builder() because this one exists.
  public static SubtitleExtractionInputsBuilder builder() {
    return new SubtitleExtractionInputsBuilder().subtitleFileSnapshots(Map.of());
  }

  /**
   * The SHA-256 of these inputs as 64 lowercase hexadecimal digits. Equal inputs give the same
   * digest, and a change to any input gives another.
   */
  public String digest() {
    var hasher = Hashing.sha256().newHasher().putInt(extractionVersion);
    putSnapshot(hasher, snapshot);
    hasher.putInt(tracks.size());
    tracks.forEach(track -> putTrack(hasher, track));
    return hasher.hash().toString();
  }

  // Each variable-length value carries its length, so no two different inputs give the same
  // bytes.
  private void putTrack(Hasher hasher, SubtitleExtractionTrack track) {
    hasher.putInt(track.trackNumber());
    switch (track.source()) {
      case SubtitleTrackSource.InFileStream(var streamIndex) ->
          hasher.putByte((byte) 0).putInt(streamIndex);
      case SubtitleTrackSource.InFilePgsStream(var streamIndex) ->
          hasher.putByte((byte) 3).putInt(streamIndex);
      case SubtitleTrackSource.SubtitleFile(var uri) -> putSubtitleFile(hasher, uri);
      case SubtitleTrackSource.VideoStreamCaptions(var videoStreamIndex) ->
          hasher.putByte((byte) 2).putInt(videoStreamIndex);
    }

    hasher.putBoolean(track.languageTag().isPresent());
    track.languageTag().ifPresent(tag -> putString(hasher, tag));
    hasher.putBoolean(track.rightToLeft());
  }

  private void putSubtitleFile(Hasher hasher, URI uri) {
    putString(hasher.putByte((byte) 1), uri.toString());
    var fileSnapshot = Optional.ofNullable(subtitleFileSnapshots.get(uri));
    hasher.putBoolean(fileSnapshot.isPresent());
    fileSnapshot.ifPresent(present -> putSnapshot(hasher, present));
  }

  private static void putSnapshot(Hasher hasher, SourceFileSnapshot fileSnapshot) {
    hasher
        .putLong(fileSnapshot.size())
        .putLong(fileSnapshot.modifiedAt().getEpochSecond())
        .putInt(fileSnapshot.modifiedAt().getNano());
  }

  private static void putString(Hasher hasher, String value) {
    var encoded = value.getBytes(StandardCharsets.UTF_8);
    hasher.putInt(encoded.length).putBytes(encoded);
  }
}
