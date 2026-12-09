package com.streamarr.server.domain.subtitle;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a subtitle extraction is asked to read: the media file's source snapshot, the subtitle
 * extraction version, every text track in track number order, and each subtitle file's snapshot.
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
    var hasher =
        Hashing.sha256()
            .newHasher()
            .putInt(extractionVersion)
            .putLong(snapshot.size())
            .putLong(snapshot.modifiedAt().getEpochSecond())
            .putInt(snapshot.modifiedAt().getNano())
            .putInt(tracks.size());
    tracks.forEach(track -> putTrack(hasher, track));
    return hasher.hash().toString();
  }

  // Each variable-length value carries its length, so no two different inputs give the same
  // bytes.
  private static void putTrack(Hasher hasher, SubtitleExtractionTrack track) {
    hasher.putInt(track.trackNumber());
    switch (track.source()) {
      case SubtitleTrackSource.InFileStream(var streamIndex) ->
          hasher.putByte((byte) 0).putInt(streamIndex);
      case SubtitleTrackSource.SubtitleFile(var uri) ->
          putString(hasher.putByte((byte) 1), uri.toString());
    }

    hasher.putBoolean(track.languageTag().isPresent());
    track.languageTag().ifPresent(tag -> putString(hasher, tag));
    hasher.putBoolean(track.rightToLeft());
  }

  private static void putString(Hasher hasher, String value) {
    var encoded = value.getBytes(StandardCharsets.UTF_8);
    hasher.putInt(encoded.length).putBytes(encoded);
  }
}
