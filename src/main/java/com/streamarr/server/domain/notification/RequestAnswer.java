package com.streamarr.server.domain.notification;

/**
 * How someone answered a request's subject: a share request or an invitation is accepted or
 * declined (ADR 0063 §Requests and news). A decision stores it with the request.
 */
public interface RequestAnswer {

  String name();
}
