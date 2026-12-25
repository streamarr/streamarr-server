package com.streamarr.server.support;

import com.streamarr.server.fixtures.UpgradeDatabase;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.boot.flyway.autoconfigure.FlywayDataSource;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Gives an upgrade test's server a database of its own. The startup then finds the schema that the
 * old rows were stored under, without hand-built copies of historical tables, and no rows of the
 * other test classes.
 */
@TestConfiguration(proxyBeanMethods = false)
public class UpgradeDatabaseConfiguration {

  @Bean
  UpgradeDatabase upgradeDatabase(JdbcConnectionDetails connectionDetails) throws SQLException {
    return UpgradeDatabase.create(connectionDetails);
  }

  @Bean
  @FlywayDataSource
  DataSource dataSource(UpgradeDatabase database) {
    return database.dataSource();
  }
}
