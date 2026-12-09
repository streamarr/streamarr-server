package com.streamarr.server.graphql.subscriptions;

import graphql.execution.DataFetcherExceptionHandler;
import graphql.execution.DataFetcherExceptionHandlerParameters;
import graphql.execution.DataFetcherResult;
import graphql.schema.DataFetchingEnvironment;
import java.util.function.Supplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Reads the payload of one delivery of a subscription field. A read that fails becomes the errors
 * of that delivery, as a failed query field does, so the operation stays open for the next one.
 */
@Component
@RequiredArgsConstructor
public class SubscriptionPayloads {

  private final DataFetcherExceptionHandler exceptionHandler;

  /** The read's payload, or no payload and the read's failure as the errors of the field. */
  public <T> DataFetcherResult<T> read(
      @NonNull DataFetchingEnvironment field, @NonNull Supplier<T> payload) {
    var delivery = DataFetcherResult.<T>newResult();
    try {
      return delivery.data(payload.get()).build();
    } catch (RuntimeException failure) {
      var handled =
          exceptionHandler
              .handleException(
                  DataFetcherExceptionHandlerParameters.newExceptionParameters()
                      .dataFetchingEnvironment(field)
                      .exception(failure)
                      .build())
              .join();
      return delivery.errors(handled.getErrors()).build();
    }
  }
}
