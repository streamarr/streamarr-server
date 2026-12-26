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

/** However an Account makes room for its next invitation, twenty is what it may send in a day. */
@Tag("IntegrationTest")
@DisplayName("Repeated Manager Invitation Integration Tests")
class RepeatedManagerInvitationIT extends AbstractIntegrationTest {

  private static final int SENT_IN_A_DAY = 20;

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
  @DisplayName("Should refuse the twenty-first invitation when each one replaces the one before")
  void shouldRefuseTheTwentyFirstInvitationWhenEachOneReplacesTheOneBefore() throws Exception {
    var profileId = inviter.profile().getId().toString();
    var last = "";
    for (var sent = 0; sent < SENT_IN_A_DAY; sent++) {
      last = invited(profileId);
    }

    assertRefusedAndNotTold(profileId);
    assertThat(recipientsWaitingInvitations()).containsExactly(last);
  }

  @Test
  @DisplayName("Should refuse the twenty-first invitation when each one was canceled")
  void shouldRefuseTheTwentyFirstInvitationWhenEachOneWasCanceled() throws Exception {
    var profileId = inviter.profile().getId().toString();
    for (var sent = 0; sent < SENT_IN_A_DAY; sent++) {
      cancel(invited(profileId));
    }

    assertRefusedAndNotTold(profileId);
  }

  @Test
  @DisplayName("Should refuse the twenty-first invitation when each one is for another Profile")
  void shouldRefuseTheTwentyFirstInvitationWhenEachOneIsForAnotherProfile() throws Exception {
    for (var sent = 0; sent < SENT_IN_A_DAY; sent++) {
      invited(createProfile("Profile " + sent));
    }

    assertRefusedAndNotTold(createProfile("One more"));
  }

  private void assertRefusedAndNotTold(String profileId) throws Exception {
    var refused = invite(profileId);

    assertThat(refused.at("/issued").isNull()).isTrue();
    assertThat(refused.at("/userErrors/0/__typename").asString())
        .isEqualTo("ManagerInvitationLimitReachedError");
    assertThat(refused.at("/userErrors/0/message").asString()).contains("in the last 24 hours");
    assertThat(recipientsNotifications()).hasSize(SENT_IN_A_DAY);
  }

  private String createProfile(String name) throws Exception {
    return answer(
            inviter,
            """
            mutation { createProfile(input: {householdId: "%s", name: "%s", kind: ADULT}) {
              profile { id } userErrors { __typename } } }
            """
                .formatted(inviter.household().getId(), name))
        .at("/data/createProfile/profile/id")
        .asString();
  }

  private String invited(String profileId) throws Exception {
    var answer = invite(profileId);
    assertThat(answer.at("/userErrors")).isEmpty();
    return answer.at("/issued/invitation/id").asString();
  }

  private JsonNode invite(String profileId) throws Exception {
    return answer(
            inviter,
            """
            mutation { inviteProfileManager(input: {profileId: "%s", recipientEmail: "%s"}) {
              issued { invitation { id } }
              userErrors { __typename ... on MutationError { message } } } }
            """
                .formatted(profileId, recipient.account().getEmail()))
        .at("/data/inviteProfileManager");
  }

  private void cancel(String invitationId) throws Exception {
    var answer =
        answer(
            inviter,
            """
            mutation { cancelManagerInvitation(input: {invitationId: "%s"}) {
              userErrors { __typename } } }
            """
                .formatted(invitationId));
    assertThat(answer.at("/data/cancelManagerInvitation/userErrors")).isEmpty();
  }

  private List<String> recipientsWaitingInvitations() throws Exception {
    return answer(recipient, "{ pendingManagerInvitations(first: 50) { edges { node { id } } } }")
        .at("/data/pendingManagerInvitations/edges")
        .valueStream()
        .map(edge -> edge.at("/node/id").asString())
        .toList();
  }

  private JsonNode recipientsNotifications() throws Exception {
    return answer(recipient, "{ notifications(first: 100) { edges { node { id } } } }")
        .at("/data/notifications/edges");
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
