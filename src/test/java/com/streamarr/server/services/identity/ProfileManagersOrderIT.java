package com.streamarr.server.services.identity;

import static com.streamarr.server.fixtures.PaginationFixture.firstSeek;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.pagination.OrderKey;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.ProfileCastSupport;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

/** Clients place a changed manager by its order key, so the keys must sort as the list does. */
// Schema-mutating fixtures use a separate pool without cached result-column metadata.
@TestPropertySource(
    properties = "spring.datasource.hikari.data-source-properties.prepareThreshold=0")
@Transactional
@Tag("IntegrationTest")
@DisplayName("Profile Managers Order Integration Tests")
class ProfileManagersOrderIT extends AbstractIntegrationTest {

  @Autowired private JdbcTemplate jdbc;
  @Autowired private AuthTestSupport auth;
  @Autowired private ProfileCastSupport cast;
  @Autowired private UserAccountRepository accounts;

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"C", "en-US-x-icu", "sv-SE-x-icu"})
  @DisplayName(
      "Should keep the managers in the byte order of their names when the collation differs")
  void shouldKeepTheManagersInTheByteOrderOfTheirNamesWhenTheCollationDiffers(String collation) {
    jdbc.execute(
        "ALTER TABLE user_account ALTER COLUMN display_name TYPE TEXT COLLATE \"%s\""
            .formatted(collation));
    var own = auth.createIdentity();
    cast.rename(own, "Zoe");
    for (var name : List.of("Zed", "Émile", "abe b", "Abe-a", "_ann", "Åsa", "émile z")) {
      var manager = auth.createIdentity();
      cast.rename(manager, name);
      cast.grant(manager, own.profile());
    }

    var rows =
        accounts.rowsManaging(own.profile().getId(), firstSeek(ManagerListOrder.MANAGERS, 20));

    assertThat(rows)
        .extracting(row -> row.item().getDisplayName())
        .containsExactly("Zoe", "_ann", "abe b", "Abe-a", "Zed", "Åsa", "Émile", "émile z");
    assertThat(rows)
        .extracting(row -> OrderKey.encode(ManagerListOrder.MANAGERS, row.position()))
        .isSorted();
  }
}
