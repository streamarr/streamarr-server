package com.streamarr.server.graphql.subscriptions;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Scheduler;

/**
 * Routes one subscription field's values to the operations registered for one key, such as a
 * Profile id, as {@link SubscriptionBroadcaster} does. The field's gauge is never tagged by key.
 */
public final class KeyedSubscriptionBroadcaster<K, T> {

  private final Map<K, Set<FluxSink<T>>> registrationsByKey = new ConcurrentHashMap<>();
  private final Set<FluxSink<T>> registrationsWithoutKey = ConcurrentHashMap.newKeySet();
  private final SubscriptionDelivery delivery;

  @Builder
  private KeyedSubscriptionBroadcaster(
      @NonNull String field,
      @NonNull MeterRegistry meterRegistry,
      @NonNull Scheduler deliveryScheduler,
      int operationBuffer) {
    this.delivery = new SubscriptionDelivery(field, deliveryScheduler, operationBuffer);
    var withoutKey = registrationsWithoutKey;
    delivery.countRegistrations(
        meterRegistry,
        registrationsByKey,
        byKey -> byKey.values().stream().mapToInt(Set::size).sum() + withoutKey.size());
  }

  /** The subscription field this broadcaster serves, as named in the schema. */
  public String field() {
    return delivery.field();
  }

  /**
   * A lazy registration for one key: subscribing registers the operation, cancelling or overflowing
   * releases it. The last release of a key removes the key.
   */
  public Flux<T> register(@NonNull K key) {
    return register(key, () -> true);
  }

  /**
   * Checks the scope after registering, so completing a scope concurrently with its existence check
   * cannot strand a registration. A missing scope completes without an initial value.
   */
  public Flux<T> register(@NonNull K key, @NonNull BooleanSupplier scopeExists) {
    return register(key, scopeExists, Optional::empty);
  }

  /**
   * The same for an operation that read something before it registered. Once it is registered,
   * {@code missed} tells whether a value came in between, and the operation alone gets that one.
   */
  public Flux<T> register(
      @NonNull K key, @NonNull BooleanSupplier scopeExists, @NonNull Supplier<Optional<T>> missed) {
    return delivery.register(sink -> {
      add(key, sink);
      sink.onDispose(() -> remove(key, sink));
      if (!scopeExists.getAsBoolean()) {
        sink.complete();
        return;
      }

      missed.get().ifPresent(sink::next);
    });
  }

  /**
   * A lazy registration under no key: the operation counts as registered, and no broadcast reaches
   * it. Cancelling releases it.
   */
  public Flux<T> registerWithoutKey() {
    return delivery.register(sink -> {
      registrationsWithoutKey.add(sink);
      sink.onDispose(() -> registrationsWithoutKey.remove(sink));
    });
  }

  /** Completes the key's current registrations after their already-queued values. */
  public void complete(@NonNull K key) {
    var registrations = registrationsByKey.remove(key);
    if (registrations == null) {
      return;
    }

    registrations.forEach(FluxSink::complete);
  }

  public void broadcast(@NonNull K key, T value) {
    var registrations = registrationsByKey.get(key);
    if (registrations == null) {
      return;
    }

    registrations.forEach(sink -> sink.next(value));
  }

  /**
   * Ends the operations of every key with an overflow, because they may have missed changes. An
   * operation registered under no key receives nothing, so it keeps running.
   */
  public void endForMissedChanges() {
    registrationsByKey
        .values()
        .forEach(registrations ->
            registrations.forEach(
                sink -> sink.error(SubscriptionOverflowException.missedChanges(field()))));
  }

  // compute serializes adding and removing per key, so a release that empties a key never drops a
  // registration that arrives at the same time.
  private void add(K key, FluxSink<T> sink) {
    registrationsByKey.compute(
        key,
        (_, registrations) -> {
          var sinks = registrations;
          if (sinks == null) {
            sinks = ConcurrentHashMap.newKeySet();
          }

          sinks.add(sink);
          return sinks;
        });
  }

  private void remove(K key, FluxSink<T> sink) {
    registrationsByKey.computeIfPresent(
        key,
        (_, registrations) -> {
          registrations.remove(sink);
          if (registrations.isEmpty()) {
            return null;
          }

          return registrations;
        });
  }
}
