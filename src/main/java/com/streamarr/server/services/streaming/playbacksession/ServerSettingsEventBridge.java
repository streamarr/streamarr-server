package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.events.serversettings.ServerSettingChangedEvent;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.settings.v1.ServerSettingsEvent;
import com.streamarr.settings.v1.UploadBudgetChanged;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Tells the other server instances through NATS that a ServerAdmin changed a server setting here,
 * and has this instance's announcer act on a setting that another instance names.
 */
@Component
@ConditionalOnNats
public class ServerSettingsEventBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final UploadBudgetUseAnnouncer uploadBudgetUse;

  @Builder
  ServerSettingsEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull UploadBudgetUseAnnouncer uploadBudgetUse) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.uploadBudgetUse = uploadBudgetUse;
    nats.subscribe(NatsSubject.SERVER_SETTINGS_EVENTS, this::receive);
    nats.whenReconnected(this::catchUp);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onServerSettingChanged(@NonNull ServerSettingChangedEvent event) {
    switch (event.setting()) {
      case UPLOAD_BUDGET -> publishUploadBudgetChanged();
    }
  }

  // While it was disconnected, this instance missed the changes of the others, and they missed the
  // ones that it saved.
  private void catchUp() {
    uploadBudgetUse.announceAfterASettingChange();
    publishUploadBudgetChanged();
  }

  private void publishUploadBudgetChanged() {
    nats.publish(
        NatsSubject.SERVER_SETTINGS_EVENTS,
        ServerSettingsEvent.newBuilder()
            .setServerInstanceId(serverInstance.id().toString())
            .setUploadBudgetChanged(UploadBudgetChanged.getDefaultInstance())
            .build());
  }

  private void receive(ServerSettingsEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case UPLOAD_BUDGET_CHANGED -> uploadBudgetUse.announceAfterASettingChange();
      case EVENT_NOT_SET -> {
        // A setting that a later version of the contract added.
      }
    }
  }
}
