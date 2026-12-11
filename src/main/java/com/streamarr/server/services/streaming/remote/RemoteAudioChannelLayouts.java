package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.transcode.v1.AudioChannelLayout;
import com.streamarr.transcode.v1.AudioDecision;
import com.streamarr.transcode.v1.AudioRendition;
import com.streamarr.transcode.v1.TranscodeDecision;

// A job that names a layout of 3, 4, 7 or 8 channels needs a worker that encodes in the named
// layout. For 1, 2, 5 and 6 channels, FFmpeg's default layout for the count with -ac is the layout
// that the server names, so an older worker encodes the same channels (ADR 0032).
final class RemoteAudioChannelLayouts {

  private RemoteAudioChannelLayouts() {}

  static AudioChannelLayout channelLayout(ChannelLayout layout) {
    return switch (layout) {
      case MONO -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_MONO;
      case STEREO -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO;
      case TWO_POINT_ONE -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_TWO_POINT_ONE;
      case THREE_POINT_ZERO -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_THREE_POINT_ZERO;
      case FOUR_POINT_ZERO -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FOUR_POINT_ZERO;
      case QUAD -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD;
      case QUAD_SIDE -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_QUAD_SIDE;
      case FIVE_POINT_ZERO -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO;
      case FIVE_POINT_ZERO_SIDE -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO_SIDE;
      case FIVE_POINT_ONE -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE;
      case FIVE_POINT_ONE_SIDE -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE_SIDE;
      case THREE_POINT_ZERO_BACK -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_THREE_POINT_ZERO_BACK;
      case SIX_POINT_ONE -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE;
      case SIX_POINT_ONE_BACK -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE_BACK;
      case SEVEN_POINT_ONE -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE;
      case SEVEN_POINT_ONE_WIDE -> AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE_WIDE;
    };
  }

  // The layout rule reads every audio decision of the job: the multiplexed audio, or each
  // rendition's decision (ADR 0105).
  static boolean needsLayoutEncodingWorker(TranscodeDecision decision) {
    if (decision.hasAudioRenditions()) {
      return decision.getAudioRenditions().getRenditionsByStreamIndexMap().values().stream()
          .map(AudioRendition::getDecision)
          .map(AudioDecision::getChannelLayout)
          .anyMatch(RemoteAudioChannelLayouts::needsLayoutEncodingWorker);
    }

    return needsLayoutEncodingWorker(decision.getAudio().getChannelLayout());
  }

  static boolean needsLayoutEncodingWorker(AudioChannelLayout layout) {
    return switch (layout) {
      case AUDIO_CHANNEL_LAYOUT_TWO_POINT_ONE,
          AUDIO_CHANNEL_LAYOUT_THREE_POINT_ZERO,
          AUDIO_CHANNEL_LAYOUT_THREE_POINT_ZERO_BACK,
          AUDIO_CHANNEL_LAYOUT_FOUR_POINT_ZERO,
          AUDIO_CHANNEL_LAYOUT_QUAD,
          AUDIO_CHANNEL_LAYOUT_QUAD_SIDE,
          AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE,
          AUDIO_CHANNEL_LAYOUT_SIX_POINT_ONE_BACK,
          AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE,
          AUDIO_CHANNEL_LAYOUT_SEVEN_POINT_ONE_WIDE ->
          true;
      case AUDIO_CHANNEL_LAYOUT_UNSPECIFIED,
          AUDIO_CHANNEL_LAYOUT_MONO,
          AUDIO_CHANNEL_LAYOUT_STEREO,
          AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO,
          AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ZERO_SIDE,
          AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE,
          AUDIO_CHANNEL_LAYOUT_FIVE_POINT_ONE_SIDE,
          UNRECOGNIZED ->
          false;
    };
  }
}
