package com.streamarr.server.repositories.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.fixtures.HouseholdFixture;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Household Repository Custom Implementation Integration Tests")
class HouseholdRepositoryCustomImplIT extends AbstractIntegrationTest {

  @Autowired private HouseholdRepository householdRepository;
  @Autowired private TransactionTemplate transactionTemplate;

  @Test
  @DisplayName("Should answer the stored name when the transaction holds an older managed copy")
  void shouldAnswerTheStoredNameWhenTheTransactionHoldsAnOlderManagedCopy() {
    transactionTemplate.executeWithoutResult(transaction -> {
      transaction.setRollbackOnly();
      var managed =
          householdRepository.saveAndFlush(
              HouseholdFixture.defaultHouseholdBuilder().name("Riverside").build());
      householdRepository.tryRename(managed.getId(), "Lakeside");

      var name = householdRepository.findNameById(managed.getId());

      assertThat(managed.getName()).isEqualTo("Riverside");
      assertThat(name).contains("Lakeside");
    });
  }

  @Test
  @DisplayName("Should answer no name when the Household does not exist")
  void shouldAnswerNoNameWhenTheHouseholdDoesNotExist() {
    assertThat(householdRepository.findNameById(UUID.randomUUID())).isEmpty();
  }
}
