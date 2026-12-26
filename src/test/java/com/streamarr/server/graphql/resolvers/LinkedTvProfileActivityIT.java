package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MediaEntityFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.fixtures.SessionProgressFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.ProfileCastSupport;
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
@DisplayName("Linked TV Profile Activity Integration Tests")
class LinkedTvProfileActivityIT extends AbstractIntegrationTest {

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private ProfileCastSupport cast;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SessionProgressRepository progressRepository;

  private TestIdentity parent;
  private Profile kid;
  private Library library;
  private Movie movie;

  @BeforeEach
  void setUp() {
    parent = authTestSupport.createIdentity();
    kid = cast.profileManagedBy(parent, ProfileFixture.kidProfileBuilder());
    library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    movie = movieRepository.saveAndFlush(MediaEntityFixture.movieWithFile(library));
    progressRepository.saveAndFlush(
        SessionProgressFixture.progressBuilder(
                parent.profile().getId(), movie.getFiles().iterator().next().getId())
            .positionSeconds(600)
            .build());
  }

  @AfterEach
  void tearDown() {
    authTestSupport.deleteIdentity(parent);
    movieRepository.deleteById(movie.getId());
    libraryRepository.deleteById(library.getId());
  }

  @Test
  @DisplayName(
      "Should hide the Account holder's viewing activity when a linked TV has a Kid selected")
  void shouldHideTheAccountHoldersViewingActivityWhenALinkedTvHasAKidSelected() throws Exception {
    var tvWithKidSelected =
        authTestSupport.deviceBoundProfileBearer(parent.toBuilder().profile(kid).build());

    assertThat(activityOf(parent.profile(), tvWithKidSelected)).isEmpty();
  }

  @Test
  @DisplayName("Should list the selected Profile's own viewing activity when a linked TV asks")
  void shouldListTheSelectedProfilesOwnViewingActivityWhenALinkedTvAsks() throws Exception {
    assertThat(activityOf(parent.profile(), authTestSupport.deviceBoundProfileBearer(parent)))
        .hasSize(1);
  }

  private JsonNode activityOf(Profile profile, String bearer) throws Exception {
    var response =
        mockMvc
            .perform(
                graphqlRequest(
                    bearer,
                    "{ profileActivity(profileId: \"%s\") { edges { node { __typename } } } }"
                        .formatted(profile.getId())))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var answer = objectMapper.readTree(response);
    assertThat(answer.path("errors")).isEmpty();
    var edges = answer.at("/data/profileActivity/edges");
    assertThat(edges.isArray()).isTrue();
    return edges;
  }
}
