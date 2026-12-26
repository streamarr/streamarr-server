package com.streamarr.server.services.events.notification;

/** Who reads the news of a share, which decides how its line names the Profile and Household. */
public enum ProfileShareReader {
  /** The Account whose own Profile is shared. */
  PROFILE_ACCOUNT,
  /**
   * A ProfileManager of the Profile, or the ServerAdmin that sent the share request, when the
   * Profile is not that Account's own.
   */
  PROFILE_MANAGER,
  /** A HouseholdAdmin of the Household that the Profile is shared with. */
  HOUSEHOLD_ADMIN
}
