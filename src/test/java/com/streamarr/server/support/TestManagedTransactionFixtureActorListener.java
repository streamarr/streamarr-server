package com.streamarr.server.support;

import com.streamarr.server.config.persistence.AuditActorSource;
import com.streamarr.server.repositories.audit.TransactionAuditActorBinder;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.context.transaction.TransactionalTestExecutionListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Names the actor of a test-managed transaction, which Spring begins outside {@link
 * TestFixtureActorExtension}'s binding. {@code @BeforeTransaction}, {@code @AfterTransaction} and
 * {@code @Sql} still run outside it, so their own audited writes are rejected.
 */
public class TestManagedTransactionFixtureActorListener extends AbstractTestExecutionListener {

  @Override
  public int getOrder() {
    return TransactionalTestExecutionListener.ORDER + 1;
  }

  @Override
  public void beforeTestMethod(TestContext testContext) {
    if (!TestTransaction.isActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      return;
    }

    var applicationContext = testContext.getApplicationContext();
    var actorSource = applicationContext.getBean(AuditActorSource.class);
    var binder = applicationContext.getBean(TransactionAuditActorBinder.class);
    TestFixtureWork.runAsTestFixtureActor(
        () -> actorSource.currentActor().ifPresent(binder::bindToCurrentTransaction));
  }
}
