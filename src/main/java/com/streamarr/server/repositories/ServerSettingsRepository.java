package com.streamarr.server.repositories;

import com.streamarr.server.domain.ServerSettings;
import com.streamarr.server.exceptions.ServerSettingsMissingException;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ServerSettingsRepository extends JpaRepository<ServerSettings, UUID> {

  /**
   * The id of the one settings row, which its migration creates once, so it names this database.
   */
  default UUID databaseId() {
    return findAll().stream()
        .findFirst()
        .map(ServerSettings::getId)
        .orElseThrow(ServerSettingsMissingException::new);
  }
}
