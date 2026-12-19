package com.streamarr.server.graphql.transport;

import com.streamarr.server.services.streaming.playlist.StreamUrlQuery;
import java.util.Optional;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.server.WebSocketGraphQlRequest;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Records which transport carried each operation, and the request's ps, for {@link
 * OperationTransportInstrumentation}.
 */
@Component
class GraphQlTransportInterceptor implements WebGraphQlInterceptor {

  @Override
  public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
    var transport = transportOf(request);
    var ps =
        Optional.ofNullable(
                request.getUri().getQueryParams().getFirst(StreamUrlQuery.PLAYBACK_SESSION))
            .map(PlaybackSessionParameter::new);
    request.configureExecutionInput((input, builder) ->
        builder
            .graphQLContext(context -> {
              context.put(GraphQlTransport.class, transport);
              ps.ifPresent(parameter -> context.put(PlaybackSessionParameter.class, parameter));
            })
            .build());
    return chain.next(request);
  }

  private static GraphQlTransport transportOf(WebGraphQlRequest request) {
    if (request instanceof WebSocketGraphQlRequest) {
      return GraphQlTransport.WEBSOCKET;
    }

    return GraphQlTransport.HTTP;
  }
}
