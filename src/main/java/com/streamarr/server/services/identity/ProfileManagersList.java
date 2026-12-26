package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.pagination.PagedList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The Accounts that manage one Profile: the Account whose own Personal Profile it is first, then
 * the direct managers by display name without regard to case.
 */
@Component
@RequiredArgsConstructor
public class ProfileManagersList implements PagedList<UserAccount, UUID> {

  private final UserAccountRepository userAccountRepository;

  @Override
  public ListOrder order(UUID profileId) {
    return ManagerListOrder.MANAGERS;
  }

  @Override
  public List<Row<UserAccount>> rowsBeyond(UUID profileId, Seek seek) {
    return userAccountRepository.rowsManaging(profileId, seek);
  }

  /** The Account's row in the list, or empty while the Account does not manage the Profile. */
  Optional<Row<UserAccount>> rowOf(UUID profileId, UUID accountId) {
    return userAccountRepository.findRowManaging(profileId, accountId);
  }
}
