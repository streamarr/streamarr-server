package com.streamarr.server;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.streamarr.server.support.HeldResponses;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@ResourceLock("WireMock")
public abstract class AbstractWireMockIntegrationTest extends AbstractIntegrationTest {

  /** A fixed count, so tests that hold every CPU permit know how many there are. */
  protected static final int CONFIGURED_CPU_PERMITS = 4;

  protected static final HeldResponses heldResponses = new HeldResponses();
  protected static final WireMockServer wireMock =
      new WireMockServer(wireMockConfig().dynamicPort().extensions(heldResponses));

  static {
    wireMock.start();
  }

  @DynamicPropertySource
  static void configureWireMock(DynamicPropertyRegistry registry) {
    registry.add("tmdb.api.base-url", wireMock::baseUrl);
    registry.add("tmdb.image.base-url", wireMock::baseUrl);
    registry.add("tmdb.api.token", () -> "test-api-token");
    // The TMDB request rate would only pace these tests; RateLimitingInterceptorTest covers it.
    // No subclass can change it: Spring sets it after a subclass's @DynamicPropertySource, and a
    // dynamic property wins over @TestPropertySource.
    registry.add("tmdb.api.requests-per-second", () -> "10000");
    // A dynamic property wins over the CPU_PERMITS environment variable and the host's default.
    registry.add("cpu.permits", () -> CONFIGURED_CPU_PERMITS);
  }

  @AfterEach
  void sendHeldResponses() {
    heldResponses.reset();
  }
}
