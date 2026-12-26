package com.streamarr.server.domain.streaming;

/**
 * Why a format attempt's output differs from its source, named as the decision decides so the
 * reasons agree with the output (#751). "The closest entry" is the HLS video entry of the codec
 * family that refuses the fewest properties, or the entry that accepted a reduced copy.
 */
public enum DecisionReason {
  /** No video capability entry for HLS names the source's codec family. */
  VIDEO_CODEC_NOT_DECLARED,
  /** The closest video capability entry does not list the source's codec profile. */
  VIDEO_CODEC_PROFILE_NOT_DECLARED,
  /** The source's codec level is above the closest entry's maximum for its profile. */
  VIDEO_CODEC_LEVEL_NOT_DECLARED,
  /** The source's bit depth is above the closest entry's maximum. */
  VIDEO_BIT_DEPTH_NOT_DECLARED,
  /** The probe reported no bit depth for the source's video, so no entry can accept a copy. */
  VIDEO_BIT_DEPTH_UNKNOWN,
  /** The source's picture is larger than the closest entry's maximum. */
  VIDEO_PICTURE_SIZE_NOT_DECLARED,
  /** The source's frame rate is above the closest entry's maximum. */
  VIDEO_FRAME_RATE_NOT_DECLARED,
  /** The closest entry does not declare the source's compatible base: SDR, PQ or HLG. */
  DYNAMIC_RANGE_NOT_DECLARED,
  /**
   * The viewer chose SDR in a fixed quality, and a copy would keep the source's HDR range, so the
   * server encodes SDR (ADR 0013).
   */
  VIEWER_CHOSE_SDR,
  /** The closest entry does not declare the source's Dolby Vision profile and level. */
  DOLBY_VISION_NOT_DECLARED,
  /**
   * The probe's facts give no Dolby Vision profile or level for the source, so no entry can accept
   * its Dolby Vision.
   */
  DOLBY_VISION_PROFILE_OR_LEVEL_UNKNOWN,
  /** The closest entry does not declare HDR10+. */
  HDR10_PLUS_NOT_DECLARED,
  /**
   * A copy that keeps Dolby Vision strips the source's HDR10+ information, whatever the client
   * declares (ADR 0036).
   */
  HDR10_PLUS_STRIPPED_BESIDE_DOLBY_VISION,
  /** The source's picture is larger than the fixed quality or the maximum size the viewer sent. */
  PICTURE_ABOVE_VIEWER_LIMIT,
  /** A copy costs more than the viewer's maximum bitrate beside every audio step. */
  BITRATE_ABOVE_VIEWER_LIMIT,
  /**
   * In Auto, the video could be copied without lower variants, but that copy averages more than the
   * upload budget leaves beside the other counted streams, so the server encodes it (ADR 0104).
   */
  BITRATE_ABOVE_UPLOAD_BUDGET,
  /**
   * The source is interlaced. HLS delivery needs progressive video, and no player's direct play of
   * an interlaced file was measured.
   */
  SOURCE_INTERLACED,
  /** The source's HDR base was probed before probe version 5, which reports no codec profile. */
  VIDEO_PROPERTIES_NOT_PROBED,
  /** {@link MediaFileProbePropertyIssue#DOLBY_VISION_COMPATIBILITY_DISAGREES_WITH_TRANSFER}. */
  DOLBY_VISION_COMPATIBILITY_DISAGREES_WITH_TRANSFER,
  /** {@link MediaFileProbePropertyIssue#DOLBY_VISION_RPU_STARTS_SAMPLE}. */
  DOLBY_VISION_RPU_STARTS_SAMPLE,
  /** The source is H.264 at another bit depth or chroma subsampling than 8-bit 4:2:0. */
  H264_NOT_8_BIT_4_2_0,
  /** The probe reported no chroma subsampling for the source's H.264 video. */
  VIDEO_CHROMA_SUBSAMPLING_UNKNOWN,
  /** The source's sample entry is not one under which a playlist describes a copy. */
  SAMPLE_ENTRY_NOT_COPYABLE,
  /** The probe stored no codec string for the source's video, which a playlist needs for a copy. */
  VIDEO_CODEC_STRING_UNKNOWN,
  /** The probe could not name the source's codec profile. */
  VIDEO_CODEC_PROFILE_UNKNOWN,
  /** The probe reported no codec name for the source's video. */
  VIDEO_CODEC_UNKNOWN,
  /** The probe stored no video facts for a copy job to carry. */
  VIDEO_SOURCE_NOT_COPYABLE,
  /** The source's keyframe positions are not known yet. */
  KEYFRAMES_UNKNOWN,
  /** No source keyframe presents from zero up to the media end, so no copied segment opens. */
  KEYFRAMES_TOO_SPARSE,
  /** The source's keyframe timestamps go backwards or out of range. */
  KEYFRAME_TIMESTAMPS_INVALID,
  /**
   * The source's demuxer allows timestamp discontinuities, and the probe stored no start time
   * correction, without which a copy cannot place the source's keyframes at their stored times (ADR
   * 0037).
   */
  START_TIME_CORRECTION_UNKNOWN,
  /**
   * A segment of the copy, with the audio beside it, would exceed the segment cap (ADR 0037). The
   * server sizes the segment from a measurement, or without a measurement of the copied video from
   * an estimate.
   */
  SEGMENT_EXCEEDS_CAP,
  /**
   * No connected worker delivers the copy's bitstream rewrites, or the Dolby Vision sample entry of
   * a profile 5 or 10.0 copy.
   */
  NO_WORKER_DELIVERS_COPY,
  /** No audio capability entry for HLS names the source's audio codec. */
  AUDIO_CODEC_NOT_DECLARED,
  /** The source has more audio channels than the entry for its codec accepts. */
  AUDIO_CHANNELS_NOT_DECLARED,
  /**
   * The probe reported no channel count for the source's audio, and the entry for its codec accepts
   * fewer channels than the stereo track the decision then assumes.
   */
  AUDIO_CHANNELS_UNKNOWN,
  /** The source's audio codec string is one that HLS delivery cannot copy, such as AAC Main. */
  AUDIO_SOURCE_NOT_COPYABLE,
  /** The probe stored no codec string for the source's audio, which a playlist needs for a copy. */
  AUDIO_CODEC_STRING_UNKNOWN,
  /**
   * The source's FLAC minimum block size is below the minimum of each audio capability entry for
   * HLS that accepts the rest of the copy (ADR 0049).
   */
  AUDIO_BLOCK_SIZE_NOT_DECLARED,
  /**
   * The probe stored no FLAC minimum block size for the source's audio, and each audio capability
   * entry for HLS that accepts the rest of the copy gives a minimum (ADR 0049).
   */
  AUDIO_BLOCK_SIZE_UNKNOWN,
  /**
   * The viewer's maximum bitrate takes a lower audio step. The output can still exceed a maximum
   * below the lowest audio and video rates that the ladder encodes.
   */
  AUDIO_LOWERED_FOR_BITRATE_LIMIT,
  /**
   * The source's video ends at least one target segment duration before another stream of the
   * source and before the session's media end, to which every media playlist runs, so the encode
   * holds its last frame to that end (ADR 0037, early ends).
   */
  VIDEO_ENDS_EARLY,
  /**
   * The session's audio ends at least one target segment duration before another stream of the
   * source and before the session's media end, so the encode pads it with silence to that end (ADR
   * 0037, early ends).
   */
  AUDIO_ENDS_EARLY,
  /** The probe's facts name no single source container that a declaration can list. */
  SOURCE_CONTAINER_UNKNOWN,
  /**
   * No video capability entry of the source's codec family lists the file's source container, or,
   * for a file with audio, no audio capability entry lists it.
   */
  DIRECT_PLAY_CONTAINER_NOT_DECLARED,
  /**
   * No video capability entry that lists the MP4 or MOV container lists the video stream's sample
   * entry, or the probe stored no sample entry.
   */
  DIRECT_PLAY_SAMPLE_ENTRY_NOT_DECLARED,
  /**
   * No video capability entry that lists the file's source container, and its sample entry in MP4
   * or MOV, accepts every property of the video stream as it is, or the probe left one of those
   * properties unknown.
   */
  DIRECT_PLAY_VIDEO_NOT_DECLARED,
  /**
   * An audio track of the file is one that no audio capability entry listing the file's source
   * container accepts. Every track counts, because the player may start any of them.
   */
  DIRECT_PLAY_AUDIO_NOT_DECLARED,
  /**
   * The player cannot select an audio track inside a direct-played file and would not start on the
   * session's track (ADR 0045); a viewer's audio switch from direct play to HLS names it too.
   */
  DIRECT_PLAY_AUDIO_TRACK_NOT_SELECTABLE,
  /**
   * A forced image subtitle track, PGS, VobSub or DVB, is in the language of an audio track, and
   * the subtitle mode is not OFF (ADR 0097).
   */
  FORCED_IMAGE_SUBTITLE_IN_AUDIO_LANGUAGE,
  /**
   * The subtitle mode starts a text subtitle track (ADR 0096), which a player shows only as an HLS
   * subtitle rendition until it declares a subtitle layer (streamarr/streamarr-server#506).
   */
  DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN,
  /**
   * An image subtitle track, PGS, VobSub or DVB, is drawn into the video, which only an encode can
   * do: the viewer chose it, or it is the forced track in the audio's language (ADR 0097).
   */
  IMAGE_SUBTITLE_BURNED_IN,
  /** An earlier format attempt's direct play failed, so this format attempt plays over HLS. */
  DIRECT_PLAY_FAILED,
  /** An earlier format attempt's copy failed, so this format attempt encodes the video. */
  COPY_FAILED,
  /**
   * An earlier format attempt's encode failed, so this one encodes in another codec family or in
   * another range and bit depth (ADR 0013). When that encode had replaced a copy to meet the upload
   * budget, this one is that copy and spends no format attempt (ADR 0104).
   */
  ENCODE_FAILED,
  /**
   * An earlier format attempt's Dolby Vision copy failed, so this one copies the video with its
   * Dolby Vision stripped, or encodes it when the client or the workers rule that copy out (ADR
   * 0052).
   */
  DOLBY_VISION_COPY_FAILED,
  /**
   * The hardware encoder of an earlier format attempt failed, so this one encodes the same codec
   * family with the software encoder (ADR 0044).
   */
  HARDWARE_ENCODER_FAILED,
  /**
   * A copied audio rendition of the format attempt before this one delivered no sample, so this one
   * encodes that track or leaves it out, and keeps the video output (ADR 0094).
   */
  COPIED_AUDIO_WITHOUT_SAMPLES,
  /**
   * An encoded lower variant beside the copy of the format attempt before this one failed. This one
   * lists the copy alone, or plays another encode when that copy does not fit the upload budget. It
   * spends no format attempt (ADR 0086).
   */
  LOWER_VARIANT_FAILED
}
