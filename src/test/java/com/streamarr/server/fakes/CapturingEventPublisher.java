package com.streamarr.server.fakes;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.springframework.context.ApplicationEventPublisher;

public class CapturingEventPublisher implements ApplicationEventPublisher {

  private final List<Object> publishedEvents = new CopyOnWriteArrayList<>();
  private volatile Consumer<Object> whilePublishing = _ -> {};

  /** Every later event runs {@code action} as it is published, as a synchronous listener does. */
  public void whilePublishing(Consumer<Object> action) {
    whilePublishing = action;
  }

  @Override
  public void publishEvent(Object event) {
    whilePublishing.accept(event);
    publishedEvents.add(event);
  }

  public <T> List<T> getEventsOfType(Class<T> type) {
    return publishedEvents.stream().filter(type::isInstance).map(type::cast).toList();
  }

  public void clear() {
    publishedEvents.clear();
  }
}
