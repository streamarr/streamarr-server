package com.streamarr.server.services.concurrency;

import com.streamarr.server.services.concurrency.CpuPermitCount.DecidedBy;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.util.unit.DataSize;

/**
 * Chooses how many {@link CpuPermits} the server runs with. A positive configured count wins.
 * Otherwise the count is the smaller of the available processors and the maximum heap divided by
 * {@link #HEAP_PER_PERMIT}, rounded down, and at least one.
 */
@Builder
public record CpuPermitSizing(
    int configuredPermits, int availableProcessors, @NonNull DataSize maxHeap) {

  /** Room for one decoded image at the pixel limit, about 265 MB, and its resized variants. */
  public static final DataSize HEAP_PER_PERMIT = DataSize.ofMegabytes(512);

  public CpuPermitCount count() {
    if (configuredPermits > 0) {
      return new CpuPermitCount(configuredPermits, DecidedBy.SETTING);
    }

    var permitsTheHeapHolds = Math.max(1, maxHeap.toBytes() / HEAP_PER_PERMIT.toBytes());
    if (permitsTheHeapHolds < availableProcessors) {
      return new CpuPermitCount(Math.toIntExact(permitsTheHeapHolds), DecidedBy.HEAP);
    }

    return new CpuPermitCount(availableProcessors, DecidedBy.PROCESSORS);
  }
}
