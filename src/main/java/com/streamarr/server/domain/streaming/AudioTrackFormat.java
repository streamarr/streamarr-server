package com.streamarr.server.domain.streaming;

import java.util.Set;
import lombok.NonNull;

/** What an audio track's probed codec and profile say about its format. */
public final class AudioTrackFormat {

  private static final Set<String> LOSSLESS_CODECS = Set.of("truehd", "mlp", "flac", "alac");
  private static final String PCM_PREFIX = "pcm_";
  private static final String DTS = "dts";
  private static final String DTS_MASTER_AUDIO = "DTS-HD MA";
  private static final String DOLBY_ATMOS = "Dolby Atmos";

  private AudioTrackFormat() {}

  /**
   * Whether the track is lossless: TrueHD, MLP, FLAC, ALAC, any PCM codec ({@code pcm_*}), or DTS
   * whose profile starts with "DTS-HD MA".
   */
  public static boolean isLossless(@NonNull StreamInfo track) {
    var codec = track.codec().orElse("");
    return LOSSLESS_CODECS.contains(codec)
        || codec.startsWith(PCM_PREFIX)
        || (DTS.equals(codec) && masterAudioProfile(track));
  }

  /** Whether the track's profile names Dolby Atmos, as FFmpeg names TrueHD or E-AC-3 with Atmos. */
  public static boolean carriesDolbyAtmos(@NonNull StreamInfo track) {
    return track.audioProfile().filter(profile -> profile.contains(DOLBY_ATMOS)).isPresent();
  }

  private static boolean masterAudioProfile(StreamInfo track) {
    return track.audioProfile().filter(profile -> profile.startsWith(DTS_MASTER_AUDIO)).isPresent();
  }
}
