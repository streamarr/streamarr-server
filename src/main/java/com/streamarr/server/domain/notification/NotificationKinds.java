package com.streamarr.server.domain.notification;

import java.util.Optional;
import java.util.Set;

/**
 * The kinds a stored Notification is read back by, through their stored names. A kind keeps its
 * name for good, but a newer server instance may store one that this instance does not know yet.
 */
public interface NotificationKinds {

  Optional<NotificationKind> kindNamed(String name);

  /** The stored name of each kind that this instance knows. */
  Set<String> names();
}
