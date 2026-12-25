package com.streamarr.server.fixtures;

import com.streamarr.server.domain.pagination.MediaFilter;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;
import com.streamarr.server.domain.visibility.VisibleItems;

public final class VisibleItemsFixture {

  private VisibleItemsFixture() {}

  /** The list as a Profile without a Content Ceiling sees it. */
  public static VisibleItems everyItem(MediaFilter filter) {
    return new VisibleItems(filter, new Unrestricted());
  }
}
