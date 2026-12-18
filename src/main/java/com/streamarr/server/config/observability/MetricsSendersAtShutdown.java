package com.streamarr.server.config.observability;

import io.micrometer.registry.otlp.OtlpMetricsSender;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

/**
 * Wraps each OTLP metrics sender, and starts their shutdown bound when the context closes, before
 * Spring Boot closes the meter registries. Each close waits up to the 11 s timeouts otherwise.
 */
@Component
class MetricsSendersAtShutdown
    implements BeanPostProcessor, ApplicationListener<ContextClosedEvent>, Ordered {

  private final List<ShutdownBoundedMetricsSender> senders = new CopyOnWriteArrayList<>();

  @Override
  public Object postProcessAfterInitialization(Object bean, String beanName) {
    if (!(bean instanceof OtlpMetricsSender sender)) {
      return bean;
    }

    var bounded = new ShutdownBoundedMetricsSender(sender);
    senders.add(bounded);
    return bounded;
  }

  @Override
  public void onApplicationEvent(ContextClosedEvent event) {
    senders.forEach(ShutdownBoundedMetricsSender::beginShutdown);
  }

  @Override
  public int getOrder() {
    return Ordered.HIGHEST_PRECEDENCE;
  }
}
