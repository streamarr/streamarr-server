package com.streamarr.server.graphql.transport;

import com.streamarr.server.exceptions.InvalidIdException;
import com.streamarr.server.graphql.Ids;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.watchprogress.SessionProgressService;
import graphql.ExecutionResult;
import graphql.GraphQLError;
import graphql.execution.AbortExecutionException;
import graphql.execution.CoercedVariables;
import graphql.execution.ExecutionContext;
import graphql.execution.FieldCollector;
import graphql.execution.FieldCollectorParameters;
import graphql.execution.MergedField;
import graphql.execution.instrumentation.InstrumentationContext;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationExecuteOperationParameters;
import graphql.language.Argument;
import graphql.language.Field;
import graphql.language.ObjectValue;
import graphql.language.OperationDefinition.Operation;
import graphql.language.StringValue;
import graphql.language.Value;
import graphql.language.VariableReference;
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

  private static final String PLAYBACK_SESSION_ID = "playbackSessionId";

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
    var variables = executionContext.getCoercedVariables();
    var misrouted =
        rootFields(executionContext).stream()
            .map(field -> playbackSessionNamedBy(field, variables))
            .flatMap(Optional::stream)
            .anyMatch(named -> !ps.equals(Optional.of(named.toString())));
    if (misrouted) {
      return Optional.of(TransportRefusals.psMismatch());
    }

    return Optional.empty();
  }

  // The root fields that execution runs, collected as graphql-java collects them: fragments
  // spread, and @skip and @include applied. Their arguments stay for execution to coerce.
  private static List<Field> rootFields(ExecutionContext executionContext) {
    var schema = executionContext.getGraphQLSchema();
    var operation = executionContext.getOperationDefinition();
    var rootType =
        operation.getOperation() == Operation.MUTATION
            ? schema.getMutationType()
            : schema.getQueryType();
    var parameters =
        FieldCollectorParameters.newParameters()
            .schema(schema)
            .objectType(rootType)
            .fragments(executionContext.getFragmentsByName())
            .variables(executionContext.getCoercedVariables().toMap())
            .graphQLContext(executionContext.getGraphQLContext())
            .build();
    var collected = new FieldCollector().collectFields(parameters, operation.getSelectionSet());
    return collected.getSubFieldsList().stream().map(MergedField::getSingleField).toList();
  }

  // Create refuses an ID in any spelling but the canonical one with InvalidIdError, before it
  // starts anything, so only a canonical ID needs a matching ps.
  private Optional<UUID> playbackSessionNamedBy(Field field, CoercedVariables variables) {
    return switch (field.getName()) {
      case "playbackSession" ->
          argumentId(field, "id", variables).flatMap(OperationTransportInstrumentation::uuidOf);
      case "createPlaybackSession" -> inputId(field, variables).flatMap(Ids::canonicalUuid);
      case "reportPlaybackFormatFailure",
          "switchPlaybackAudioTrack",
          "switchPlaybackSubtitleTrack",
          "destroyPlaybackSession" ->
          inputId(field, variables).flatMap(OperationTransportInstrumentation::uuidOf);
      case "reportStreamSessionTimeline" ->
          argumentId(field, "sessionId", variables).flatMap(this::playbackSessionOfStreamSession);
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

  // Reads an ID as the client wrote it, a string literal or a variable's value, so that execution
  // alone coerces arguments and reports their errors. Any other value names no playback session.
  private static Optional<String> argumentId(Field field, String name, CoercedVariables variables) {
    return argument(field, name).flatMap(value -> idOf(value, variables));
  }

  private static Optional<String> inputId(Field field, CoercedVariables variables) {
    return argument(field, "input").flatMap(input -> playbackSessionIdIn(input, variables));
  }

  // The input is an object literal, or a variable whose value maps the input's fields.
  private static Optional<String> playbackSessionIdIn(Value<?> input, CoercedVariables variables) {
    return switch (input) {
      case ObjectValue literal ->
          literal.getObjectFields().stream()
              .filter(inputField -> inputField.getName().equals(PLAYBACK_SESSION_ID))
              .findFirst()
              .flatMap(inputField -> idOf(inputField.getValue(), variables));
      case VariableReference variable
          when variables.get(variable.getName()) instanceof Map<?, ?> fields ->
          stringOf(fields.get(PLAYBACK_SESSION_ID));
      default -> Optional.empty();
    };
  }

  private static Optional<Value<?>> argument(Field field, String name) {
    return field.getArguments().stream()
        .filter(argument -> argument.getName().equals(name))
        .<Value<?>>map(Argument::getValue)
        .findFirst();
  }

  private static Optional<String> idOf(Value<?> value, CoercedVariables variables) {
    return switch (value) {
      case StringValue literal -> Optional.of(literal.getValue());
      case VariableReference variable -> stringOf(variables.get(variable.getName()));
      default -> Optional.empty();
    };
  }

  private static Optional<String> stringOf(Object value) {
    return value instanceof String id ? Optional.of(id) : Optional.empty();
  }
}
