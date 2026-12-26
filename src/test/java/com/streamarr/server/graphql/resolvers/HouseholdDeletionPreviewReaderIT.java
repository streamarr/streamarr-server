package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.identity.ProfileSharingService;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.ShareSteps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Household Deletion Preview Reader Integration Tests")
class HouseholdDeletionPreviewReaderIT extends AbstractIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileSharingService sharing;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private ProfileManagerRepository profileManagerRepository;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private TransactionTemplate transactionTemplate;

  private TestIdentity householdAdmin;
  private TestIdentity serverAdmin;
  private Profile unavailable;

  @BeforeEach
  void setUp() {
    householdAdmin = authTestSupport.createIdentity();
    serverAdmin = authTestSupport.createAdminIdentity();
    var member = authTestSupport.createHouseholdMemberIdentity(householdAdmin);
    unavailable =
        ShareSteps.builder()
            .sharing(sharing)
            .auth(authTestSupport)
            .profiles(profileRepository)
            .managers(profileManagerRepository)
            .shares(shareRepository)
            .accounts(userAccountRepository)
            .transactions(transactionTemplate)
            .build()
            .unsharedProfileManagedBy("Not shown to the admin", householdAdmin, member);
  }

  @AfterEach
  void tearDown() {
    authTestSupport.deleteIdentity(householdAdmin);
    authTestSupport.deleteIdentity(serverAdmin);
  }

  @Test
  @DisplayName(
      "Should answer null when a HouseholdAdmin asks for the deletion preview, which names a Profile"
          + " hidden from them")
  void shouldAnswerNullWhenAHouseholdAdminAsksForTheDeletionPreviewWhichNamesAHiddenProfile()
      throws Exception {
    mockMvc
        .perform(
            graphqlRequest(
                authTestSupport.accountBearer(householdAdmin),
                "{ profileAdministration(profileId: \"%s\") { name } }"
                    .formatted(unavailable.getId())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.profileAdministration").isEmpty());

    preview(householdAdmin).andExpect(jsonPath("$.data.householdDeletionPreview").isEmpty());
  }

  @Test
  @DisplayName("Should name every Profile that deletion takes when a ServerAdmin asks")
  void shouldNameEveryProfileThatDeletionTakesWhenAServerAdminAsks() throws Exception {
    preview(serverAdmin)
        .andExpect(
            jsonPath("$.data.householdDeletionPreview.profilesToDelete[0].name")
                .value(unavailable.getName()));
  }

  private ResultActions preview(TestIdentity reader) throws Exception {
    return mockMvc
        .perform(
            graphqlRequest(
                authTestSupport.accountBearer(reader),
                "{ householdDeletionPreview(householdId: \"%s\") { profilesToDelete { name } } }"
                    .formatted(householdAdmin.household().getId())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist());
  }
}
