package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.streamarr.server.graphql.dto.StreamSessionDto;
import graphql.schema.DataFetchingEnvironment;
import java.util.List;

/**
 * Reads a stream session's replacement subtitle tracks when a client selects them, so that a failed
 * read is that field's error and no other read of a stream session waits for the store.
 */
@DgsComponent
public class StreamSessionFieldResolver {

  @DgsData(parentType = "HlsStreamSession", field = "replacementSubtitleTracks")
  @DgsData(parentType = "DirectPlayStreamSession", field = "replacementSubtitleTracks")
  public List<StreamSessionDto.ReplacementSubtitleTrack> replacementSubtitleTracks(
      DataFetchingEnvironment environment) {
    StreamSessionDto streamSession = environment.getSource();
    return streamSession.replacementSubtitleTrackReader().get().stream()
        .map(
            track ->
                StreamSessionDto.ReplacementSubtitleTrack.builder()
                    .position(track.position())
                    .name(track.name())
                    .language(track.language().orElse(null))
                    .forced(track.forced())
                    .preferred(track.preferred())
                    .build())
        .toList();
  }
}
