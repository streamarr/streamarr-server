package com.streamarr.server.services.auth;

import static com.streamarr.server.support.PostgresLockTestSupport.awaitBlockedBackendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.exceptions.TooManyDeviceAttemptsException;
import com.streamarr.server.properties.DeviceAuthProperties;
import com.streamarr.server.repositories.auth.DeviceAuthorizationRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupportConfig;
import com.streamarr.server.support.TestFixtureWork;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The outstanding-code cap is advertised as a hard global limit, and it is the only thing bounding
 * how many guessable user codes exist at once. A count-then-insert sequence would let every
 * concurrent caller read the same under-cap count and insert anyway.
 */
@Tag("IntegrationTest")
@ResourceLock("server-bootstrap")
@Import(AuthTestSupportConfig.class)
@DisplayName("Device Issuance Cap Concurrency Integration Tests")
class DeviceIssuanceCapConcurrencyIT extends AbstractIntegrationTest {

  @Autowired private MockMvc mockMvc;

  @Autowired private DeviceAuthorizationService deviceAuthorizationService;

  @Autowired private AuthTestSupport authTestSupport;

  @Autowired private DeviceAuthorizationRepository authorizationRepository;

  @Autowired private DeviceAuthProperties properties;

  @Autowired private DataSource dataSource;

  @BeforeEach
  void claimBootstrap() {
    authTestSupport.claimBootstrap();
  }

  @AfterEach
  void deleteSeededRows() {
    authTestSupport.unclaimBootstrap();
    authorizationRepository.deleteAll();
  }

  @Test
  @DisplayName("Should wait for the existing issuance lock when creating a device code")
  void shouldWaitForExistingIssuanceLockWhenCreatingDeviceCode() throws Exception {
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var holder = dataSource.getConnection();
        var observer = dataSource.getConnection()) {
      holdIssuanceLock(holder);

      var issuance =
          executor.submit(() -> deviceAuthorizationService.issue("Waiting TV", "waiting-esn"));
      try {
        awaitBlockedBackendPid(observer, backendPid(holder), "advisory");
        assertThat(authorizationRepository.countOutstanding(Instant.now())).isZero();
      } finally {
        holder.rollback();
      }

      assertThat(issuance.get(10, TimeUnit.SECONDS).deviceCode()).isNotBlank();
      assertThat(authorizationRepository.countOutstanding(Instant.now())).isEqualTo(1);
    }
  }

  @Test
  @DisplayName("Should give up within the lock timeout when another issuance stays stuck")
  void shouldGiveUpWithinLockTimeoutWhenAnotherIssuanceStaysStuck() throws Exception {
    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor();
        var holder = dataSource.getConnection()) {
      holdIssuanceLock(holder);

      var issuance =
          executor.submit(() -> deviceAuthorizationService.issue("Waiting TV", "waiting-esn"));
      try {
        // Longer than the 5 s issuance lock timeout and shorter than the server-wide 30 s.
        assertThatThrownBy(() -> issuance.get(15, TimeUnit.SECONDS))
            .isInstanceOf(ExecutionException.class)
            .cause()
            .isInstanceOf(PessimisticLockingFailureException.class);
      } finally {
        holder.rollback();
      }

      assertThat(authorizationRepository.countOutstanding(Instant.now())).isZero();
    }
  }

  @Test
  @DisplayName("Should answer busy and store no code when another issuance stays stuck")
  void shouldAnswerBusyAndStoreNoCodeWhenAnotherIssuanceStaysStuck() throws Exception {
    try (var holder = dataSource.getConnection()) {
      holdIssuanceLock(holder);

      mockMvc
          .perform(
              post("/api/auth/device/code")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"deviceName\": \"Waiting TV\", \"esn\": \"waiting-esn\"}"))
          .andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.code").value("RESOURCE_BUSY"))
          .andExpect(
              jsonPath("$.message").value("Another change is in progress; try again shortly."));

      assertThat(authorizationRepository.countOutstanding(Instant.now())).isZero();
    }
  }

  @Test
  @DisplayName("Should never exceed the outstanding cap when issuance is requested concurrently")
  void shouldNeverExceedOutstandingCapWhenIssuanceRequestedConcurrently() throws Exception {
    var cap = properties.maxOutstandingCodes();
    // Fill to one below the cap, so every racing caller sees room for exactly one more.
    for (var issued = 0; issued < cap - 1; issued++) {
      deviceAuthorizationService.issue("Filler", "esn-1");
    }

    var racers = 8;
    var start = new CyclicBarrier(racers);
    var attempts =
        IntStream.range(0, racers)
            .mapToObj(_ ->
                (Callable<IssuedDeviceCode>)
                    () -> {
                      start.await(20, TimeUnit.SECONDS);
                      return deviceAuthorizationService.issue("Racer", "esn-1");
                    })
            .toList();
    var accepted = new ArrayList<IssuedDeviceCode>();
    var refused = new ArrayList<Throwable>();

    try (var executor = TestFixtureWork.newExecutorRunningAsTestFixtureActor()) {
      var futures = executor.invokeAll(attempts, 20, TimeUnit.SECONDS);
      assertThat(futures).noneMatch(Future::isCancelled);
      for (var future : futures) {
        try {
          accepted.add(future.get());
        } catch (ExecutionException refusal) {
          refused.add(refusal.getCause());
        }
      }
    }

    // Exactly one slot was free, so exactly one racer may win and the table must land on the cap.
    assertThat(accepted).hasSize(1);
    assertThat(refused)
        .hasSize(racers - 1)
        .allSatisfy(
            failure -> assertThat(failure).isInstanceOf(TooManyDeviceAttemptsException.class));
    assertThat(authorizationRepository.countOutstanding(Instant.now())).isEqualTo(cap);
  }

  private static void holdIssuanceLock(Connection holder) throws SQLException {
    holder.setAutoCommit(false);
    try (var statement = holder.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
      statement.setLong(1, 0x5354524D_44455601L);
      statement.execute();
    }
  }
}
