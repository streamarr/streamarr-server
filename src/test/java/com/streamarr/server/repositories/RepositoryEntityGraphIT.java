package com.streamarr.server.repositories;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import jakarta.persistence.EntityManager;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactoryBean;

@Tag("IntegrationTest")
@DisplayName("Repository entity graphs")
class RepositoryEntityGraphIT extends AbstractIntegrationTest {

  @Autowired private List<JpaRepositoryFactoryBean<?, ?, ?>> factories;
  @Autowired private EntityManager entityManager;

  @Test
  @DisplayName("Should resolve the graph for the domain type when a repository method names one")
  void shouldResolveTheGraphWhenARepositoryMethodNamesOne() {
    for (var factory : factories) {
      var repository = factory.getRepositoryInformation();
      assertThat(repository.getRepositoryInterface().getMethods())
          .filteredOn(method -> method.isAnnotationPresent(EntityGraph.class))
          .allSatisfy(method ->
              assertThat(entityManager.getEntityGraphs(repository.getDomainType()))
                  .as("Registered graphs for %s", method)
                  .extracting(graph -> graph.getName())
                  .contains(method.getAnnotation(EntityGraph.class).value()));
    }
  }
}
