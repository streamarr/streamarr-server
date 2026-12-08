package com.streamarr.server.services.mutation;

import java.util.Optional;
import org.hibernate.exception.ConstraintViolationException;
import org.postgresql.util.PSQLException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * Names the constraint behind a write failure, so a mutation that lost a race returns the typed
 * rejection a pre-check would have. Keyed by constraint name: names are stable, messages are not.
 */
@Component
public class ConstraintViolationTranslator {

  public Optional<String> constraintName(DataIntegrityViolationException exception) {
    Throwable cause = exception;
    while (cause != null) {
      if (cause instanceof ConstraintViolationException violation
          && violation.getConstraintName() != null) {
        return Optional.of(violation.getConstraintName());
      }

      // A deferred trigger fails at commit, where Hibernate reports the raw driver error without
      // wrapping it; the constraint name is still on the server error message.
      if (cause instanceof PSQLException psql
          && psql.getServerErrorMessage() != null
          && psql.getServerErrorMessage().getConstraint() != null) {
        return Optional.of(psql.getServerErrorMessage().getConstraint());
      }

      cause = cause.getCause();
    }

    return Optional.empty();
  }
}
