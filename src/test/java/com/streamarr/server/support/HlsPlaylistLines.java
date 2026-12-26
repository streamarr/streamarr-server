package com.streamarr.server.support;

import com.streamarr.server.domain.streaming.StreamSession;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Reads the lines of an HLS playlist and the attribute list of a tag (RFC 8216 section 4.2). */
public final class HlsPlaylistLines {

  private static final Pattern ATTRIBUTE = Pattern.compile("[:,]([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)");

  private HlsPlaylistLines() {}

  /** The query of every URI in a stream session's playlists: {@code ps}, then {@code t}. */
  public static String streamUrlQuery(StreamSession session, String playbackToken) {
    return "ps=" + session.getPlaybackSessionId() + "&t=" + playbackToken;
  }

  /** The {@code EXT-X-MEDIA} lines of a multivariant playlist's subtitle renditions, in order. */
  public static List<String> subtitleRenditionLines(String multivariant) {
    return renditionLines(multivariant, "SUBTITLES");
  }

  /** The {@code EXT-X-MEDIA} lines of a multivariant playlist's audio renditions, in order. */
  public static List<String> audioRenditionLines(String multivariant) {
    return renditionLines(multivariant, "AUDIO");
  }

  private static List<String> renditionLines(String multivariant, String type) {
    return multivariant
        .lines()
        .filter(line -> line.startsWith("#EXT-X-MEDIA:TYPE=" + type))
        .toList();
  }

  /** The {@code AVERAGE-BANDWIDTH} of every variant in a multivariant playlist, in order. */
  public static List<Long> averageBandwidths(String playlist) {
    return Pattern.compile("AVERAGE-BANDWIDTH=(\\d+)")
        .matcher(playlist)
        .results()
        .map(match -> Long.parseLong(match.group(1)))
        .toList();
  }

  /** The duration of every segment in a media playlist as written, in order. */
  public static List<String> extinfDurations(String playlist) {
    return playlist
        .lines()
        .filter(line -> line.startsWith("#EXTINF:"))
        .map(line -> line.substring("#EXTINF:".length(), line.indexOf(',')))
        .toList();
  }

  /**
   * Each attribute of a tag line by name, with its value as written: a quoted string keeps quotes.
   */
  public static Map<String, String> attributesOf(String line) {
    var attributes = new LinkedHashMap<String, String>();
    var matcher = ATTRIBUTE.matcher(line);
    while (matcher.find()) {
      attributes.put(matcher.group(1), matcher.group(2));
    }

    return attributes;
  }
}
