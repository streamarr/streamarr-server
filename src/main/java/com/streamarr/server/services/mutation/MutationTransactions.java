package com.streamarr.server.services.mutation;

import com.streamarr.server.exceptions.ResourceBusyException;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Translates a constraint violation into a typed rejection only after rollback (ADR 0026), because
 * a value returned inside the transaction would commit. It refuses an ambient transaction, and a
 * row-lock wait that runs out becomes {@link ResourceBusyException}.
 */
@Slf4j
@Component
public class MutationTransactions {

  private final TransactionTemplate transactionTemplate;
  private final ConstraintViolationTranslator translator;

  public MutationTransactions(
      PlatformTransactionManager transactionManager, ConstraintViolationTranslator translator) {
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    this.translator = translator;
  }

  /**
   * @param write the transactional unit; it must decide before it writes and throw to undo
   * @param rejectionFor maps a violated constraint name to its rejection; an unmapped one
   *     propagates
   */
  @SuppressWarnings("unchecked")
  public <T, R> Outcome<T, R> write(Supplier<T> write, Function<String, Optional<R>> rejectionFor) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalTransactionStateException(
          "MutationTransactions.write must own its transaction");
    }

    try {
      return Outcome.accepted(transactionTemplate.execute(_ -> write.get()));
    } catch (MutationRejection rejected) {
      return Outcome.rejected((List<R>) rejected.rejections());
    } catch (DataIntegrityViolationException e) {
      var rejection = translator.constraintName(e).flatMap(rejectionFor);
      if (rejection.isEmpty()) {
        throw e;
      }

      return Outcome.rejected(rejection.get());
    } catch (PessimisticLockingFailureException e) {
      // A bounded lock wait ran out: contention the caller may retry, not a defect to trace.
      log.warn("Mutation gave up waiting for a row lock: {}", e.getMessage());
      throw new ResourceBusyException(e);
    }
  }
}
