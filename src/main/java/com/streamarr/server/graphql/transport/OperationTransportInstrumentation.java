package com.streamarr.server.graphql.transport;

import graphql.ExecutionResult;
import graphql.GraphQLError;
import graphql.execution.AbortExecutionException;
import graphql.execution.instrumentation.InstrumentationContext;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationExecuteOperationParameters;
import graphql.language.OperationDefinition.Operation;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Subscriptions run only over the WebSocket, queries and mutations only over HTTP: over the socket
 * they would skip the CSRF filter and keep the handshake's authority. A refused operation changes
 * nothing.
 */
@Component
class OperationTransportInstrumentation extends SimplePerformantInstrumentation {

  @Override
  public InstrumentationContext<ExecutionResult> beginExecuteOperation(
      InstrumentationExecuteOperationParameters parameters, InstrumentationState state) {
    var executionContext = parameters.getExecutionContext();
    var operation = executionContext.getOperationDefinition().getOperation();
    // In-process execution, such as the DGS query executor, passes no transport handler.
    Optional<GraphQlTransport> transport =
        executionContext.getGraphQLContext().getOrEmpty(GraphQlTransport.class);
    var refusal = transport.flatMap(carrier -> refusal(operation, carrier));
    if (refusal.isPresent()) {
      throw new AbortExecutionException(List.of(refusal.get()));
    }

    return super.beginExecuteOperation(parameters, state);
  }

  private static Optional<GraphQLError> refusal(Operation operation, GraphQlTransport transport) {
    var isSubscription = operation == Operation.SUBSCRIPTION;
    if (transport == GraphQlTransport.HTTP && isSubscription) {
      return Optional.of(TransportRefusals.websocketRequired());
    }

    if (transport == GraphQlTransport.WEBSOCKET && !isSubscription) {
      return Optional.of(TransportRefusals.httpRequired());
    }

    return Optional.empty();
  }
}
