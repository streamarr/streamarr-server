package com.streamarr.server.services.identity;

import com.streamarr.server.domain.pagination.ListOrder;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.domain.pagination.SortValueKind;

/** The orders of the lists of a Profile's managers and of the invitations to manage Profiles. */
public final class ManagerListOrder {

  /** The Account whose own Personal Profile it is, then the direct managers by display name. */
  public static final ListOrder MANAGERS =
      ListOrder.builder().valueKind(SortValueKind.TEXT).direction(SortDirection.ASC).build();

  /** The newest invitation first, by when it was created. */
  public static final ListOrder INVITATIONS =
      ListOrder.builder().valueKind(SortValueKind.INSTANT).direction(SortDirection.DESC).build();

  private ManagerListOrder() {}
}
