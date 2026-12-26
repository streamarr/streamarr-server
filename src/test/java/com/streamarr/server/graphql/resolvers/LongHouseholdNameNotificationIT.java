package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.ProfileCastSupport;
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
@DisplayName("Long Household Name Notification Integration Tests")
class LongHouseholdNameNotificationIT extends AbstractIntegrationTest {

  private static final String LONGEST_NAME = "N".repeat(100);

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileCastSupport cast;
  @Autowired private ProfileHouseholdShareRepository shareRepository;
  @Autowired private DSLContext dsl;

  private TestIdentity host;
  private TestIdentity visitor;

  @BeforeEach
  void setUp() {
    host = authTestSupport.createIdentity();
    visitor = authTestSupport.createIdentity();
    cast.makeAvailable(visitor.profile(), host);
  }

  @AfterEach
  void tearDown() {
    new StoredNotificationRows(dsl)
        .deleteOf(List.of(RecipientReference.account(visitor.account().getId())));
    authTestSupport.deleteIdentity(visitor);
    authTestSupport.deleteIdentity(host);
  }

  @Test
  @DisplayName(
      "Should tell the visitor a Household name of at most 100 characters when its HouseholdAdmin"
          + " tries a longer one")
  void shouldTellTheVisitorAHouseholdNameOfAtMost100CharactersWhenItsHouseholdAdminTriesALongerOne()
      throws Exception {
    assertThat(rename(LONGEST_NAME)).isEmpty();
    var refusal = rename(LONGEST_NAME + "N").path(0);
    endTheVisit();

    assertThat(refusal.path("__typename").asString()).isEqualTo("HouseholdNameRequiredError");
    assertThat(refusal.path("inputPath")).extracting(JsonNode::asString).containsExactly("name");
    assertThat(messageToldToTheVisitor()).contains(LONGEST_NAME).doesNotContain(LONGEST_NAME + "N");
  }

  private JsonNode rename(String name) throws Exception {
    return answer(
            host,
            """
            mutation { renameHousehold(input: {householdId: "%s", name: "%s"}) {
              userErrors { __typename ... on InputMutationError { inputPath } } } }
            """
                .formatted(host.household().getId(), name))
        .at("/data/renameHousehold/userErrors");
  }

  private void endTheVisit() throws Exception {
    var visit =
        shareRepository.findByProfileId(visitor.profile().getId()).stream()
            .filter(share -> share.getHouseholdId().equals(host.household().getId()))
            .findFirst()
            .orElseThrow();
    var answer =
        answer(
            host,
            """
            mutation { endProfileShare(input: {shareId: "%s"}) { userErrors { __typename } } }
            """
                .formatted(visit.getId()));
    assertThat(answer.at("/data/endProfileShare/userErrors")).isEmpty();
  }

  private String messageToldToTheVisitor() throws Exception {
    return answer(
            visitor,
            """
            { notifications(first: 1) { edges { node {
              ... on ProfileShareEndedNotification { message } } } } }
            """)
        .at("/data/notifications/edges/0/node/message")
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
