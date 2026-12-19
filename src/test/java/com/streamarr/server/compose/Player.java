package com.streamarr.server.compose;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.streamarr.server.fixtures.Fmp4Fixture;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Plays a stream session's first video variant as an HLS player does: it reads the playlists once,
 * then requests the media segments in order, again after each failed request.
 */
final class Player {

  private static final Pattern MAP_URI = Pattern.compile("#EXT-X-MAP:URI=\"([^\"]+)\"");

  private final StreamarrClient client;
  private final URI initialization;
  private final List<URI> segments;
  private int next;

  private Player(StreamarrClient client, URI initialization, List<URI> segments) {
    this.client = client;
    this.initialization = initialization;
    this.segments = segments;
  }

  static Player start(StreamarrClient client, String streamUrl) {
    var multivariant = resolve(StreamarrClient.SERVER, streamUrl, "multivariant playlist");
    var lines = client.text(multivariant).lines().toList();
    var streamInf =
        IntStream.range(0, lines.size())
            .filter(index -> lines.get(index).startsWith("#EXT-X-STREAM-INF"))
            .findFirst();
    assertThat(streamInf).as("#EXT-X-STREAM-INF tag in the multivariant playlist").isPresent();
    var variant = resolve(multivariant, lines.get(streamInf.getAsInt() + 1), "variant playlist");
    var playlist = client.text(variant);
    var map = MAP_URI.matcher(playlist);
    assertThat(map.find()).as("#EXT-X-MAP tag in the variant playlist").isTrue();
    var segments =
        playlist
            .lines()
            .filter(line -> !line.isBlank() && !line.startsWith("#"))
            .map(line -> resolve(variant, line, "media segment"))
            .toList();
    var initialization = resolve(variant, map.group(1), "initialization segment");
    return new Player(client, initialization, segments);
  }

  // A URL that does not parse or names no host fails with the whole URL, playback token included,
  // so the failure names only the resource.
  private static URI resolve(URI base, String reference, String resource) {
    try {
      var resolved = base.resolve(new URI(reference));
      if (resolved.getHost() == null) {
        return fail("The URL of the %s names no host", resource);
      }

      return resolved;
    } catch (URISyntaxException _) {
      return fail("The URL of the %s does not parse", resource);
    }
  }

  byte[] initializationSegment() {
    var content = client.content(initialization);
    assertThat(Fmp4Fixture.firstBoxType(content))
        .as("first box of the initialization segment")
        .isEqualTo("ftyp");
    return content;
  }

  /** Requests the next media segment, which becomes the one after it once the server sends it. */
  StreamResponse nextSegment() {
    var response = client.request(segments.get(next), "moof");
    if (response instanceof StreamResponse.Delivered) {
      next++;
    }

    return response;
  }
}
