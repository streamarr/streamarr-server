package com.streamarr.server.domain.auth;

import com.streamarr.server.domain.BaseAuditableEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

/**
 * A Household that gets a new share request for the Profile when a LINK Account invitation is
 * accepted.
 */
@Entity
@Table(name = "account_invitation_share_household")
@Getter
@Setter
@SuperBuilder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class AccountInvitationShareHousehold
    extends BaseAuditableEntity<AccountInvitationShareHousehold> {

  private UUID invitationId;

  private UUID householdId;

  private String householdName;
}
