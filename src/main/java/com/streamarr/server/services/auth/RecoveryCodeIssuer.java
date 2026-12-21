package com.streamarr.server.services.auth;

import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.repositories.auth.SecurityAuditEventRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RecoveryCodeIssuer {
  private final UserAccountRepository accounts;
  private final SecurityAuditEventRepository audit;
  private final OpaqueOneTimeCodes codes;

  // The caller already owns the Account row and the transaction that established authority.
  String issue(UUID accountId, String operation) {
    var issued = codes.issue();
    accounts.replaceRecoveryCode(accountId, issued.publicId(), issued.digest());
    audit.append(
        SecurityAuditEntry.builder()
            .actorAccountId(accountId)
            .operation(operation)
            .resource("accountId", accountId)
            .build());
    return issued.code();
  }
}
