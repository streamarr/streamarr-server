package com.streamarr.server.repositories.architecturefixture;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Query;

public interface RepositoryQueryFixture {

  @Query("select 1")
  Object findWithJpql();

  @EntityGraph
  Object findWithUnnamedGraph();

  @EntityGraph(value = "Movie.externalIds", attributePaths = "externalIds")
  Object findWithNamedGraphAndAttributePaths();

  interface WithoutEntityGraphs {
    Object findByTitle(String title);
  }
}
