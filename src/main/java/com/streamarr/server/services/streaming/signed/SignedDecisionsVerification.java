package com.streamarr.server.services.streaming.signed;

import lombok.NonNull;

/** What verifying a stream URL's signed decisions against its request found. */
public sealed interface SignedDecisionsVerification {

  /** The server signed the decisions for the stream session and the playback token's Profile. */
  record Verified(@NonNull SignedDecisions decisions) implements SignedDecisionsVerification {}

  /** The decisions are not the server's, or they belong to another request. */
  record Rejected() implements SignedDecisionsVerification {}

  /** The server signed the decisions in a format version that this release does not read. */
  record UnknownFormatVersion() implements SignedDecisionsVerification {}
}
