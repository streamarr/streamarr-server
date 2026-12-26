package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.repositories.auth.ProfileManagerInvitationRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.StoredNotificationRows;
import java.util.List;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("IntegrationTest")
@DisplayName("Long Display Name Invitation Integration Tests")
class LongDisplayNameInvitationIT extends AbstractIntegrationTest {

  private static final String LONGEST_NAME = "N".repeat(100);

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileManagerInvitationRepository invitationRepository;
  @Autowired private DSLContext dsl;

  private TestIdentity inviter;
  private TestIdentity recipient;

  @BeforeEach
  void setUp() {
    inviter = authTestSupport.createIdentity();
    recipient = authTestSupport.createIdentity();
  }

  @AfterEach
  void tearDown() {
    new StoredNotificationRows(dsl)
        .deleteOf(List.of(RecipientReference.account(recipient.account().getId())));
    invitationRepository.deleteAll();
    authTestSupport.deleteIdentity(recipient);
    authTestSupport.deleteIdentity(inviter);
  }

  @Test
  @DisplayName(
      "Should show the recipient a display name of at most 100 characters when the inviter tries a"
          + " longer one")
  void shouldShowTheRecipientADisplayNameOfAtMost100CharactersWhenTheInviterTriesALongerOne()
      throws Exception {
    assertThat(rename(LONGEST_NAME)).isEmpty();
    var refusal = rename(LONGEST_NAME + "N").path(0);
    inviteTheRecipient();

    assertThat(refusal.path("__typename").asString()).isEqualTo("DisplayNameRequiredError");
    assertThat(refusal.path("inputPath"))
        .extracting(JsonNode::asString)
        .containsExactly("displayName");
    assertThat(inviterNameShownToTheRecipient()).isEqualTo(LONGEST_NAME);
  }

  private JsonNode rename(String displayName) throws Exception {
    return answer(
            inviter,
            """
            mutation { renameAccount(input: {accountId: "%s", displayName: "%s"}) {
              userErrors { __typename ... on InputMutationError { inputPath } } } }
            """
                .formatted(inviter.account().getId(), displayName))
        .at("/data/renameAccount/userErrors");
  }

  private void inviteTheRecipient() throws Exception {
    var answer =
        answer(
            inviter,
            """
            mutation { inviteProfileManager(input: {profileId: "%s", recipientEmail: "%s"}) {
              userErrors { __typename } } }
            """
                .formatted(inviter.profile().getId(), recipient.account().getEmail()));
    assertThat(answer.at("/data/inviteProfileManager/userErrors")).isEmpty();
  }

  private String inviterNameShownToTheRecipient() throws Exception {
    return answer(
            recipient,
            """
            { pendingManagerInvitations(first: 1) { edges { node { inviterDisplayName } } } }
            """)
        .at("/data/pendingManagerInvitations/edges/0/node/inviterDisplayName")
        .asString();
  }

  private JsonNode answer(TestIdentity caller, String document) throws Exception {
    var response =
        mockMvc
            .perform(graphqlRequest(authTestSupport.accountBearer(caller), document))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var answer = objectMapper.readTree(response);
    assertThat(answer.path("errors")).isEmpty();
    return answer;
  }
}
