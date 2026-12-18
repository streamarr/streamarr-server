package com.streamarr.server.config.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.instrumentation.spring.webmvc.v6_0.SpringWebMvcTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizerProvider;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@Tag("UnitTest")
@DisplayName("Playback Token Trace Redaction Tests")
class PlaybackTokenTraceRedactionTest {

  private static final AttributeKey<String> URL_PATH = AttributeKey.stringKey("url.path");
  private static final AttributeKey<String> URL_QUERY = AttributeKey.stringKey("url.query");
  private static final String STREAM_SESSION_PATH =
      "/api/stream/21a268d7-6e6a-48fd-a9cc-93bbc1ee85de/";
  private static final String SIGNED_DECISIONS = "signed-decisions-sentinel";
  private static final String PLAYBACK_TOKEN = "playback-token-sentinel";

  @Test
  @DisplayName(
      "Should redact the signed decisions and the playback token and keep the request when tracing"
          + " a stream request")
  void shouldRedactTheSignedDecisionsAndThePlaybackTokenAndKeepTheRequestWhenTracingAStreamRequest()
      throws Exception {
    var exporter = new CapturingSpanExporter();
    var request =
        new MockHttpServletRequest(
            "GET", STREAM_SESSION_PATH + SIGNED_DECISIONS + "/multivariant.m3u8");
    request.setQueryString("quality=auto&t=" + PLAYBACK_TOKEN + "&offset=12");
    request.addParameter("quality", "auto");
    request.addParameter("t", PLAYBACK_TOKEN);
    request.addParameter("offset", "12");
    var observedPath = new AtomicReference<String>();
    var observedToken = new AtomicReference<String>();

    FilterChain terminal =
        (servletRequest, _) -> {
          var observed = (HttpServletRequest) servletRequest;
          observedPath.set(observed.getRequestURI());
          observedToken.set(observed.getParameter("t"));
        };

    try (var context = new AnnotationConfigApplicationContext()) {
      context.scan("com.streamarr.server.config.observability");
      context.refresh();
      try (var openTelemetry = openTelemetryOf(context, exporter)) {
        var telemetryFilter = SpringWebMvcTelemetry.create(openTelemetry).createServletFilter();
        var applicationFilters = new ArrayList<>(context.getBeansOfType(Filter.class).values());
        AnnotationAwareOrderComparator.sort(applicationFilters);
        var chain = chain(applicationFilters, telemetryFilter, terminal);

        chain.doFilter(request, new MockHttpServletResponse());
        openTelemetry.getTracer("control").spanBuilder("pathless").startSpan().end();
      }
    }

    assertThat(observedPath)
        .hasValue(STREAM_SESSION_PATH + SIGNED_DECISIONS + "/multivariant.m3u8");
    assertThat(observedToken).hasValue(PLAYBACK_TOKEN);
    assertThat(exporter.spans())
        .hasSize(2)
        .anySatisfy(
            span -> {
              assertThat(span.getName()).isEqualTo("pathless");
              assertThat(span.getAttributes().get(URL_PATH)).isNull();
            })
        .anySatisfy(
            span -> {
              assertThat(span.getAttributes().get(URL_PATH))
                  .isEqualTo(STREAM_SESSION_PATH + "{signedDecisions}/multivariant.m3u8");
              assertThat(span.getAttributes().get(URL_QUERY)).isEqualTo("quality=auto&offset=12");
            });
    assertThat(exporter.spans().toString())
        .doesNotContain(SIGNED_DECISIONS)
        .doesNotContain(PLAYBACK_TOKEN);
  }

  // The OpenTelemetry starter applies the application's customizers to the SDK that it builds.
  // These properties override the machine's own, so the SDK records every span and exports none.
  private static OpenTelemetrySdk openTelemetryOf(
      AnnotationConfigApplicationContext context, SpanExporter exporter) {
    var sdk =
        AutoConfiguredOpenTelemetrySdk.builder()
            .addPropertiesCustomizer(
                _ ->
                    Map.of(
                        "otel.sdk.disabled", "false",
                        "otel.traces.sampler", "always_on",
                        "otel.traces.exporter", "none",
                        "otel.metrics.exporter", "none",
                        "otel.logs.exporter", "none"))
            .addTracerProviderCustomizer(
                (tracerProvider, _) ->
                    tracerProvider.addSpanProcessor(SimpleSpanProcessor.create(exporter)));
    context
        .getBeansOfType(AutoConfigurationCustomizerProvider.class)
        .values()
        .forEach(provider -> provider.customize(sdk));
    return sdk.build().getOpenTelemetrySdk();
  }

  private static FilterChain chain(
      List<Filter> applicationFilters, Filter telemetryFilter, FilterChain terminal) {
    FilterChain chain =
        (request, response) -> telemetryFilter.doFilter(request, response, terminal);

    for (var index = applicationFilters.size() - 1; index >= 0; index--) {
      var filter = applicationFilters.get(index);
      var next = chain;
      chain = (request, response) -> filter.doFilter(request, response, next);
    }

    return chain;
  }

  private static final class CapturingSpanExporter implements SpanExporter {

    private final List<SpanData> spans = new ArrayList<>();

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
      this.spans.addAll(spans);
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode flush() {
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
      return CompletableResultCode.ofSuccess();
    }

    List<SpanData> spans() {
      return List.copyOf(spans);
    }
  }
}
