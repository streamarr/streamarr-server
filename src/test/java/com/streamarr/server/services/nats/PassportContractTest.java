package com.streamarr.server.services.nats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.identity.v1.Passport;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Passport Contract Tests")
class PassportContractTest {

  @Test
  @DisplayName("Should name only the Account and the Profile when a Passport is described")
  void shouldNameOnlyTheAccountAndTheProfileWhenAPassportIsDescribed() {
    assertThat(Passport.getDescriptor().getFields())
        .extracting(
            FieldDescriptor::getNumber, FieldDescriptor::getName, FieldDescriptor::hasPresence)
        .containsExactly(tuple(1, "account_id", false), tuple(2, "profile_id", true));
  }

  @Test
  @DisplayName("Should read no Profile when an Account-only Passport is decoded")
  void shouldReadNoProfileWhenAnAccountOnlyPassportIsDecoded()
      throws InvalidProtocolBufferException {
    var accountId = UUID.randomUUID().toString();

    var decoded = roundTrip(Passport.newBuilder().setAccountId(accountId));

    assertThat(decoded.getAccountId()).isEqualTo(accountId);
    assertThat(decoded.hasProfileId()).isFalse();
  }

  @Test
  @DisplayName("Should read the Profile when a Passport that names one is decoded")
  void shouldReadTheProfileWhenAPassportThatNamesOneIsDecoded()
      throws InvalidProtocolBufferException {
    var profileId = UUID.randomUUID().toString();

    var decoded =
        roundTrip(
            Passport.newBuilder()
                .setAccountId(UUID.randomUUID().toString())
                .setProfileId(profileId));

    assertThat(decoded.hasProfileId()).isTrue();
    assertThat(decoded.getProfileId()).isEqualTo(profileId);
  }

  private static Passport roundTrip(Passport.Builder passport)
      throws InvalidProtocolBufferException {
    return Passport.parseFrom(passport.build().toByteArray());
  }
}
