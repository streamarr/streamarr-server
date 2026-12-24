package com.streamarr.server.services.auth;

import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.SessionRevocationReason;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.RefreshTokenRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PasswordChangeCompletionService {

  private final UserAccountRepository accountRepository;
  private final ProfileRepository profileRepository;
  private final AuthSessionRepository sessionRepository;
  private final RefreshTokenRepository tokenRepository;
  private final RefreshTokenService refreshTokenService;
  private final Clock clock;

  @Transactional
  public PasswordChangeResult complete(PasswordChangeCompletionCommand command) {
    // The new session refers to the selected Profile, which has to be locked before the Account.
    var selectedProfileId = sessionRepository.findSelectedProfileId(command.sessionId());
    selectedProfileId.ifPresent(profileRepository::lockById);
    if (!accountRepository.lockIfCredentialsUnchanged(
        command.accountId(), command.expectedPasswordHash())) {
      throw new AuthenticationRequiredException();
    }

    var account =
        accountRepository
            .findById(command.accountId())
            .orElseThrow(AuthenticationRequiredException::new);
    sessionRepository.lockAllByAccountId(account.getId());
    var callerSession =
        sessionRepository
            .lockById(command.sessionId())
            .filter(session -> session.mayManagePasswordOf(command.accountId()))
            .orElseThrow(AuthenticationRequiredException::new);

    accountRepository.replacePassword(account.getId(), command.newPasswordHash());
    accountRepository.refresh(account);

    var changedAt = clock.instant();
    sessionRepository
        .findByAccountId(account.getId())
        .forEach(session -> {
          sessionRepository.revoke(
              session.getId(), SessionRevocationReason.PASSWORD_CHANGE, changedAt);
          tokenRepository.revokeAllForSession(session.getId());
        });

    var issued =
        refreshTokenService.createSession(
            CreateAuthSessionCommand.builder()
                .accountId(account.getId())
                .deviceName(callerSession.getDeviceName())
                .contextHouseholdId(callerSession.getContextHouseholdId())
                .selectedProfileId(selectionIfUnchanged(callerSession, selectedProfileId))
                .build());

    return PasswordChangeResult.builder()
        .account(account)
        .session(issued.session())
        .rawRefreshToken(issued.rawToken())
        .build();
  }

  // The session may have selected another Profile before its row was locked. That Profile is not
  // locked and the person has left the first one, so the new session starts without a Profile.
  private static UUID selectionIfUnchanged(
      AuthSession callerSession, Optional<UUID> lockedProfileId) {
    return lockedProfileId
        .filter(profileId -> profileId.equals(callerSession.getSelectedProfileId()))
        .orElse(null);
  }
}
