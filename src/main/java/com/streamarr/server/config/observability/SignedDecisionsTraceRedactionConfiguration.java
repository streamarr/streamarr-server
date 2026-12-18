package com.streamarr.server.config.observability;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.autoconfigure.spi.AutoConfigurationCustomizerProvider;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Hides a stream URL's signed decisions in the URL path that each span records, as {@link
 * PlaybackTokenQueryRedactionFilter} hides its playback token; the request keeps both.
 */
@Configuration(proxyBeanMethods = false)
public class SignedDecisionsTraceRedactionConfiguration {

  @Bean
  AutoConfigurationCustomizerProvider signedDecisionsTraceRedaction() {
    return sdk ->
        sdk.addTracerProviderCustomizer(
            (tracerProvider, _) -> tracerProvider.addSpanProcessor(new StreamPathRedaction()));
  }

  // A server span holds its URL path from its start, before any exporter reads it.
  private static final class StreamPathRedaction implements SpanProcessor {

    private static final AttributeKey<String> URL_PATH = AttributeKey.stringKey("url.path");
    private static final Pattern SIGNED_DECISIONS = Pattern.compile("^(/api/stream/[^/]+/)[^/]+");

    @Override
    public void onStart(Context parentContext, ReadWriteSpan span) {
      var path = span.getAttribute(URL_PATH);
      if (path == null) {
        return;
      }

      span.setAttribute(
          URL_PATH, SIGNED_DECISIONS.matcher(path).replaceFirst("$1{signedDecisions}"));
    }

    @Override
    public boolean isStartRequired() {
      return true;
    }

    @Override
    public void onEnd(ReadableSpan span) {
      // The path was redacted when the span started.
    }

    @Override
    public boolean isEndRequired() {
      return false;
    }
  }
}
