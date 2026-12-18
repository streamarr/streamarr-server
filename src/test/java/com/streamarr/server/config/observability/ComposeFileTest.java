package com.streamarr.server.config.observability;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Compose file tests")
class ComposeFileTest {

  @Test
  @DisplayName("Should name the missing image setting when Compose has no such service")
  void shouldNameTheMissingImageSettingWhenComposeHasNoSuchService() {
    assertThatThrownBy(() -> ComposeFile.image("no-such-service"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("docker-compose.yml")
        .hasMessageContaining("services.no-such-service.image");
  }
}
