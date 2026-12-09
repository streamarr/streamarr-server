package com.streamarr.server.services.mutation;

import java.util.List;
import java.util.function.Function;
import lombok.NonNull;

/**
 * The protocol-independent result of a mutation service (ADR 0026). Expected rejections are
 * results; exceptions are failures or request-wide denials. A rejected playback request may still
 * enqueue probe work (ADR 0032).
 */
public sealed interface Outcome<T, R> {

  /** Collapses the outcome into one value; the GraphQL adapter builds its payload this way. */
  default <V> V fold(Function<T, V> onAccepted, Function<List<R>, V> onRejected) {
    return switch (this) {
      case Accepted<T, R>(var result) -> onAccepted.apply(result);
      case Rejected<T, R>(var rejections) -> onRejected.apply(rejections);
    };
  }

  default <V> Outcome<V, R> map(Function<T, V> mapper) {
    return switch (this) {
      case Accepted<T, R>(var result) -> new Accepted<>(mapper.apply(result));
      case Rejected<T, R>(var rejections) -> new Rejected<>(rejections);
    };
  }

  record Accepted<T, R>(@NonNull T result) implements Outcome<T, R> {}

  record Rejected<T, R>(List<R> rejections) implements Outcome<T, R> {

    public Rejected {
      if (rejections.isEmpty()) {
        throw new IllegalArgumentException("A rejection needs at least one reason");
      }

      rejections = List.copyOf(rejections);
    }
  }

  static <T, R> Outcome<T, R> accepted(T result) {
    return new Accepted<>(result);
  }

  static <T, R> Outcome<T, R> rejected(List<R> rejections) {
    return new Rejected<>(rejections);
  }

  static <T, R> Outcome<T, R> rejected(R rejection) {
    return new Rejected<>(List.of(rejection));
  }
}
