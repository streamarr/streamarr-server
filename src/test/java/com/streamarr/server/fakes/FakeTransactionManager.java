package com.streamarr.server.fakes;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;

/**
 * A transaction manager with no resource behind it: units run inline, and the fake counts commits
 * and rollbacks so a test can prove a translation happened only after the unit was undone.
 */
public final class FakeTransactionManager extends AbstractPlatformTransactionManager {

  private final AtomicInteger commits = new AtomicInteger();
  private final AtomicInteger rollbacks = new AtomicInteger();
  private final AtomicReference<RuntimeException> nextBeginFailure = new AtomicReference<>();
  private final AtomicReference<RuntimeException> nextCommitFailure = new AtomicReference<>();
  private final ThreadLocal<TransactionState> transaction =
      ThreadLocal.withInitial(TransactionState::new);

  public int commits() {
    return commits.get();
  }

  public int rollbacks() {
    return rollbacks.get();
  }

  /** Fails the next begin with the failure, as a pool without a free connection does. */
  public void failNextBeginWith(RuntimeException failure) {
    nextBeginFailure.set(failure);
  }

  /** Fails the next commit with the failure, as a database that refuses the commit does. */
  public void failNextCommitWith(RuntimeException failure) {
    nextCommitFailure.set(failure);
  }

  @Override
  protected Object doGetTransaction() {
    return transaction.get();
  }

  @Override
  protected boolean isExistingTransaction(Object transaction) {
    return ((TransactionState) transaction).active;
  }

  @Override
  protected void doBegin(Object transaction, TransactionDefinition definition) {
    var failure = nextBeginFailure.getAndSet(null);
    if (failure != null) {
      throw failure;
    }

    var state = (TransactionState) transaction;
    state.active = true;
    state.rollbackOnly = false;
  }

  @Override
  protected void doCommit(DefaultTransactionStatus status) {
    var failure = nextCommitFailure.getAndSet(null);
    if (failure != null) {
      throw failure;
    }

    ((TransactionState) status.getTransaction()).active = false;
    transaction.remove();
    commits.incrementAndGet();
  }

  @Override
  protected void doRollback(DefaultTransactionStatus status) {
    ((TransactionState) status.getTransaction()).active = false;
    transaction.remove();
    rollbacks.incrementAndGet();
  }

  @Override
  protected void doSetRollbackOnly(DefaultTransactionStatus status) {
    ((TransactionState) status.getTransaction()).rollbackOnly = true;
  }

  private static final class TransactionState implements SmartTransactionObject {

    private boolean active;
    private boolean rollbackOnly;

    @Override
    public boolean isRollbackOnly() {
      return rollbackOnly;
    }

    @Override
    public void flush() {
      // This transaction fake has no buffered resource to flush.
    }
  }
}
