package com.streamarr.server.services.library;

import com.streamarr.server.services.events.library.LibraryRemovedEvent;
import com.streamarr.server.services.streaming.playbacksession.RemovedMediaFileSessions;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
public class StreamingSessionCleanupListener {

  private final RemovedMediaFileSessions removedMediaFileSessions;

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onLibraryRemoved(LibraryRemovedEvent event) {
    removedMediaFileSessions.end(event.mediaFileIds());
  }
}
