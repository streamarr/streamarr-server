package com.streamarr.server.services.architecturefixture;

import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;

/** A service that takes a manager's grant through the repository, not the lifecycle. */
@RequiredArgsConstructor
public class DirectManagerGrantWriteFixture {

  private final ProfileManagerRepository managerRepository;

  @SuppressWarnings("java:S1144") // ArchUnit inspects this uninvoked bytecode fixture.
  private boolean removeManager(UUID accountId, UUID profileId) {
    return managerRepository.tryRevokeDirectManagement(accountId, profileId);
  }
}
