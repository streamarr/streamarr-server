package com.streamarr.server.controllers.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.services.auth.KnownClientTokenService;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.web.AuthCookies;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("IntegrationTest")
@DisplayName("Known Client Request Size Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class KnownClientRequestSizeIT extends AbstractIntegrationTest {

  // What a browser and a proxy in front of the server can add beside the cookies.
  private static final String OTHER_HEADERS = "x".repeat(1_024);

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private KnownClientTokenService knownClientTokens;
  @Autowired private JdbcTemplate jdbcTemplate;

  private TestIdentity identity;

  @BeforeEach
  void createIdentity() {
    identity = authTestSupport.createIdentity();
  }

  @AfterEach
  void deleteIdentityAndItsAttempts() {
    jdbcTemplate.update(
        "DELETE FROM credential_attempt WHERE account_id = ?", identity.account().getId());
    authTestSupport.deleteIdentity(identity);
  }

  @Test
  @DisplayName("Should accept the login when a browser keeps the most cookies that login leaves")
  void shouldAcceptLoginWhenBrowserKeepsMostCookiesThatLoginLeaves() throws Exception {
    var csrf = UUID.randomUUID().toString();
    var others =
        IntStream.range(0, 8)
            .mapToObj(_ -> cookieFor(UUID.randomUUID(), UUID.randomUUID()))
            .collect(Collectors.joining("; "));
    var cookies =
        String.join(
            "; ",
            others,
            cookieFor(identity.account().getId(), identity.account().getPasswordRevision()),
            AuthCookies.ACCESS_COOKIE + "=" + authTestSupport.profileBearer(identity),
            AuthCookies.CSRF_COOKIE + "=" + csrf);

    var request =
        HttpRequest.newBuilder(URI.create("http://localhost:%d/api/auth/login".formatted(port)))
            .header(HttpHeaders.CONTENT_TYPE, "application/json")
            .header(HttpHeaders.COOKIE, cookies)
            .header(AuthCookies.CSRF_HEADER, csrf)
            .header(HttpHeaders.USER_AGENT, OTHER_HEADERS)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    """
                    {"email": "%s", "password": "%s", "cookieMode": true}
                    """
                        .formatted(identity.account().getEmail(), authTestSupport.password())))
            .build();

    try (var client = HttpClient.newHttpClient()) {
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());

      assertThat(response.statusCode())
          .as("%d bytes of cookies: %s", cookies.length(), response.body())
          .isEqualTo(200);
    }
  }

  private String cookieFor(UUID accountId, UUID passwordRevision) {
    return AuthCookies.knownClientCookie(accountId)
        + "="
        + knownClientTokens.issue(accountId, passwordRevision).value();
  }
}
