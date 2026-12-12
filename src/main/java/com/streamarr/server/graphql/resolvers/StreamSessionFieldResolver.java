package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.streamarr.server.graphql.dto.StreamSessionDto;
import com.streamarr.server.services.streaming.ReplacementSubtitleTracks;
import com.streamarr.server.services.streaming.subtitle.PreferredSubtitleTrack;
import graphql.schema.DataFetchingEnvironment;
import java.util.List;
import lombok.RequiredArgsConstructor;

/**
 * Reads a stream session's replacement subtitle tracks when a client selects them, so that a failed
 * read is that field's error and no other read of a stream session waits for the store.
 */
@DgsComponent
@RequiredArgsConstructor
public class StreamSessionFieldResolver {

  private final ReplacementSubtitleTracks replacementTracks;
  private final PreferredSubtitleTrack preferredSubtitleTrack;

  @DgsData(parentType = "HlsStreamSession", field = "replacementSubtitleTracks")
  @DgsData(parentType = "DirectPlayStreamSession", field = "replacementSubtitleTracks")
  public List<StreamSessionDto.ReplacementSubtitleTrack> replacementSubtitleTracks(
      DataFetchingEnvironment environment) {
    StreamSessionDto streamSession = environment.getSource();
    var session = streamSession.session();
    var tracks = replacementTracks.of(session);
    var preferred = preferredSubtitleTrack.positionAmong(session, tracks);
    return tracks.stream()
        .map(
            track ->
                StreamSessionDto.ReplacementSubtitleTrack.builder()
                    .position(track.position())
                    .name(track.name().name())
                    .language(track.languageTag().orElse(null))
                    .forced(track.forced())
                    .preferred(preferred.isPresent() && track.position() == preferred.getAsInt())
                    .build())
        .toList();
  }
}
