package com.streamarr.server.services.library;

import com.streamarr.server.services.events.library.LibraryStatusChangedEvent;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Wakes the scans that wait for probes when a library's status changes on any server instance, as
 * when a ServerAdmin stops a scan, so each scan reads whether its stop is stored.
 */
@Component
@RequiredArgsConstructor
public class ScanStopListener {

  private final ProbeAttemptEnds attemptEnds;

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onLibraryStatusChanged(LibraryStatusChangedEvent event) {
    attemptEnds.forScans().wakeAll();
  }
}
