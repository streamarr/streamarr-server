package com.streamarr.server.graphql.transport;

import com.streamarr.server.exceptions.InvalidIdException;
import com.streamarr.server.graphql.Ids;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.watchprogress.SessionProgressService;
import graphql.ExecutionResult;
import graphql.GraphQLError;
import graphql.execution.AbortExecutionException;
import graphql.execution.ExecutionContext;
import graphql.execution.instrumentation.InstrumentationContext;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationExecuteOperationParameters;
import graphql.language.OperationDefinition.Operation;
import graphql.normalized.ExecutableNormalizedField;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Subscriptions run only over the WebSocket, queries and mutations only over HTTP: over the socket
 * they would skip the CSRF filter and keep the handshake's authority. A playback query or mutation
 * names its playback session in ps (ADR 0119). A refused operation changes nothing.
 */
@Component
@RequiredArgsConstructor
class OperationTransportInstrumentation extends SimplePerformantInstrumentation {

  private final AuthorizationService authorizationService;
  private final SessionProgressService sessionProgressService;

  @Override
  public InstrumentationContext<ExecutionResult> beginExecuteOperation(
      InstrumentationExecuteOperationParameters parameters, InstrumentationState state) {
    var executionContext = parameters.getExecutionContext();
    // In-process execution, such as the DGS query executor, passes no transport handler.
    Optional<GraphQlTransport> transport =
        executionContext.getGraphQLContext().getOrEmpty(GraphQlTransport.class);
    var refusal = transport.flatMap(carrier -> refusal(executionContext, carrier));
    if (refusal.isPresent()) {
      throw new AbortExecutionException(List.of(refusal.get()));
    }

    return super.beginExecuteOperation(parameters, state);
  }

  private Optional<GraphQLError> refusal(
      ExecutionContext executionContext, GraphQlTransport transport) {
    var operation = executionContext.getOperationDefinition().getOperation();
    var isSubscription = operation == Operation.SUBSCRIPTION;
    if (transport == GraphQlTransport.HTTP && isSubscription) {
      return Optional.of(TransportRefusals.websocketRequired());
    }

    if (transport == GraphQlTransport.WEBSOCKET && !isSubscription) {
      return Optional.of(TransportRefusals.httpRequired());
    }

    if (isSubscription) {
      return Optional.empty();
    }

    return psRefusal(executionContext);
  }

  // The gateway routes by ps, so a playback operation whose ps names another playback session, or
  // none, may have reached a server instance that does not hold its playback session.
  private Optional<GraphQLError> psRefusal(ExecutionContext executionContext) {
    var ps =
        executionContext
            .getGraphQLContext()
            .<PlaybackSessionParameter>getOrEmpty(PlaybackSessionParameter.class)
            .map(PlaybackSessionParameter::value);
    var misrouted =
        executionContext.getNormalizedQueryTree().get().getTopLevelFields().stream()
            .map(this::playbackSessionNamedBy)
            .flatMap(Optional::stream)
            .anyMatch(named -> !ps.equals(Optional.of(named.toString())));
    if (misrouted) {
      return Optional.of(TransportRefusals.psMismatch());
    }

    return Optional.empty();
  }

  // Create refuses an ID in any spelling but the canonical one with InvalidIdError, before it
  // starts anything, so only a canonical ID needs a matching ps.
  private Optional<UUID> playbackSessionNamedBy(ExecutableNormalizedField field) {
    var arguments = field.getResolvedArguments();
    return switch (field.getName()) {
      case "playbackSession" -> uuidOf(idArgument(arguments, "id"));
      case "createPlaybackSession" ->
          Ids.canonicalUuid(idArgument(inputArgument(arguments), "playbackSessionId"));
      case "reportPlaybackFormatFailure",
          "switchPlaybackAudioTrack",
          "switchPlaybackSubtitleTrack",
          "destroyPlaybackSession" ->
          uuidOf(idArgument(inputArgument(arguments), "playbackSessionId"));
      case "reportStreamSessionTimeline" ->
          playbackSessionOfStreamSession(idArgument(arguments, "sessionId"));
      default -> Optional.empty();
    };
  }

  // A stream session that this server instance lacks, or that another Profile owns, keeps the
  // missing-session answer of the timeline report.
  private Optional<UUID> playbackSessionOfStreamSession(String streamSessionId) {
    return uuidOf(streamSessionId)
        .flatMap(id ->
            sessionProgressService.playbackSessionOf(authorizationService.currentIdentity(), id));
  }

  // Parses as execution does, so only an ID that execution refuses as malformed goes unchecked.
  private static Optional<UUID> uuidOf(String id) {
    try {
      return Optional.of(Ids.parseUuid(id));
    } catch (InvalidIdException _) {
      return Optional.empty();
    }
  }

  // The schema declares each of these arguments ID!, which graphql-java coerces to a String.
  private static String idArgument(Map<String, ?> arguments, String name) {
    return (String) arguments.get(name);
  }

  // An input object argument coerces to a map of its fields.
  @SuppressWarnings("unchecked")
  private static Map<String, ?> inputArgument(Map<String, ?> arguments) {
    return (Map<String, ?>) arguments.get("input");
  }
}
