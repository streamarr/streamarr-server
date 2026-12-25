package com.streamarr.server.graphql.dto;

import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileKind;
import java.util.UUID;
import lombok.Builder;

@Builder
public record ProfileAdministration(
    UUID id,
    String name,
    ProfileKind kind,
    Integer maximumAllowedRatingAge,
    String picture,
    boolean pinConfigured,
    boolean restricted,
    boolean personalProfile) {

  public static ProfileAdministration from(Profile profile, boolean personalProfile) {
    return ProfileAdministration.builder()
        .id(profile.getId())
        .name(profile.getName())
        .kind(profile.getKind())
        .maximumAllowedRatingAge(profile.getMaximumAllowedRatingAge())
        .picture(profile.getPicture())
        .pinConfigured(profile.hasEffectivePin())
        .restricted(profile.isRestricted())
        .personalProfile(personalProfile)
        .build();
  }
}
