package com.streamarr.server.graphql.resolvers;

import com.netflix.graphql.dgs.DgsComponent;
import com.netflix.graphql.dgs.DgsMutation;
import com.netflix.graphql.dgs.InputArgument;
import com.streamarr.server.graphql.Ids;
import com.streamarr.server.graphql.mutation.MutationPayloads;
import com.streamarr.server.graphql.mutation.playbackreport.PlaybackReportErrors;
import com.streamarr.server.graphql.mutation.playbackreport.SharePlaybackReportError;
import com.streamarr.server.graphql.mutation.playbackreport.SharePlaybackReportInput;
import com.streamarr.server.graphql.mutation.playbackreport.SharePlaybackReportPayload;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.playbackreport.PlaybackReportService;
import com.streamarr.server.services.playbackreport.SharePlaybackReportCommand;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;

@DgsComponent
@RequiredArgsConstructor
public class PlaybackReportResolver {

  private final AuthorizationService authorizationService;
  private final PlaybackReportService playbackReportService;

  @DgsMutation
  public SharePlaybackReportPayload sharePlaybackReport(
      @InputArgument SharePlaybackReportInput input) {
    authorizationService.requireProfile();
    var malformedIds =
        Stream.of(
                malformedId("playbackSessionId", input.playbackSessionId()),
                malformedId("streamSessionId", input.streamSessionId()),
                malformedId("submissionId", input.submissionId()))
            .flatMap(Optional::stream)
            .toList();
    if (!malformedIds.isEmpty()) {
      return new SharePlaybackReportPayload(Optional.empty(), malformedIds);
    }

    return MutationPayloads.payload(
        playbackReportService.sharePlaybackReport(shareCommand(input)).map(UUID::toString),
        PlaybackReportErrors::toError,
        SharePlaybackReportPayload::new);
  }

  private static Optional<SharePlaybackReportError> malformedId(String inputName, String id) {
    return MutationPayloads.withUuid(
        id,
        _ -> Optional.empty(),
        () -> Optional.of(PlaybackReportErrors.invalidShareId(inputName)));
  }

  private SharePlaybackReportCommand shareCommand(SharePlaybackReportInput input) {
    return SharePlaybackReportCommand.builder()
        .identity(authorizationService.currentIdentity())
        .playbackSessionId(Ids.parseUuid(input.playbackSessionId()))
        .streamSessionId(Ids.parseUuid(input.streamSessionId()))
        .submissionId(Ids.parseUuid(input.submissionId()))
        .note(Optional.ofNullable(input.note()))
        .player(input.player().toFigures())
        .build();
  }
}
