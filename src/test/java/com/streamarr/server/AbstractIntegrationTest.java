package com.streamarr.server;

import com.streamarr.server.config.observability.ComposeFile;
import com.streamarr.server.support.AuthTestSupportConfig;
import com.streamarr.server.support.HibernateWorkCounterConfiguration;
import com.streamarr.server.support.JooqStatementCounter;
import com.streamarr.server.support.PausedContextConnectionRelease;
import com.streamarr.server.support.ProfileCastSupport;
import com.streamarr.server.support.RunningArtworkPrioritySchedulersConfiguration;
import com.streamarr.server.support.RunningLibraryOperationSchedulerConfiguration;
import com.streamarr.server.support.StatementCount;
import com.streamarr.server.support.TestFixtureActorExtension;
import com.streamarr.server.support.TestFixtureAuditActorConfiguration;
import com.streamarr.server.support.TestManagedTransactionFixtureActorListener;
import com.streamarr.server.support.UnstartedSchedulerConfiguration;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

// Test support is imported and the GraphQL request body limit pinned on the base class itself:
// per-subclass imports or properties would fork the context cache. The pin outranks the
// environment's GRAPHQL_HTTP_REQUEST_BODY_LIMIT and differs from the 256KB default.
@SpringBootTest
@AutoConfigureMockMvc
@Import({
  AuthTestSupportConfig.class,
  HibernateWorkCounterConfiguration.class,
  JooqStatementCounter.class,
  PausedContextConnectionRelease.class,
  ProfileCastSupport.class,
  RunningArtworkPrioritySchedulersConfiguration.class,
  RunningLibraryOperationSchedulerConfiguration.class,
  StatementCount.class,
  TestFixtureAuditActorConfiguration.class,
  UnstartedSchedulerConfiguration.class
})
@ActiveProfiles("test")
@ExtendWith(TestFixtureActorExtension.class)
@TestExecutionListeners(
    listeners = TestManagedTransactionFixtureActorListener.class,
    mergeMode = TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS)
@Isolated("Integration tests share one reusable PostgreSQL database")
@Execution(ExecutionMode.SAME_THREAD)
@TestPropertySource(
    properties =
        "graphql.http.request-body-limit="
            + AbstractIntegrationTest.GRAPHQL_REQUEST_BODY_LIMIT_BYTES
            + "B")
public abstract class AbstractIntegrationTest {

  /** The longest request body the server under test accepts on /graphql. */
  public static final int GRAPHQL_REQUEST_BODY_LIMIT_BYTES = 64 * 1024;

  @ServiceConnection
  static PostgreSQLContainer postgres =
      new PostgreSQLContainer(ComposeFile.image("postgres"))
          .withDatabaseName("streamarr")
          .withUsername("test")
          .withPassword("test")
          .withCommand("postgres", "-c", "max_connections=300")
          .withReuse(true);

  static {
    postgres.start();
  }
}
