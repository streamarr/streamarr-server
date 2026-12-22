package com.streamarr.server.fixtures;

import jakarta.servlet.ServletException;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.catalina.Lifecycle;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;

/**
 * Holds each request from the return of its servlet and the filters until Tomcat's connector has
 * stopped. Remove it with ResponseCompletionFilter: a graceful shutdown that waits for the held
 * request stops the connector only at its deadline.
 */
public final class RequestHeldAfterItsServlet extends ValveBase
    implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

  private static final Duration BOUND = Duration.ofSeconds(30);

  private final CountDownLatch servletsReturned;
  private final CountDownLatch connectorStopped = new CountDownLatch(1);

  public RequestHeldAfterItsServlet(int requests) {
    super(true);
    servletsReturned = new CountDownLatch(requests);
  }

  @Override
  public void customize(TomcatServletWebServerFactory factory) {
    factory.addEngineValves(this);
    factory.addConnectorCustomizers(connector ->
        connector.addLifecycleListener(event -> {
          if (Lifecycle.AFTER_STOP_EVENT.equals(event.getType())) {
            connectorStopped.countDown();
          }
        }));
  }

  @Override
  public void invoke(Request request, Response response) throws IOException, ServletException {
    getNext().invoke(request, response);
    servletsReturned.countDown();
    await(connectorStopped);
  }

  /** Waits until the servlets of all the expected requests have returned. */
  public void awaitServletsReturned() {
    await(servletsReturned);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(BOUND.toMillis(), TimeUnit.MILLISECONDS)) {
        throw new IllegalStateException("Nothing released the wait within " + BOUND);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting.", e);
    }
  }
}
