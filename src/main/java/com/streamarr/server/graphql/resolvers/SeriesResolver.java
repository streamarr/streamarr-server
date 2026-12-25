package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsQuery;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.exceptions.InvalidIdException;
import com.streamarr.server.services.SeriesService;
import com.streamarr.server.services.authorization.AuthorizationService;
import graphql.schema.DataFetchingEnvironment;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;

@DgsComponent
@RequiredArgsConstructor
public class SeriesResolver {

  private final SeriesService seriesService;
  private final AuthorizationService authorizationService;

  @DgsQuery
  public Optional<Series> series(String id) {
    var identity = authorizationService.currentIdentity();
    authorizationService.requireProfile(identity);
    return seriesService.findById(identity, parseUuid(id));
  }

  @DgsQuery
  public Optional<Season> season(String id) {
    var identity = authorizationService.currentIdentity();
    authorizationService.requireProfile(identity);
    return seriesService.findSeasonById(identity, parseUuid(id));
  }

  @DgsQuery
  public Optional<Episode> episode(String id) {
    var identity = authorizationService.currentIdentity();
    authorizationService.requireProfile(identity);
    return seriesService.findEpisodeById(identity, parseUuid(id));
  }

  @DgsData(parentType = "Series", field = "files")
  public List<MediaFile> files(DataFetchingEnvironment dfe) {
    Series series = dfe.getSource();
    return seriesService.findMediaFiles(series.getId());
  }

  private UUID parseUuid(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException _) {
      throw new InvalidIdException(id);
    }
  }
}
