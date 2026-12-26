package com.streamarr.server.services.identity;

/** Expected refusals of the sharing mutations, one sealed set per verb (ADR 0026). */
public final class ShareRejections {

  private ShareRejections() {}

  /**
   * A share request names its Household only by a share code, so a code that fails is refused as
   * one.
   */
  public sealed interface Request
      permits ProfileNotFound,
          ProfileRejections.ManagersOnly,
          ShareCodeRejections.ShareCodeRefused,
          AlreadyShared {}

  public sealed interface Accept
      permits ShareNotFound,
          ShareRequestNotPending,
          ShareRequestInvalidated,
          NoEligibleAdmin,
          NameConflict {}

  public sealed interface Decline permits ShareNotFound, ShareRequestNotPending {}

  public sealed interface Cancel permits ShareNotFound, ShareRequestNotPending {}

  public sealed interface End permits ShareNotFound, ShareNotActive, MembershipShareCannotEnd {}

  /** The audited ServerAdmin end adds the reason and fresh-reauthentication requirements. */
  public sealed interface AdministrativelyEnd
      permits ShareNotFound,
          ShareNotActive,
          MembershipShareCannotEnd,
          ReauthenticationRequired,
          ReasonRequired {}

  public record ProfileNotFound() implements Request {}

  /**
   * The Profile is already available in that Household; a pending share request is replaced, not
   * refused.
   */
  public record AlreadyShared() implements Request {}

  public record ShareNotFound() implements Accept, Decline, Cancel, End, AdministrativelyEnd {}

  public record ShareRequestNotPending() implements Accept, Decline, Cancel {}

  /**
   * The server withdrew the share request. Why is not part of the refusal: the share's invalidation
   * reason is for the Profile's side and ServerAdmins, and the target Household's HouseholdAdmins
   * accept.
   */
  public record ShareRequestInvalidated() implements Accept {}

  /** A Household hosting a restricted Profile holds an eligible HouseholdAdmin. */
  public record NoEligibleAdmin() implements Accept {}

  /** The Profile's name collides with another available Profile there. */
  public record NameConflict() implements Accept {}

  public record ShareNotActive() implements End, AdministrativelyEnd {}

  /** A structural share cannot end while the Account remains a member. */
  public record MembershipShareCannotEnd() implements End, AdministrativelyEnd {}

  public record ReauthenticationRequired() implements AdministrativelyEnd {}

  public record ReasonRequired() implements AdministrativelyEnd {}
}
