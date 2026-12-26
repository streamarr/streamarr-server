package com.streamarr.server.domain.notification;

import java.time.Instant;
import java.util.Optional;

/**
 * How every unresolved request of one kind about one subject is resolved (ADR 0063 §Requests and
 * news): the resolution, a decision's answer, and the instant the subject changed.
 */
public interface ResolvedRequests {

  NotificationKind kind();

  SubjectReference subject();

  RequestResolution resolution();

  Optional<RequestAnswer> answer();

  Instant at();
}
