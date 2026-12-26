package com.streamarr.server.domain.notification;

/**
 * How someone answered the subject of a Notification request: a share request or an invitation is
 * accepted or declined (ADR 0063 §Requests and news). A decision stores it with the Notification.
 */
public interface RequestAnswer {

  String name();
}
