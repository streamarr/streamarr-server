package com.streamarr.server.graphql.transport;

import com.netflix.graphql.types.errors.ErrorType;
import com.streamarr.server.graphql.CodedGraphQlErrors;
import graphql.GraphQLError;
import org.springframework.util.unit.DataSize;

/** The documented errors for a request that the GraphQL transport refuses before it executes. */
final class TransportRefusals {

  private TransportRefusals() {}

  static GraphQLError websocketRequired() {
    return CodedGraphQlErrors.withCode(
        ErrorType.BAD_REQUEST,
        "WEBSOCKET_REQUIRED",
        "Subscriptions use the graphql-transport-ws WebSocket on /graphql.");
  }

  static GraphQLError httpRequired() {
    return CodedGraphQlErrors.withCode(
        ErrorType.BAD_REQUEST, "HTTP_REQUIRED", "Queries and mutations use HTTP POST on /graphql.");
  }

  static GraphQLError requestTooLarge(DataSize limit) {
    return CodedGraphQlErrors.withCode(
        ErrorType.BAD_REQUEST,
        "REQUEST_TOO_LARGE",
        "The request body is longer than the server's limit of %d bytes."
            .formatted(limit.toBytes()));
  }

  static GraphQLError psMismatch() {
    return CodedGraphQlErrors.withCode(
        ErrorType.BAD_REQUEST,
        "PS_MISMATCH",
        "A playback query or mutation sends the ID of its playback session as the ps query"
            + " parameter.");
  }
}
