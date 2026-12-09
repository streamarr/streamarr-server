package com.streamarr.server.domain.streaming;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.stream.Collectors;
import lombok.NonNull;

/**
 * The audio encodes that HLS delivery makes for a track, from the audio capability entries for HLS
 * of a client capability declaration (ADR 0043, ADR 0049).
 */
public final class HlsAudioEncodes {

  // A multichannel encode prefers the first of these codecs that keeps more than two channels.
  private static final List<String> MULTICHANNEL_ENCODE_PREFERENCE = List.of("eac3", "ac3", "aac");
  private static final List<ChannelLayout> SIDE_SURROUND_LAYOUTS =
      List.of(
          ChannelLayout.MONO,
          ChannelLayout.STEREO,
          ChannelLayout.FIVE_POINT_ZERO_SIDE,
          ChannelLayout.FIVE_POINT_ONE_SIDE);
  // Each encoder's own layout for each channel count that it writes (ADR 0050). FFmpeg's AC-3 and
  // E-AC-3 encoders stop at 5.1, and an AAC encode has at most six channels.
  private static final Map<String, List<ChannelLayout>> ENCODER_LAYOUTS =
      Map.of(
          "aac",
          List.of(
              ChannelLayout.MONO,
              ChannelLayout.STEREO,
              ChannelLayout.FIVE_POINT_ZERO,
              ChannelLayout.FIVE_POINT_ONE),
          "ac3",
          SIDE_SURROUND_LAYOUTS,
          "eac3",
          SIDE_SURROUND_LAYOUTS);
  private static final List<ChannelLayout> AC3_THREE_AND_FOUR_CHANNEL_LAYOUTS =
      List.of(
          ChannelLayout.TWO_POINT_ONE,
          ChannelLayout.THREE_POINT_ZERO,
          ChannelLayout.FOUR_POINT_ZERO,
          ChannelLayout.QUAD,
          ChannelLayout.QUAD_SIDE);
  // The 3- and 4-channel layouts that each encoder carries exactly (ADR 0050). FFmpeg writes AAC
  // 2.1 and quad as channel configuration 0, which Chromium refuses, and AVFoundation misplaces
  // AC-3 and E-AC-3 3.0(back) and 3.1.
  private static final Map<String, List<ChannelLayout>> THREE_AND_FOUR_CHANNEL_LAYOUTS =
      Map.of(
          "aac",
          List.of(ChannelLayout.THREE_POINT_ZERO, ChannelLayout.FOUR_POINT_ZERO),
          "ac3",
          AC3_THREE_AND_FOUR_CHANNEL_LAYOUTS,
          "eac3",
          AC3_THREE_AND_FOUR_CHANNEL_LAYOUTS);
  private static final String SEVEN_POINT_ZERO = "7.0";
  private static final String FLAC = "flac";
  private static final String ALAC = "alac";
  private static final String OPUS = "opus";
  private static final int MONO = 1;
  private static final int STEREO = 2;
  private static final int FOUR_CHANNELS = 4;
  private static final int FIVE_POINT_ZERO = 5;
  private static final int FIVE_POINT_ONE = 6;
  private static final int SEVEN_CHANNELS = 7;
  // A 7.0 track has no low-frequency channel, so AAC, AC-3 and E-AC-3 encode it in 5.0: its four
  // surrounds fold into one pair (ADR 0050).
  private static final int SEVEN_POINT_ZERO_ENCODE_CHANNELS = FIVE_POINT_ZERO;
  // FFmpeg's ALAC and Opus encoders write one layout for each channel count they carry (ADR 0105).
  // ALAC's 7.1(wide) holds front-of-centre channels, not a second surround pair (#503).
  private static final SpeakerKeepingLayouts ALAC_LAYOUTS =
      SpeakerKeepingLayouts.of(
          List.of(
              ChannelLayout.MONO,
              ChannelLayout.STEREO,
              ChannelLayout.THREE_POINT_ZERO,
              ChannelLayout.FOUR_POINT_ZERO,
              ChannelLayout.FIVE_POINT_ZERO,
              ChannelLayout.FIVE_POINT_ONE,
              ChannelLayout.SIX_POINT_ONE_BACK,
              ChannelLayout.SEVEN_POINT_ONE_WIDE));
  private static final List<ChannelLayout> OPUS_LAYOUTS =
      List.of(
          ChannelLayout.MONO,
          ChannelLayout.STEREO,
          ChannelLayout.THREE_POINT_ZERO,
          ChannelLayout.QUAD,
          ChannelLayout.FIVE_POINT_ZERO,
          ChannelLayout.FIVE_POINT_ONE,
          ChannelLayout.SIX_POINT_ONE,
          ChannelLayout.SEVEN_POINT_ONE);
  // The 3- and 4-channel layouts that FFmpeg's Opus encoder carries exactly (ADR 0105); a track of
  // another 3- or 4-channel layout encodes in stereo.
  private static final List<ChannelLayout> OPUS_THREE_AND_FOUR_CHANNEL_LAYOUTS =
      List.of(ChannelLayout.THREE_POINT_ZERO, ChannelLayout.QUAD);

  private HlsAudioEncodes() {}

  /**
   * The most channels that the declaration's audio capability entries for HLS accept for the codec,
   * by its probed name, or empty when no such entry names it. Several entries for one codec each
   * accept up to their own maximum, so the codec accepts up to the largest of them.
   */
  public static OptionalInt channelMaximum(
      @NonNull ClientCapabilityDeclaration declaration, @NonNull String codec) {
    var maximum = channelMaximums(declaration).get(codec);
    if (maximum == null) {
      return OptionalInt.empty();
    }

    return OptionalInt.of(maximum);
  }

  /**
   * The encode for the track: the first codec of E-AC-3, AC-3 and AAC that keeps more than two
   * channels, or else AAC with at most two. The API boundary requires an AAC entry for HLS, so ADR
   * 0043's AAC encode always fits.
   */
  public static AudioDecision forTrack(
      @NonNull ClientCapabilityDeclaration declaration, @NonNull AudioTrackChannels track) {
    var channelMaximums = channelMaximums(declaration);
    return MULTICHANNEL_ENCODE_PREFERENCE.stream()
        .flatMap(codec -> multichannelEncode(channelMaximums, codec, track).stream())
        .findFirst()
        .orElseGet(() -> aacForTrack(declaration, track));
  }

  /**
   * The track's encode in the codec, empty when the server does not encode it or the encode keeps
   * at most two channels. A 3- or 4-channel track keeps its layout when the codec carries it
   * exactly and its entry accepts that many channels; otherwise the encode is stereo (ADR 0050).
   */
  public static Optional<AudioDecision> multichannelEncode(
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull String codec,
      @NonNull AudioTrackChannels track) {
    if (!MULTICHANNEL_ENCODE_PREFERENCE.contains(codec)) {
      return Optional.empty();
    }

    var channelMaximums = channelMaximums(declaration);
    if (track.count() <= FOUR_CHANNELS) {
      return encodeInTheTracksOwnLayout(channelMaximums, codec, track);
    }

    return multichannelEncode(channelMaximums, codec, track);
  }

  /**
   * The FLAC encode of the track's stream in its {@link FlacLayouts} layout, or, under a FLAC entry
   * of 6 or 7, ADR 0105's downmix of a track of 7 or more channels (ADR 0115). Empty when no entry
   * for HLS accepts the layout and the frames, or when the probe knows no sample rate.
   */
  public static Optional<AudioDecision> flacEncode(
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull AudioTrackChannels track,
      @NonNull StreamInfo stream) {
    var samples = writtenSamplesOf(stream);
    if (samples.isEmpty() || channelMaximum(declaration, FLAC).isEmpty()) {
      return Optional.empty();
    }

    var frameSamples = samples.get().flacFrameSamples();
    return declaration.audio().stream()
        .flatMap(
            entry ->
                flacLayoutWithin(track, entry.maxChannels())
                    .filter(
                        layout -> entry.acceptsHlsFlacEncode(layout.getChannels(), frameSamples))
                    .stream())
        .max(Comparator.comparingInt(ChannelLayout::getChannels))
        .map(layout -> losslessDecision(FLAC, layout, samples.get()));
  }

  /**
   * A FLAC session's rendition encode of the track (ADR 0043): its {@link #flacEncode}, or else ADR
   * 0105's downmix for the smaller of its encode channels and the FLAC entry's maximum (#503).
   * Empty without a sample rate that holds a FLAC frame, or without an HLS entry for FLAC.
   */
  public static Optional<AudioDecision> flacRenditionEncode(
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull AudioTrackChannels track,
      @NonNull StreamInfo stream) {
    var encode = flacEncode(declaration, track, stream);
    if (encode.isPresent()) {
      return encode;
    }

    return flacDownmix(declaration, track, stream);
  }

  // The FLAC downmix of the track under the declaration's FLAC entries: every entry downmixes the
  // track to its own maximum, and the widest layout that accepts the encode's frames wins.
  private static Optional<AudioDecision> flacDownmix(
      ClientCapabilityDeclaration declaration, AudioTrackChannels track, StreamInfo stream) {
    var samples = writtenSamplesOf(stream);
    if (samples.isEmpty()) {
      return Optional.empty();
    }

    var frameSamples = samples.get().flacFrameSamples();
    return declaration.audio().stream()
        .flatMap(
            entry ->
                Optional.of(flacDownmixLayout(track, entry.maxChannels()))
                    .filter(
                        layout -> entry.acceptsHlsFlacEncode(layout.getChannels(), frameSamples))
                    .stream())
        .max(Comparator.comparingInt(ChannelLayout::getChannels))
        .map(layout -> losslessDecision(FLAC, layout, samples.get()));
  }

  // The samples that a lossless encode of the stream writes, or empty when the probe knows no
  // sample rate at which WrittenSamples exists.
  private static Optional<WrittenSamples> writtenSamplesOf(@NonNull StreamInfo stream) {
    return stream.sampleRate().stream()
        .filter(WrittenSamples::holdsAFlacFrame)
        .mapToObj(rate -> new WrittenSamples(rate, WrittenBitDepth.of(stream)))
        .findFirst();
  }

  // ADR 0105's downmix layout for the smaller of the track's encode channels and the entry's
  // maximum (#503).
  private static ChannelLayout flacDownmixLayout(AudioTrackChannels track, int maximum) {
    return FlacLayouts.downmixLayout(Math.min(channelsToEncode(track), maximum));
  }

  // The encode of the track in a lossless codec, which counts 65 % of the PCM bitrate of the
  // samples it writes (#503).
  private static AudioDecision losslessDecision(
      String codec, ChannelLayout layout, WrittenSamples samples) {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec(codec)
        .channels(layout.getChannels())
        .channelLayout(Optional.of(layout))
        .writtenSamples(Optional.of(samples))
        .bitrate(samples.unmeasuredBitrate(layout.getChannels()))
        .build();
  }

  /**
   * The ALAC rendition encode of the track (ADR 0043): the smallest ALAC layout that keeps every
   * speaker of the track, or ADR 0105's downmix under the entry's maximum (#503). Empty when no
   * audio capability entry for HLS names ALAC, or when the probe knows no usable sample rate.
   */
  public static Optional<AudioDecision> alacEncode(
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull AudioTrackChannels track,
      @NonNull StreamInfo stream) {
    var maximum = channelMaximum(declaration, ALAC);
    var samples = writtenSamplesOf(stream);
    if (maximum.isEmpty() || samples.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(
        losslessDecision(ALAC, alacLayoutFor(track, maximum.getAsInt()), samples.get()));
  }

  // The smallest ALAC layout that keeps every speaker of the track, or ADR 0105's downmix when no
  // layout keeps them or the entry's maximum refuses it (#503).
  private static ChannelLayout alacLayoutFor(AudioTrackChannels track, int maximum) {
    var kept =
        SpeakerLayouts.decodedSpeakers(track)
            .flatMap(ALAC_LAYOUTS::keepingEverySpeaker)
            .orElseGet(() -> ALAC_LAYOUTS.downmixLayout(channelsToEncode(track)));
    if (kept.getChannels() <= maximum) {
      return kept;
    }

    return ALAC_LAYOUTS.downmixLayout(Math.min(channelsToEncode(track), maximum));
  }

  /**
   * The Opus rendition encode of the track (ADR 0043): FFmpeg's Opus layout for the track's
   * channels, under ADR 0105's rules for a 7.0 track and the Opus entry's maximum (#503).
   */
  public static AudioDecision opusEncode(
      @NonNull ClientCapabilityDeclaration declaration, @NonNull AudioTrackChannels track) {
    var maximum = channelMaximum(declaration, OPUS).orElse(STEREO);
    return transcode(OPUS, opusLayoutFor(track, maximum));
  }

  // FFmpeg's Opus layout for the track's channel count: its exact 3.0 and quad layouts for a
  // 3- or 4-channel track of exactly that layout, ADR 0105's rules for a 7.0 track, and its
  // downmix layout under the entry's maximum (#503).
  private static ChannelLayout opusLayoutFor(AudioTrackChannels track, int maximum) {
    if (track.count() <= FOUR_CHANNELS) {
      return smallTrackOpusLayout(track, maximum);
    }

    if (track.layout().filter(SEVEN_POINT_ZERO::equals).isPresent()) {
      return maximum >= ChannelLayout.SEVEN_POINT_ONE.getChannels()
          ? ChannelLayout.SEVEN_POINT_ONE
          : OPUS_LAYOUTS.get(channelsWithin(maximum, FIVE_POINT_ZERO) - 1);
    }

    var layout = OPUS_LAYOUTS.get(Math.min(track.count(), OPUS_LAYOUTS.size()) - 1);
    if (layout.getChannels() <= maximum) {
      return layout;
    }

    return OPUS_LAYOUTS.get(channelsWithin(maximum, channelsToEncode(track)) - 1);
  }

  // The Opus layout of a track of at most four channels: the encoder's layout for its count, never
  // above the entry's maximum, and a 3- or 4-channel layout kept only when the track's layout is
  // the encoder's exact 3.0 or quad, else stereo, or mono under a maximum of 1 (ADR 0105).
  private static ChannelLayout smallTrackOpusLayout(AudioTrackChannels track, int maximum) {
    if (track.count() <= STEREO) {
      return OPUS_LAYOUTS.get(Math.min(track.count(), maximum) - 1);
    }

    return track
        .layout()
        .flatMap(
            name ->
                OPUS_THREE_AND_FOUR_CHANNEL_LAYOUTS.stream()
                    .filter(layout -> layout.getFfmpegName().equals(name))
                    .findFirst())
        .filter(layout -> layout.getChannels() <= maximum)
        .orElseGet(() -> OPUS_LAYOUTS.get(Math.min(STEREO, maximum) - 1));
  }

  /**
   * The encode of the track in the codec, by its probed name: the codec's multichannel encode, or
   * else the encode of at most two channels in the codec, with the track's channels capped at
   * stereo and at the codec's entry maximum, and a mono track staying mono (ADR 0105).
   */
  public static AudioDecision encodeIn(
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull String codec,
      @NonNull AudioTrackChannels track) {
    return multichannelEncode(declaration, codec, track)
        .orElseGet(() -> encodeWithAtMostTwoChannels(declaration, codec, track));
  }

  /**
   * The encode with at most the channels: the encode itself within them, or else its codec's encode
   * of the channels that ADR 0050 gives a track over that maximum.
   */
  public static AudioDecision withAtMostChannels(@NonNull AudioDecision encode, int maximum) {
    if (encode.channels() <= maximum) {
      return encode;
    }

    return transcode(encode.codec(), channelsWithin(maximum, encode.channels()));
  }

  /** The AAC encode of the track, with at most two channels. */
  public static AudioDecision aacForTrack(
      @NonNull ClientCapabilityDeclaration declaration, @NonNull AudioTrackChannels track) {
    return encodeWithAtMostTwoChannels(declaration, "aac", track);
  }

  // The encode in the codec of at most two channels: an entry of fewer channels than the track
  // keeps caps the encode at its own maximum, and a codec with no entry keeps stereo.
  private static AudioDecision encodeWithAtMostTwoChannels(
      ClientCapabilityDeclaration declaration, String codec, AudioTrackChannels track) {
    var codecMaximum = channelMaximum(declaration, codec).orElse(STEREO);
    return transcode(codec, Math.min(Math.min(channelsToEncode(track), STEREO), codecMaximum));
  }

  private static Map<String, Integer> channelMaximums(ClientCapabilityDeclaration declaration) {
    return declaration.audio().stream()
        .filter(AudioCapabilityEntry::hls)
        .filter(entry -> AudioDecision.deliverableCodecs().contains(entry.codec().probedName()))
        .collect(
            Collectors.toMap(
                entry -> entry.codec().probedName(), AudioCapabilityEntry::maxChannels, Math::max));
  }

  private static Optional<AudioDecision> multichannelEncode(
      Map<String, Integer> channelMaximums, String codec, AudioTrackChannels track) {
    int maximum = Math.min(channelMaximums.getOrDefault(codec, 0), mostChannels(codec));
    int channels = channelsWithin(maximum, channelsToEncode(track));
    if (channels <= STEREO) {
      return Optional.empty();
    }

    return Optional.of(transcode(codec, channels));
  }

  // Past the maximum, only a track of 7 or more channels under a maximum of 6 or 7 downmixes in
  // FLAC (ADR 0115); for any other track, ADR 0050's lossy encode keeps at least as many channels.
  private static Optional<ChannelLayout> flacLayoutWithin(AudioTrackChannels track, int maximum) {
    var layout = FlacLayouts.of(track);
    if (layout.getChannels() <= maximum) {
      return Optional.of(layout);
    }

    if (track.count() < SEVEN_CHANNELS || maximum < FIVE_POINT_ONE) {
      return Optional.empty();
    }

    return Optional.of(FlacLayouts.downmixLayout(channelsToEncode(track)));
  }

  private static Optional<AudioDecision> encodeInTheTracksOwnLayout(
      Map<String, Integer> channelMaximums, String codec, AudioTrackChannels track) {
    int maximum = channelMaximums.getOrDefault(codec, 0);
    return track
        .layout()
        .flatMap(
            name ->
                THREE_AND_FOUR_CHANNEL_LAYOUTS.get(codec).stream()
                    .filter(layout -> layout.getFfmpegName().equals(name))
                    .findFirst())
        .filter(layout -> layout.getChannels() <= maximum)
        .map(layout -> transcode(codec, layout));
  }

  // The channels of the track that an encode keeps before a channel maximum caps them: 5 channels
  // and a 7.0 track in the encoder's 5.0 layout, and any other track of 6 or more in its 5.1
  // layout. The server's own encode of a 3- or 4-channel track writes stereo (ADR 0050).
  private static int channelsToEncode(AudioTrackChannels track) {
    if (track.layout().filter(SEVEN_POINT_ZERO::equals).isPresent()) {
      return SEVEN_POINT_ZERO_ENCODE_CHANNELS;
    }

    if (track.count() >= FIVE_POINT_ONE) {
      return FIVE_POINT_ONE;
    }

    return switch (track.count()) {
      case MONO -> MONO;
      case FIVE_POINT_ZERO -> FIVE_POINT_ZERO;
      default -> STEREO;
    };
  }

  // A track with more channels than a maximum of 3 or 4 has no layout of its own at that count, so
  // it encodes in stereo. Over a maximum of 5, it encodes in 5.0. Over a maximum of 7, it encodes
  // in 5.1 (ADR 0050).
  private static int channelsWithin(int maximum, int channels) {
    if (channels <= maximum) {
      return channels;
    }

    if (maximum >= FIVE_POINT_ONE) {
      return FIVE_POINT_ONE;
    }

    if (maximum == FIVE_POINT_ZERO) {
      return FIVE_POINT_ZERO;
    }

    return Math.min(maximum, STEREO);
  }

  private static int mostChannels(String codec) {
    return ENCODER_LAYOUTS.get(codec).getLast().getChannels();
  }

  private static AudioDecision transcode(String codec, int channels) {
    return transcode(
        codec,
        ENCODER_LAYOUTS.get(codec).stream()
            .filter(candidate -> candidate.getChannels() == channels)
            .findFirst()
            .orElseThrow());
  }

  private static AudioDecision transcode(String codec, ChannelLayout layout) {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec(codec)
        .channels(layout.getChannels())
        .channelLayout(Optional.of(layout))
        .bitrate(AudioDecision.bitrateFor(codec, layout.getChannels()))
        .build();
  }
}
