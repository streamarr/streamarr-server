package com.streamarr.server.domain.subtitle;

public class NegativeLostLineCountException extends RuntimeException {

  public NegativeLostLineCountException(LostLineReason reason, long count) {
    super("A track cannot lose " + count + " lines for " + reason);
  }
}
