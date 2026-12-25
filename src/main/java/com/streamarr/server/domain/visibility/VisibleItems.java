package com.streamarr.server.domain.visibility;

import com.streamarr.server.domain.pagination.MediaFilter;
import lombok.NonNull;

/** A Library's list as one Profile sees it: the items the filter admits and the policy shows. */
public record VisibleItems(
    @NonNull MediaFilter filter, @NonNull ContentVisibilityPolicy visibility) {

  /** The same list, named by {@link MediaFilter#listScope}. */
  public VisibleItems listScope() {
    return new VisibleItems(filter.listScope(), visibility);
  }
}
