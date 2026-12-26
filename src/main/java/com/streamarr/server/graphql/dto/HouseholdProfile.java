package com.streamarr.server.graphql.dto;

import com.streamarr.server.services.identity.HouseholdProfileDetails;

public record HouseholdProfile(
    ProfileAdministration profile, boolean visitingProfile, boolean locked, boolean available) {

  public static HouseholdProfile from(HouseholdProfileDetails details) {
    return new HouseholdProfile(
        ProfileAdministration.from(
            details.administration().profile(), details.administration().personalProfile()),
        details.visitingProfile(),
        details.locked(),
        details.available());
  }
}
