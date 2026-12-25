package com.streamarr.server.services.events.serversettings;

import lombok.NonNull;

/** A ServerAdmin saved a server setting. Listeners read its current value. */
public record ServerSettingChangedEvent(@NonNull Setting setting) {
  public enum Setting {
    UPLOAD_BUDGET
  }
}
