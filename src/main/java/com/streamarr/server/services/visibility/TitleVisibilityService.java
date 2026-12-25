package com.streamarr.server.services.visibility;

import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.repositories.media.TitleCertificationRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * Answers for titles known by their ids what the Profile's policy says (ADR 0015). A restricted
 * Profile gets the same answer for a hidden title and for an id that names no title, from the same
 * one query.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TitleVisibilityService {

  private final AuthorizationService authorizationService;
  private final TitleCertificationRepository titleCertificationRepository;

  /**
   * Whether the selected Profile may learn about the movie, series, season or episode. An
   * unrestricted Profile may ask about any id, so true does not mean that the title exists.
   */
  public boolean mayLookUp(AuthenticatedIdentity identity, UUID titleId) {
    return mayLookUp(authorizationService.contentVisibility(identity), titleId);
  }

  /**
   * Whether the selected Profile may learn of a change to the title. It may when it sees the title
   * now, and when it saw the title with the certifications that the change replaced or deleted.
   */
  public boolean mayLearnOfChange(
      AuthenticatedIdentity identity, UUID titleId, List<ContentRating> formerCertifications) {
    var policy = authorizationService.contentVisibility(identity);
    return policy.shows(formerCertifications) || mayLookUp(policy, titleId);
  }

  /**
   * Whether the selected Profile may start the file. No Profile with a ceiling may start a file
   * without a matched title, because nothing rates it.
   */
  public boolean mayPlay(AuthenticatedIdentity identity, MediaFile file) {
    var policy = authorizationService.contentVisibility(identity);
    if (file.getMediaId() == null) {
      return policy instanceof Unrestricted;
    }

    return mayLookUp(policy, file.getMediaId());
  }

  /** The titles among these that the selected Profile may learn about. */
  public Set<UUID> visibleTitles(AuthenticatedIdentity identity, Set<UUID> titleIds) {
    return visibleTitles(authorizationService.contentVisibility(identity), titleIds);
  }

  /** The same for a view that needs no selected Profile. Without one every title is visible. */
  public Set<UUID> visibleTitlesIfProfileSelected(
      AuthenticatedIdentity identity, Set<UUID> titleIds) {
    return visibleTitles(
        authorizationService.contentVisibilityIfProfileSelected(identity), titleIds);
  }

  private Set<UUID> visibleTitles(ContentVisibilityPolicy policy, Set<UUID> titleIds) {
    if (policy instanceof Unrestricted) {
      return titleIds;
    }

    return certificationsOf(titleIds).entrySet().stream()
        .filter(title -> policy.shows(title.getValue()))
        .map(Map.Entry::getKey)
        .collect(Collectors.toSet());
  }

  private boolean mayLookUp(ContentVisibilityPolicy policy, UUID titleId) {
    if (policy instanceof Unrestricted) {
      return true;
    }

    var certifications = certificationsOf(List.of(titleId));
    return certifications.containsKey(titleId) && policy.shows(certifications.get(titleId));
  }

  private Map<UUID, List<ContentRating>> certificationsOf(Collection<UUID> titleIds) {
    try {
      return titleCertificationRepository.findByTitleIds(titleIds);
    } catch (DataAccessException failure) {
      log.error("The certifications of {} titles could not be read", titleIds.size(), failure);
      throw new AuthorizationUnavailableException();
    }
  }
}
