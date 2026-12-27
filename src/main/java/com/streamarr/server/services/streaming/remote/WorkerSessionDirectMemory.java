package com.streamarr.server.services.streaming.remote;

import io.grpc.netty.shaded.io.netty.util.internal.PlatformDependent;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.BaseUnits;
import io.micrometer.core.instrument.binder.MeterBinder;

/**
 * Reports the direct memory of the workers' connections. {@code jvm.buffer.memory.used} misses it,
 * because Netty allocates and counts its buffers itself.
 */
public final class WorkerSessionDirectMemory implements MeterBinder {

  private static final String USED_METRIC =
      "streamarr.streaming.worker_sessions_direct_memory_used";
  private static final String LIMIT_METRIC =
      "streamarr.streaming.worker_sessions_direct_memory_limit";

  @Override
  public void bindTo(MeterRegistry registry) {
    Gauge.builder(USED_METRIC, PlatformDependent::usedDirectMemory)
        .description("Direct memory that the workers' connections hold")
        .baseUnit(BaseUnits.BYTES)
        .register(registry);
    Gauge.builder(LIMIT_METRIC, PlatformDependent::maxDirectMemory)
        .description("Direct memory at which the server drops a worker's connection")
        .baseUnit(BaseUnits.BYTES)
        .register(registry);
  }
}
