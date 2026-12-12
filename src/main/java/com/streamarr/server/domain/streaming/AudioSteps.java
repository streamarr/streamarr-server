package com.streamarr.server.domain.streaming;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.ToLongFunction;
import lombok.NonNull;

/**
 * The audio that a stream session can deliver in place of its audio decision under a maximum
 * bitrate, highest first (ADR 0050). The first step is the session's audio as the audio decision
 * chose it. Each later step is an encode that counts less than every step before it.
 */
public record AudioSteps(@NonNull List<AudioDecision> highestFirst) {

  private static final List<Long> EAC3_MULTICHANNEL_BITRATES =
      List.of(640_000L, 448_000L, 384_000L);
  private static final List<Long> AC3_MULTICHANNEL_BITRATES = List.of(448_000L, 384_000L);
  // Apple's HLS Authoring Specification rate for AAC 5.1, item 2.9, for each full-band channel.
  private static final long AAC_BITRATE_PER_FULL_BAND_CHANNEL = 64_000L;
  // The stereo and mono steps stop at 96 kb/s: at 64 kb/s, a downmix limited to -3 dBTP decoded
  // above 0 dBTP from FFmpeg's AAC encoder more often than at any higher step.
  private static final List<Long> STEREO_BITRATES = List.of(128_000L, 96_000L);
  private static final long MONO_BITRATE = 96_000L;
  private static final int STEREO = 2;
  private static final Set<String> CODECS_WITH_STEPS = Set.of("eac3", "ac3", "aac");
  // 5.1 and 7.1 carry one low-frequency channel beside their full-band channels.
  private static final int LAYOUT_WITH_LOW_FREQUENCY_CHANNEL = 6;

  public AudioSteps {
    if (highestFirst.isEmpty()) {
      throw new IllegalArgumentException("Audio steps need the session's audio");
    }

    highestFirst = List.copyOf(highestFirst);
  }

  /**
   * The candidates below the session's audio (ADR 0050's step track): the multichannel steps of its
   * E-AC-3, AC-3 or AAC encode, or else of the encode the server would choose, highest first with a
   * copied codec first at a tie, then AAC stereo steps, or one AAC mono step for a mono track.
   */
  public static Candidates below(
      @NonNull AudioDecision sessionAudio,
      @NonNull AudioTrackChannels track,
      @NonNull ClientCapabilityDeclaration declaration) {
    if (sessionAudio.mode() == AudioMode.NONE) {
      return new Candidates(List.of(sessionAudio));
    }

    var stepped = withinTheEncode(sessionAudio, track);
    var candidates = new ArrayList<AudioDecision>();
    candidates.add(sessionAudio);
    candidates.addAll(multichannelSteps(sessionAudio, declaration, stepped));
    candidates.addAll(downmixSteps(HlsAudioEncodes.aacForTrack(declaration, stepped)));
    return new Candidates(candidates);
  }

  // A step never raises the channels of the audio it steps from (#503), so an encode with fewer
  // channels than its track, such as a FLAC, ALAC or Opus encode under its entry's maximum, steps
  // as a track of its own layout.
  private static AudioTrackChannels withinTheEncode(
      AudioDecision sessionAudio, AudioTrackChannels track) {
    if (sessionAudio.mode() != AudioMode.TRANSCODE || sessionAudio.channels() >= track.count()) {
      return track;
    }

    return new AudioTrackChannels(
        sessionAudio.channels(), sessionAudio.channelLayout().map(ChannelLayout::getFfmpegName));
  }

  /**
   * The encode at the highest of its own codec's bitrates for its channels that is at or below the
   * bitrate, or at the lowest of them when none is (ADR 0050).
   */
  public static AudioDecision cappedAt(@NonNull AudioDecision encode, long bitrate) {
    var candidates = new ArrayList<AudioDecision>();
    candidates.add(encode);
    candidates.addAll(multichannelSteps(encode));
    if ("aac".equals(encode.codec()) && encode.channels() <= STEREO) {
      candidates.addAll(downmixSteps(encode));
    }

    var ownSteps =
        candidates.stream()
            .sorted(Comparator.comparingLong(AudioDecision::bitrate).reversed())
            .toList();
    return ownSteps.stream()
        .filter(step -> step.bitrate() <= bitrate)
        .findFirst()
        .orElse(ownSteps.getLast());
  }

  /** The stream session's audio as the audio decision chose it. */
  public AudioDecision sessionAudio() {
    return highestFirst.getFirst();
  }

  /** The step with the lowest bitrate. */
  public AudioDecision lowest() {
    return highestFirst.getLast();
  }

  // The sort is stable, so the copied codec's step stays ahead of an equal-bitrate step of the
  // server's encode, which then no longer counts.
  private static List<AudioDecision> multichannelSteps(
      AudioDecision sessionAudio,
      ClientCapabilityDeclaration declaration,
      AudioTrackChannels track) {
    return encodesToStep(sessionAudio, declaration, track).stream()
        .flatMap(encode -> multichannelSteps(encode).stream())
        .sorted(Comparator.comparingLong(AudioDecision::bitrate).reversed())
        .toList();
  }

  // A FLAC, ALAC or Opus encode has no steps of its own, so it steps through the server's encode.
  private static List<AudioDecision> encodesToStep(
      AudioDecision sessionAudio,
      ClientCapabilityDeclaration declaration,
      AudioTrackChannels track) {
    if (sessionAudio.mode() == AudioMode.TRANSCODE
        && CODECS_WITH_STEPS.contains(sessionAudio.codec())) {
      return List.of(sessionAudio);
    }

    var encodes = new ArrayList<AudioDecision>();
    if (sessionAudio.mode() == AudioMode.COPY) {
      HlsAudioEncodes.multichannelEncode(declaration, sessionAudio.codec(), track)
          .ifPresent(encodes::add);
    }

    encodes.add(HlsAudioEncodes.forTrack(declaration, track));
    return encodes;
  }

  private static List<AudioDecision> multichannelSteps(AudioDecision encode) {
    if (encode.channels() <= STEREO) {
      return List.of();
    }

    return switch (encode.codec()) {
      case "eac3" -> atBitrates(encode, EAC3_MULTICHANNEL_BITRATES);
      case "ac3" -> atBitrates(encode, AC3_MULTICHANNEL_BITRATES);
      default -> aacMultichannelSteps(encode);
    };
  }

  private static List<AudioDecision> atBitrates(AudioDecision encode, List<Long> bitrates) {
    return bitrates.stream().map(bitrate -> encode.toBuilder().bitrate(bitrate).build()).toList();
  }

  private static List<AudioDecision> aacMultichannelSteps(AudioDecision encode) {
    return List.of(
        encode.toBuilder()
            .bitrate(AAC_BITRATE_PER_FULL_BAND_CHANNEL * fullBandChannels(encode.channels()))
            .build());
  }

  private static int fullBandChannels(int channels) {
    if (channels >= LAYOUT_WITH_LOW_FREQUENCY_CHANNEL) {
      return channels - 1;
    }

    return channels;
  }

  private static List<AudioDecision> downmixSteps(AudioDecision aac) {
    var bitrates = aac.channels() < STEREO ? List.of(MONO_BITRATE) : STEREO_BITRATES;
    return bitrates.stream().map(bitrate -> aac.toBuilder().bitrate(bitrate).build()).toList();
  }

  public record Candidates(@NonNull List<AudioDecision> choices) {
    public Candidates {
      choices = List.copyOf(choices);
    }

    /** Keep the first choice and each cheaper step, counting the rendition's framing (ADR 0116). */
    public AudioSteps countedBy(@NonNull ToLongFunction<AudioDecision> cost) {
      var steps = new ArrayList<AudioDecision>();
      var lastCost = 0L;
      for (var candidate : choices) {
        var count = cost.applyAsLong(candidate);
        if (!steps.isEmpty() && count >= lastCost) {
          continue;
        }

        steps.add(candidate);
        lastCost = count;
      }

      return new AudioSteps(steps);
    }
  }
}
