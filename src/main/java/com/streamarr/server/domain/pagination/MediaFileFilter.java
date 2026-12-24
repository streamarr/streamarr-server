package com.streamarr.server.domain.pagination;

/** Whether a list needs media files: a movie's own, or those of a series' episodes. */
public enum MediaFileFilter {
  ANY,
  WITH_FILES
}
