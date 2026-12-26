package com.streamarr.server.services.visibility;

import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;
import com.streamarr.server.repositories.media.TitleCertificationRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Answers for a single title what the Profile's policy says (ADR 0015). A restricted Profile gets
 * the same answer for a hidden title and for an id that names no title, from the same one query.
 */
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

  private boolean mayLookUp(ContentVisibilityPolicy policy, UUID titleId) {
    if (policy instanceof Unrestricted) {
      return true;
    }

    var certifications = titleCertificationRepository.findByTitleIds(List.of(titleId));
    return certifications.containsKey(titleId) && policy.shows(certifications.get(titleId));
  }
}
