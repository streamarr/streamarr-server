package com.streamarr.server.domain.subtitle;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a subtitle extraction is asked to read: the media file's source snapshot, the subtitle
 * extraction version and every text track, in track number order.
 */
@Builder
public record SubtitleExtractionInputs(
    @NonNull SourceFileSnapshot snapshot,
    int extractionVersion,
    @NonNull List<SubtitleExtractionTrack> tracks) {

  public SubtitleExtractionInputs {
    tracks =
        tracks.stream()
            .sorted(Comparator.comparingInt(SubtitleExtractionTrack::trackNumber))
            .toList();
  }

  /**
   * The SHA-256 of these inputs as 64 lowercase hexadecimal digits. Equal inputs give the same
   * digest, and a change to any input gives another.
   */
  public String digest() {
    var bytes = new ByteArrayOutputStream();
    try (var data = new DataOutputStream(bytes)) {
      data.writeInt(extractionVersion);
      data.writeLong(snapshot.size());
      data.writeLong(snapshot.modifiedAt().getEpochSecond());
      data.writeInt(snapshot.modifiedAt().getNano());
      data.writeInt(tracks.size());
      for (var track : tracks) {
        writeTrack(data, track);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    return HexFormat.of().formatHex(sha256().digest(bytes.toByteArray()));
  }

  // Each variable-length value carries its length, so no two different inputs write the same
  // bytes.
  private static void writeTrack(DataOutputStream data, SubtitleExtractionTrack track)
      throws IOException {
    data.writeInt(track.trackNumber());
    switch (track.source()) {
      case SubtitleTrackSource.InFileStream(var streamIndex) -> {
        data.writeByte(0);
        data.writeInt(streamIndex);
      }
      case SubtitleTrackSource.SubtitleFile(var uri) -> {
        data.writeByte(1);
        writeString(data, uri.toString());
      }
    }

    data.writeBoolean(track.languageTag().isPresent());
    if (track.languageTag().isPresent()) {
      writeString(data, track.languageTag().get());
    }

    data.writeBoolean(track.rightToLeft());
  }

  private static void writeString(DataOutputStream data, String value) throws IOException {
    var encoded = value.getBytes(StandardCharsets.UTF_8);
    data.writeInt(encoded.length);
    data.write(encoded);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("Every Java platform provides SHA-256", e);
    }
  }
}
