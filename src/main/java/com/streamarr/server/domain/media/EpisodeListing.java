package com.streamarr.server.domain.media;

public enum EpisodeListing {
  UNCHECKED,
  LISTED,
  NOT_LISTED;

  public MediaFileStatus matchStatus() {
    return switch (this) {
      case NOT_LISTED -> MediaFileStatus.EPISODE_NOT_LISTED;
      case LISTED, UNCHECKED -> MediaFileStatus.MATCHED;
    };
  }
}
