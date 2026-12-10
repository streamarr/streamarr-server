package com.streamarr.server.domain.media;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class ProbeVersion {

  // Each version adds facts to every earlier version's; docs/architecture.adoc lists them. Version
  // 2 is unused. V097 deleted every result before version 4; an earlier result stays playable until
  // the re-scan stores the file's current result.
  public static final int CURRENT = 10;

  // Every version from this one through CURRENT counts keyframe positions from the same media time
  // zero (ADR 0032), so scanned positions stay valid across them. A version that moves media time
  // zero takes this constant, and the positions earlier versions' scans read are dropped.
  public static final int FIRST_ON_CURRENT_KEYFRAME_TIMELINE = 3;

  public static final int FIRST_TO_REPORT_CHAPTERS = 4;

  // The chosen video stream, its frame-rate rule, and each stream's dynamic range, bit depth,
  // chroma subsampling, rotation, container cropping, codec string, sample rate and audio profile.
  public static final int FIRST_TO_REPORT_PLAYBACK_FACTS = 4;

  // Each video stream's codec profile, level, tier and color signaling, and what the probe read
  // in the first frames of the chosen video stream: HDR10+, the Dolby Vision RPUs and their sample
  // layout, and the static HDR metadata that only the bitstream carries.
  public static final int FIRST_TO_REPORT_FRAME_FACTS = 5;

  // Each audio stream's channel layout, sample format, bit depth, six of its dispositions and a
  // FLAC stream's STREAMINFO minimum block size, and the commentary disposition of each audio and
  // subtitle stream.
  public static final int FIRST_TO_REPORT_AUDIO_FACTS = 7;

  // Each video stream's sample entry and the file's major brand, which an MP4 or MOV file stores
  // and
  // direct play reads.
  public static final int FIRST_TO_REPORT_SOURCE_FACTS = 7;

  // The chosen video stream's maximum frame rate, and a Dolby Vision stream's enhancement layer and
  // the MaxCLL and MaxFALL of its RPUs' level 6 block.
  public static final int FIRST_TO_REPORT_MAXIMUM_FRAME_RATE_AND_RPU_FACTS = 8;

  // Where the chosen video stream and each audio stream ends, as a keyframe packet scan read
  // every packet of them.
  public static final int FIRST_TO_REPORT_SCANNED_STREAM_ENDS = 9;

  // Whether the chosen video stream's keyframes carry CEA-608 or CEA-708 caption data.
  public static final int FIRST_TO_REPORT_CAPTION_DATA = 10;

  // A worker that lists this version or a later one encodes each audio track in the layout that the
  // job names. The server sends a job that names a layout of 3, 4, 7 or 8 channels only to such a
  // worker.
  public static final int FIRST_TO_ENCODE_NAMED_LAYOUTS = 7;

  /** Whether the probe version places media time zero where the current probe version does. */
  public static boolean isOnCurrentKeyframeTimeline(int probeVersion) {
    return probeVersion >= FIRST_ON_CURRENT_KEYFRAME_TIMELINE;
  }
}
