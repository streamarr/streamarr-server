package com.streamarr.server.services.auth;

import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * One full-cost Argon2 burn for every rejection without a real comparison, so timing cannot tell
 * them apart. Its hash is encoded at startup with the live parameters, so a burn costs the same.
 */
@Component
public class PasswordTimingEqualizer {

  private final PasswordEncoder passwordEncoder;
  private final String equalizerHash;

  public PasswordTimingEqualizer(PasswordEncoder passwordEncoder) {
    this.passwordEncoder = passwordEncoder;
    this.equalizerHash = passwordEncoder.encode(UUID.randomUUID().toString());
  }

  /** Runs one full-cost comparison against the equalizer hash; the result is discarded. */
  public void burn(String password) {
    passwordEncoder.matches(password, equalizerHash);
  }
}
