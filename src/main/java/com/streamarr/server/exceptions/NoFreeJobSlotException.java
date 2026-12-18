package com.streamarr.server.exceptions;

public class NoFreeJobSlotException extends TranscodeException {

  public NoFreeJobSlotException() {
    super("Every connected transcode worker that can run this variant runs its last job");
  }
}
