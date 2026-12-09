package com.streamarr.server.domain.streaming;

/**
 * What an encode can need from a worker's encoder beyond 8-bit 4:2:0 SDR: an output that the
 * encoder wrote in the worker's own test encode (#397), or an image subtitle format that the worker
 * draws into the picture before any of its encoders (streamarr/streamarr-server#506).
 */
public enum VideoEncodeFeature {
  /** 10-bit 4:2:0 video. */
  TEN_BIT,
  /** 10-bit video with the PQ transfer, BT.2020 colour and HDR10 static metadata. */
  PQ,
  /** 10-bit video with the HLG transfer and BT.2020 colour. */
  HLG,
  /**
   * Dolby Vision without a compatible base, profiles 5 and 10.0, reshaped with each frame's RPU
   * into PQ before the encoder.
   */
  DOLBY_VISION_TO_PQ,
  /** A PGS subtitle drawn into the video. */
  BURN_IN_PGS,
  /** A VobSub subtitle drawn into the video. */
  BURN_IN_VOBSUB,
  /** A DVB subtitle drawn into the video. */
  BURN_IN_DVB
}
