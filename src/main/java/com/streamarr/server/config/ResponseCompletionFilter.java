package com.streamarr.server.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.Closeable;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Completes a response before Tomcat releases its servlet. A graceful shutdown stops waiting for a
 * request there, and can close the connection before Tomcat sends a buffered response. Remove this
 * filter once the shutdown waits until the response is sent (Spring Boot issue 53129).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ResponseCompletionFilter extends OncePerRequestFilter {

  @Override
  protected boolean shouldNotFilterAsyncDispatch() {
    return false;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    filterChain.doFilter(request, response);
    if (request.isAsyncStarted()) {
      return;
    }

    complete(response);
  }

  private static void complete(HttpServletResponse response) {
    try {
      bodyOf(response).close();
    } catch (IOException _) {
      // Usually the client has left. Tomcat ignores this failure too when it completes a response.
    }
  }

  // A response hands out either its stream or its writer, whichever the handler used.
  private static Closeable bodyOf(HttpServletResponse response) throws IOException {
    try {
      return response.getOutputStream();
    } catch (IllegalStateException _) {
      return response.getWriter();
    }
  }
}
