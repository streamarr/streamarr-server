package com.streamarr.server.domain.streaming;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import lombok.NonNull;

/**
 * The ranking that picks a stream session's default track (ADR 0043): within the chosen track's
 * language, the candidate whose delivery is best plays as the default track, and the file's default
 * track wins a tie within a delivery class.
 */
public final class DefaultTrackRanking {

  private static final int LOSSLESS_COPY = 1;
  private static final int FLAC_ENCODE_OF_A_LOSSLESS_TRACK = 2;
  private static final int LOSSY_COPY_KEEPS_ENOUGH_CHANNELS = 3;
  private static final int LOSSY_ENCODE = 4;
  private static final int OTHER_LOSSY_COPY = 5;
  private static final int NO_AUDIO = 6;

  private static final String FLAC = "flac";
  private static final String TRUE_HD = "truehd";
  private static final String EAC3 = "eac3";

  private DefaultTrackRanking() {}

  /**
   * A candidate's audio track and the delivery the server gives that track as the default track.
   */
  public record DefaultTrackCandidate(@NonNull StreamInfo track, @NonNull AudioDecision delivery) {}

  /**
   * The track that plays as the stream session's default track: the best candidate's track, or,
   * when the best candidate is a FLAC encode of a TrueHD track that carries Dolby Atmos, the first
   * candidate in the ranked order whose track is a copied E-AC-3 track carrying Dolby Atmos, when
   * one exists.
   */
  public static StreamInfo best(
      @NonNull List<DefaultTrackCandidate> candidates,
      @NonNull Optional<StreamInfo> fileDefaultTrack) {
    var ranked = rankedCandidates(candidates, fileDefaultTrack);
    var best = ranked.getFirst();
    if (!isFlacEncodeOfTrueHdCarryingAtmos(best)) {
      return best.track();
    }

    return ranked.stream()
        .filter(DefaultTrackRanking::isCopiedEac3CarryingAtmos)
        .findFirst()
        .map(DefaultTrackCandidate::track)
        .orElse(best.track());
  }

  private static List<DefaultTrackCandidate> rankedCandidates(
      List<DefaultTrackCandidate> candidates, Optional<StreamInfo> fileDefaultTrack) {
    var lossyEncodeChannelMaximum = lossyEncodeChannelMaximum(candidates);
    return candidates.stream()
        .sorted(rankedBy(lossyEncodeChannelMaximum, fileDefaultTrack))
        .toList();
  }

  private static OptionalInt lossyEncodeChannelMaximum(List<DefaultTrackCandidate> candidates) {
    return candidates.stream()
        .filter(DefaultTrackRanking::isLossyEncode)
        .mapToInt(candidate -> candidate.delivery().channels())
        .max();
  }

  private static boolean isLossyEncode(DefaultTrackCandidate candidate) {
    return candidate.delivery().mode() == AudioMode.TRANSCODE
        && !isFlacEncodeOfLosslessTrack(candidate);
  }

  private static boolean isFlacEncodeOfLosslessTrack(DefaultTrackCandidate candidate) {
    return FLAC.equals(candidate.delivery().codec())
        && AudioTrackFormat.isLossless(candidate.track());
  }

  private static int deliveryClass(
      DefaultTrackCandidate candidate, OptionalInt lossyEncodeChannelMaximum) {
    return switch (candidate.delivery().mode()) {
      case COPY -> copyClass(candidate, lossyEncodeChannelMaximum);
      case TRANSCODE -> transcodeClass(candidate);
      case NONE -> NO_AUDIO;
    };
  }

  private static int copyClass(
      DefaultTrackCandidate candidate, OptionalInt lossyEncodeChannelMaximum) {
    if (AudioTrackFormat.isLossless(candidate.track())) {
      return LOSSLESS_COPY;
    }

    if (lossyEncodeChannelMaximum.isEmpty()
        || candidate.delivery().channels() >= lossyEncodeChannelMaximum.getAsInt()) {
      return LOSSY_COPY_KEEPS_ENOUGH_CHANNELS;
    }

    return OTHER_LOSSY_COPY;
  }

  private static int transcodeClass(DefaultTrackCandidate candidate) {
    if (isFlacEncodeOfLosslessTrack(candidate)) {
      return FLAC_ENCODE_OF_A_LOSSLESS_TRACK;
    }

    return LOSSY_ENCODE;
  }

  private static Comparator<DefaultTrackCandidate> rankedBy(
      OptionalInt lossyEncodeChannelMaximum, Optional<StreamInfo> fileDefaultTrack) {
    return Comparator.comparingInt(
            (DefaultTrackCandidate candidate) ->
                deliveryClass(candidate, lossyEncodeChannelMaximum))
        .thenComparingInt(candidate -> isFileDefault(fileDefaultTrack, candidate) ? 0 : 1)
        .thenComparing(candidate -> channelCount(candidate.track()), Comparator.reverseOrder())
        .thenComparingInt(candidate -> candidate.track().index());
  }

  private static boolean isFileDefault(
      Optional<StreamInfo> fileDefaultTrack, DefaultTrackCandidate candidate) {
    return fileDefaultTrack.map(track -> track.equals(candidate.track())).orElse(false);
  }

  private static int channelCount(StreamInfo track) {
    return track.channels().orElse(0);
  }

  private static boolean isFlacEncodeOfTrueHdCarryingAtmos(DefaultTrackCandidate candidate) {
    return TRUE_HD.equals(candidate.track().codec().orElse(""))
        && AudioTrackFormat.carriesDolbyAtmos(candidate.track())
        && candidate.delivery().mode() == AudioMode.TRANSCODE
        && FLAC.equals(candidate.delivery().codec());
  }

  private static boolean isCopiedEac3CarryingAtmos(DefaultTrackCandidate candidate) {
    return EAC3.equals(candidate.track().codec().orElse(""))
        && AudioTrackFormat.carriesDolbyAtmos(candidate.track())
        && candidate.delivery().mode() == AudioMode.COPY;
  }
}
