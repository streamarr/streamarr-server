package com.streamarr.server.services.library;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.streamarr.probe.v1.ProbeAttemptEnded;
import com.streamarr.probe.v1.ProbeEvent;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Publishes the end of each probe attempt on this server instance to the other instances through
 * NATS, and signals the ends that they publish to this instance's waiting playback requests and
 * scans. A waiting scan reads all of its pending probes after a reconnect.
 */
@Component
@ConditionalOnNats
public class ProbeEventBridge extends AbstractSchedulerListener {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final ProbeAttemptEnds attemptEnds;

  @Builder
  ProbeEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull ProbeAttemptEnds attemptEnds) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.attemptEnds = attemptEnds;
    nats.subscribe(NatsSubject.PROBE_EVENTS, this::receive);
    var scanEvents = attemptEnds.forScans();
    scanEvents.receiveWhile(nats::isConnected);
    nats.whenReconnected(scanEvents::wakeAll);
  }

  @Override
  public void onExecutionComplete(ExecutionComplete executionComplete) {
    var instance = executionComplete.getExecution().taskInstance;
    if (!MediaProbeTask.NAME.equals(instance.getTaskName())) {
      return;
    }

    var ended = ProbeAttemptEnded.newBuilder().setMediaFileId(instance.getId());
    nats.publish(
        NatsSubject.PROBE_EVENTS,
        ProbeEvent.newBuilder()
            .setServerInstanceId(serverInstance.id().toString())
            .setProbeAttemptEnded(ended)
            .build());
  }

  private void receive(ProbeEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case PROBE_ATTEMPT_ENDED ->
          attemptEnds.signalEnd(UUID.fromString(event.getProbeAttemptEnded().getMediaFileId()));
      case EVENT_NOT_SET -> {
        // An event that a later version of the contract added.
      }
    }
  }
}
