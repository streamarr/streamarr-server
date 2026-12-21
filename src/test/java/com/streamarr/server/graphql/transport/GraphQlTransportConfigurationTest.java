package com.streamarr.server.graphql.transport;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fakes.FakeTaskScheduler;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.properties.CanonicalBaseUrl;
import com.streamarr.server.properties.GraphQlHttpProperties;
import com.streamarr.server.properties.SubscriptionProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.boot.graphql.autoconfigure.GraphQlProperties;
import org.springframework.boot.servlet.filter.OrderedFormContentFilter;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.graphql.server.WebGraphQlHandler;
import org.springframework.graphql.server.webmvc.GraphQlWebSocketHandler;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

@Tag("UnitTest")
@DisplayName("GraphQL Transport Configuration Tests")
class GraphQlTransportConfigurationTest {

  private static final String KEEP_ALIVE = "spring.graphql.websocket.keep-alive";
  // Far below the 256KB default, so a registration that ignored the setting would show.
  private static final int LIMIT_BYTES = 8;

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withUserConfiguration(
              GraphQlTransportConfiguration.class, GraphQlPropertiesConfiguration.class)
          .withBean(
              WebGraphQlHandler.class, () -> WebGraphQlHandler.builder(_ -> Mono.empty()).build())
          .withBean(JsonMapper.class, JsonMapper::new)
          .withBean(CanonicalBaseUrl.class, CanonicalBaseUrl::absent)
          .withBean(Clock.class, MutableClock::new)
          .withBean(TaskScheduler.class, FakeTaskScheduler::new)
          .withBean(
              SubscriptionProperties.class,
              () ->
                  new SubscriptionProperties(
                      64, 32, DataSize.ofMegabytes(1), Duration.ofSeconds(10)))
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
          .withBean(
              GraphQlHttpProperties.class,
              () -> new GraphQlHttpProperties(DataSize.ofBytes(LIMIT_BYTES)));

  @Test
  @DisplayName("Should create the WebSocket handler when a keep-alive is configured")
  void shouldCreateWebSocketHandlerWhenKeepAliveIsConfigured() {
    contextRunner
        .withPropertyValues(KEEP_ALIVE + "=20s")
        .run(context -> assertThat(context).hasSingleBean(GraphQlWebSocketHandler.class));
  }

  @Test
  @DisplayName("Should fail startup naming the keep-alive setting when the keep-alive is missing")
  void shouldFailStartupNamingKeepAliveSettingWhenKeepAliveIsMissing() {
    contextRunner
        .withPropertyValues(KEEP_ALIVE + "=")
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .isInstanceOfSatisfying(
                  InvalidConfigurationPropertyValueException.class,
                  invalid -> assertThat(invalid.getName()).isEqualTo(KEEP_ALIVE));
        });
  }

  @Test
  @DisplayName(
      "Should limit request bodies on the GraphQL HTTP path when another path is configured")
  void shouldLimitRequestBodiesOnGraphQlHttpPathWhenAnotherPathIsConfigured() {
    contextRunner
        .withPropertyValues(KEEP_ALIVE + "=20s", "spring.graphql.http.path=/api/graphql")
        .run(context ->
            assertThat(requestBodyLimit(context).getUrlPatterns()).containsExactly("/api/graphql"));
  }

  @Test
  @DisplayName("Should refuse a body over the configured limit when the limit is below the default")
  void shouldRefuseBodyOverConfiguredLimitWhenLimitIsBelowDefault() {
    contextRunner
        .withPropertyValues(KEEP_ALIVE + "=20s")
        .run(context -> {
          var request = new MockHttpServletRequest("POST", "/graphql");
          request.setContent(new byte[LIMIT_BYTES + 1]);
          var response = new MockHttpServletResponse();

          requestBodyLimit(context).getFilter().doFilter(request, response, new MockFilterChain());

          assertThat(response.getStatus()).isEqualTo(413);
        });
  }

  @Test
  @DisplayName(
      "Should limit a request body before the form content filter may read it when the filter is"
          + " registered")
  void shouldLimitRequestBodyBeforeFormContentFilterMayReadItWhenFilterIsRegistered() {
    contextRunner
        .withPropertyValues(KEEP_ALIVE + "=20s")
        .run(context ->
            assertThat(requestBodyLimit(context).getOrder())
                .isLessThan(OrderedFormContentFilter.DEFAULT_ORDER));
  }

  private static FilterRegistrationBean<?> requestBodyLimit(ApplicationContext context) {
    return context.getBean(FilterRegistrationBean.class);
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(GraphQlProperties.class)
  static class GraphQlPropertiesConfiguration {}
}
