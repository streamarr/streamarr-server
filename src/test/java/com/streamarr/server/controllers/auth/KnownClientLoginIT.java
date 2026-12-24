package com.streamarr.server.controllers.auth;

import static com.streamarr.server.support.AuthTestSupport.remoteAddr;
import static com.streamarr.server.support.KnownClientCookieMatchers.csrfCookieLivesAsLongAsKnownClientCookie;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.services.auth.KnownClient;
import com.streamarr.server.services.auth.KnownClientTokenService;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.CredentialAttemptSource;
import com.streamarr.server.web.AuthCookies;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

@Tag("IntegrationTest")
@DisplayName("Known Client Login Integration Tests")
class KnownClientLoginIT extends AbstractIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private KnownClientTokenService knownClientTokens;
  @Autowired private AuthTokenProperties tokenProperties;
  @Autowired private JdbcTemplate jdbcTemplate;

  private final CredentialAttemptSource source = new CredentialAttemptSource();
  private TestIdentity identity;

  @BeforeEach
  void createIdentity() {
    identity = authTestSupport.createIdentity();
  }

  @AfterEach
  void deleteIdentity() {
    source.deleteAttempts(jdbcTemplate);
    authTestSupport.deleteIdentity(identity);
  }

  @Test
  @DisplayName("Should make the app a new known client when it signs in")
  void shouldMakeAppNewKnownClientWhenItSignsIn() throws Exception {
    var first = signInApp();
    var second = signInApp();

    assertThat(List.of(first, second))
        .allSatisfy(
            client -> assertThat(client.knowsPasswordOf(identity.account())).as("usable").isTrue());
    assertThat(first.id()).isNotEqualTo(second.id());
  }

  private KnownClient signInApp() throws Exception {
    var response = login(appLogin(null)).andExpect(status().isOk()).andReturn().getResponse();

    assertThat(knownClientCookiesIn(response)).isEmpty();
    var token = objectMapper.readTree(response.getContentAsString()).path("knownClientToken");
    return knownClientTokens.verify(token.asString()).orElseThrow();
  }

  @Test
  @DisplayName("Should store one cookie for each Account when a browser signs in to both")
  void shouldStoreOneCookieForEachAccountWhenBrowserSignsInToBoth() throws Exception {
    var member = authTestSupport.createHouseholdMemberIdentity(identity);

    var forIdentity = signInBrowser(identity);
    var forMember = signInBrowser(member);

    assertThat(forIdentity.getName())
        .isEqualTo("streamarr_known_client_" + identity.account().getId());
    assertThat(forMember.getName()).isEqualTo("streamarr_known_client_" + member.account().getId());
    assertThat(List.of(forIdentity, forMember))
        .allSatisfy(stored -> {
          assertThat(stored.isHttpOnly()).isTrue();
          assertThat(stored.getSecure()).isTrue();
          assertThat(stored.getAttribute("SameSite")).isEqualTo("Strict");
          assertThat(stored.getPath()).isEqualTo("/api/auth/login");
          assertThat(Duration.ofSeconds(stored.getMaxAge()))
              .isEqualTo(tokenProperties.knownClientTokenTtl());
        });
  }

  private Cookie signInBrowser(TestIdentity person) throws Exception {
    var response =
        login(browserLogin(person, null))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.knownClientToken").doesNotExist())
            .andExpect(csrfCookieLivesAsLongAsKnownClientCookie())
            .andReturn()
            .getResponse();
    assertThat(knownClientCookiesIn(response)).hasSize(1);
    return knownClientCookiesIn(response).getFirst();
  }

  @Test
  @DisplayName("Should apply the public limit when the token arrives by the other carrier")
  void shouldApplyPublicLimitWhenTokenArrivesByOtherCarrier() throws Exception {
    var token = knownClientTokens.issueFor(identity.account()).value();
    var stored = knownClientCookie(token);
    var csrf = csrfCookie();
    useUpPublicLimit();

    login(browserLogin(identity, token)).andExpect(status().isTooManyRequests());
    login(withCsrf(appLogin(null), csrf).cookie(stored)).andExpect(status().isTooManyRequests());
    login(appLogin(token)).andExpect(status().isOk());
    login(withCsrf(browserLogin(identity, null), csrf).cookie(stored)).andExpect(status().isOk());
  }

  @Test
  @DisplayName("Should sign in a known browser when its CSRF cookie is gone")
  void shouldSignInKnownBrowserWhenItsCsrfCookieIsGone() throws Exception {
    // A browser can drop one cookie and keep the other. Loading the login page restores this one.
    var stored = knownClientCookie(knownClientTokens.issueFor(identity.account()).value());
    useUpPublicLimit();

    login(browserLogin(identity, null).cookie(stored))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("CSRF_TOKEN_REQUIRED"));
    var csrf = csrfCookie();
    login(withCsrf(browserLogin(identity, null), csrf).cookie(stored)).andExpect(status().isOk());
  }

  @Test
  @DisplayName("Should keep the browser known when it signs out")
  void shouldKeepBrowserKnownWhenItSignsOut() throws Exception {
    var response =
        login(browserLogin(identity, null)).andExpect(status().isOk()).andReturn().getResponse();
    var csrf = response.getCookie(AuthCookies.CSRF_COOKIE);

    var signedOut =
        mockMvc
            .perform(
                withCsrf(post("/api/auth/refresh/revoke"), csrf)
                    .cookie(response.getCookie(AuthCookies.REFRESH_COOKIE)))
            .andExpect(status().isNoContent())
            .andExpect(cookie().maxAge(AuthCookies.REFRESH_COOKIE, 0))
            .andReturn()
            .getResponse();

    assertThat(knownClientCookiesIn(signedOut)).isEmpty();
  }

  @Test
  @DisplayName("Should give no known-client token when a session is refreshed or reauthenticated")
  void shouldGiveNoKnownClientTokenWhenSessionIsRefreshedOrReauthenticated() throws Exception {
    var signedIn =
        login(browserLogin(identity, null)).andExpect(status().isOk()).andReturn().getResponse();
    var csrf = signedIn.getCookie(AuthCookies.CSRF_COOKIE);

    var refreshed =
        mockMvc
            .perform(
                withCsrf(post("/api/auth/refresh"), csrf)
                    .contentType(MediaType.APPLICATION_JSON)
                    .cookie(signedIn.getCookie(AuthCookies.REFRESH_COOKIE)))
            .andExpect(status().isOk())
            .andExpect(cookie().exists(AuthCookies.REFRESH_COOKIE))
            .andReturn()
            .getResponse();
    var reauthenticated =
        mockMvc
            .perform(
                withCsrf(post("/api/auth/reauth"), csrf)
                    .contentType(MediaType.APPLICATION_JSON)
                    .cookie(signedIn.getCookie(AuthCookies.ACCESS_COOKIE))
                    .content(
                        """
                        {"password": "%s"}
                        """
                            .formatted(authTestSupport.password())))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse();
    var refreshedApp =
        mockMvc
            .perform(
                post("/api/auth/refresh")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """
                        {"refreshToken": "%s"}
                        """
                            .formatted(identity.rawRefreshToken())))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse();

    assertThat(List.of(refreshed, reauthenticated, refreshedApp))
        .allSatisfy(response -> {
          assertThat(knownClientCookiesIn(response)).isEmpty();
          assertThat(response.getContentAsString()).doesNotContain("knownClientToken");
        });
  }

  @Test
  @DisplayName("Should drop a cookie that no longer verifies when the browser signs in")
  void shouldDropCookieThatNoLongerVerifiesWhenBrowserSignsIn() throws Exception {
    var another = knownClientTokens.issue(UUID.randomUUID(), UUID.randomUUID());
    var valid = new Cookie(AuthCookies.knownClientCookie(another.accountId()), another.value());
    var unreadable = new Cookie("streamarr_known_client_unreadable", "not-a-token");
    var csrf = csrfCookie();

    var refused =
        login(withCsrf(browserLogin(identity, null, "wrong"), csrf).cookie(valid, unreadable))
            .andExpect(status().isUnauthorized())
            .andReturn()
            .getResponse();
    var signedIn =
        login(withCsrf(browserLogin(identity, null), csrf).cookie(valid, unreadable))
            .andExpect(status().isOk())
            .andExpect(cookie().maxAge(unreadable.getName(), 0))
            .andExpect(cookie().path(unreadable.getName(), "/api/auth/login"))
            .andReturn()
            .getResponse();

    assertThat(knownClientCookiesIn(refused)).isEmpty();
    assertThat(knownClientCookiesIn(signedIn))
        .extracting(Cookie::getName)
        .containsExactlyInAnyOrder(
            AuthCookies.knownClientCookie(identity.account().getId()), unreadable.getName());
  }

  private void useUpPublicLimit() throws Exception {
    for (var i = 0; i < 5; i++) {
      login(browserLogin(identity, null, "wrong")).andExpect(status().isUnauthorized());
    }

    login(browserLogin(identity, null)).andExpect(status().isTooManyRequests());
  }

  private ResultActions login(MockHttpServletRequestBuilder request) throws Exception {
    return mockMvc.perform(request.with(remoteAddr(source.address())));
  }

  private MockHttpServletRequestBuilder appLogin(String knownClientToken) {
    return loginRequest(
        LoginRequest.builder()
            .email(identity.account().getEmail())
            .password(authTestSupport.password())
            .knownClientToken(knownClientToken)
            .build());
  }

  private MockHttpServletRequestBuilder browserLogin(TestIdentity person, String bodyToken) {
    return browserLogin(person, bodyToken, authTestSupport.password());
  }

  private MockHttpServletRequestBuilder browserLogin(
      TestIdentity person, String bodyToken, String password) {
    return loginRequest(
        LoginRequest.builder()
            .email(person.account().getEmail())
            .password(password)
            .knownClientToken(bodyToken)
            .cookieMode(true)
            .build());
  }

  private MockHttpServletRequestBuilder loginRequest(LoginRequest request) {
    return post("/api/auth/login")
        .contentType(MediaType.APPLICATION_JSON)
        .content(objectMapper.writeValueAsString(request));
  }

  private Cookie knownClientCookie(String token) {
    return new Cookie(AuthCookies.knownClientCookie(identity.account().getId()), token);
  }

  private Cookie csrfCookie() throws Exception {
    return mockMvc
        .perform(get("/api/auth/status"))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getCookie(AuthCookies.CSRF_COOKIE);
  }

  private static MockHttpServletRequestBuilder withCsrf(
      MockHttpServletRequestBuilder request, Cookie csrf) {
    return request.cookie(csrf).header(AuthCookies.CSRF_HEADER, csrf.getValue());
  }

  private static List<Cookie> knownClientCookiesIn(MockHttpServletResponse response) {
    assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
    return List.of(response.getCookies()).stream()
        .filter(stored -> AuthCookies.isKnownClientCookie(stored.getName()))
        .toList();
  }
}
