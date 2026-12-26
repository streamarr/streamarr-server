package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsData;
import com.netflix.graphql.dgs.DgsMutation;
import com.netflix.graphql.dgs.DgsQuery;
import com.netflix.graphql.dgs.InputArgument;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.graphql.Ids;
import com.streamarr.server.graphql.cursor.ConnectionArguments;
import com.streamarr.server.graphql.cursor.PositionCursorCodec;
import com.streamarr.server.graphql.cursor.RelayConnectionAdapter;
import com.streamarr.server.graphql.dataloaders.MediaOfFilesDataLoader;
import com.streamarr.server.graphql.dto.KeyedEdge;
import com.streamarr.server.graphql.dto.PlaybackReportDto;
import com.streamarr.server.graphql.mutation.MutationPayloads;
import com.streamarr.server.graphql.mutation.playbackreport.MarkPlaybackReportReadInput;
import com.streamarr.server.graphql.mutation.playbackreport.MarkPlaybackReportReadPayload;
import com.streamarr.server.graphql.mutation.playbackreport.PlaybackReportErrors;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.pagination.ListIdentity;
import com.streamarr.server.services.pagination.PaginationService;
import com.streamarr.server.services.pagination.ServerScope;
import com.streamarr.server.services.playbackreport.PlaybackReport;
import com.streamarr.server.services.playbackreport.PlaybackReportAdministrationService;
import com.streamarr.server.services.playbackreport.PlaybackReportList;
import graphql.relay.Connection;
import graphql.schema.DataFetchingEnvironment;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import lombok.RequiredArgsConstructor;
import org.dataloader.DataLoader;

@DgsComponent
@RequiredArgsConstructor
public class PlaybackReportAdministrationResolver {

  private static final int DEFAULT_PAGE_SIZE = 50;
  private static final ListIdentity PLAYBACK_REPORTS =
      new ListIdentity("playback-reports", ServerScope.SERVER);

  private final AuthorizationService authorizationService;
  private final PlaybackReportAdministrationService playbackReportAdministration;
  private final PaginationService paginationService;
  private final PositionCursorCodec positionCursors;
  private final RelayConnectionAdapter relayConnectionAdapter;

  @DgsQuery
  public Connection<PlaybackReportDto> playbackReports(DataFetchingEnvironment dfe) {
    var request =
        positionCursors.pageRequest(
            PLAYBACK_REPORTS,
            ConnectionArguments.paginationOptions(paginationService, dfe, DEFAULT_PAGE_SIZE));
    var page =
        playbackReportAdministration.playbackReports(
            authorizationService.currentIdentity(), request);
    return relayConnectionAdapter.toKeyedConnection(
        page.map(PlaybackReportDto::from), PLAYBACK_REPORTS, PlaybackReportList.NEWEST_FIRST);
  }

  /** The edge that the playbackReports query gives the report. */
  KeyedEdge<PlaybackReportDto> edgeOf(Row<PlaybackReport> row) {
    return relayConnectionAdapter.toKeyedEdge(
        new Row<>(PlaybackReportDto.from(row.item()), row.position()),
        PLAYBACK_REPORTS,
        PlaybackReportList.NEWEST_FIRST);
  }

  @DgsQuery
  public Optional<PlaybackReportDto> playbackReport(@InputArgument String id) {
    return playbackReportAdministration
        .playbackReport(authorizationService.currentIdentity(), Ids.parseUuid(id))
        .map(PlaybackReportDto::from);
  }

  @DgsQuery
  public int unreadPlaybackReportCount() {
    return playbackReportAdministration.unreadPlaybackReportCount(
        authorizationService.currentIdentity());
  }

  @DgsData(parentType = "PlaybackReport", field = "media")
  public CompletableFuture<BaseCollectable<?>> media(DataFetchingEnvironment dfe) {
    PlaybackReportDto report = dfe.getSource();
    DataLoader<UUID, BaseCollectable<?>> loader = dfe.getDataLoader(MediaOfFilesDataLoader.NAME);
    return report
        .mediaFileId()
        .map(loader::load)
        .orElseGet(() -> CompletableFuture.completedFuture(null));
  }

  @DgsMutation
  public MarkPlaybackReportReadPayload markPlaybackReportRead(
      @InputArgument MarkPlaybackReportReadInput input) {
    return MutationPayloads.withUuid(
        input.playbackReportId(),
        playbackReportId ->
            MutationPayloads.payload(
                playbackReportAdministration
                    .markPlaybackReportRead(
                        authorizationService.currentIdentity(), playbackReportId)
                    .map(PlaybackReportDto::from),
                PlaybackReportErrors::toError,
                MarkPlaybackReportReadPayload::new),
        () ->
            MutationPayloads.inputError(
                PlaybackReportErrors.invalidPlaybackReportId(),
                MarkPlaybackReportReadPayload::new));
  }
}
