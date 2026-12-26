package com.streamarr.server.repositories.auth;

import com.streamarr.server.domain.auth.Household;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface HouseholdRepositoryCustom {

  void refresh(Household household);

  /** Households beyond the position of the seek, ordered by lowercased name, then ID. */
  List<Row<Household>> rowsBeyond(Seek seek);

  /**
   * The Households the Account may use beyond the seek: its own Household first, then the
   * Households its Personal Profile is actively shared into, by lowercased name, then ID.
   */
  List<Row<Household>> rowsUsableBy(UUID accountId, Seek seek);

  /**
   * Locks the Household row for the caller's transaction, serializing destructive transitions.
   * False when the Household no longer exists after a competing transaction commits.
   */
  boolean lockById(UUID householdId);

  /**
   * Holds the Household row FOR NO KEY UPDATE until the caller's transaction ends, so issues of
   * share codes for one Household run one after another, while writes that only reference the
   * Household go on. False when the Household does not exist.
   */
  boolean lockForShareCodeIssue(UUID householdId);

  /** Locks existing Households in database ID order until the caller's transaction ends. */
  Set<UUID> lockByIds(Set<UUID> householdIds);

  /**
   * The Household's name as it is stored now, read as a scalar so a managed copy loaded earlier in
   * the transaction cannot answer instead. Empty when the Household does not exist.
   */
  Optional<String> findNameById(UUID householdId);

  /**
   * @return true when the Household existed and was renamed
   */
  boolean tryRename(UUID householdId, String name);
}
