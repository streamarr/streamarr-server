package com.streamarr.server.fixtures;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Makes PostgreSQL refuse every insert into a table until closed, as when the database fails, and
 * tells whether an insert was attempted.
 */
public final class RefusedInserts implements AutoCloseable {

  private final JdbcTemplate jdbc;
  private final String table;
  private final String name;

  private RefusedInserts(JdbcTemplate jdbc, String table) {
    this.jdbc = jdbc;
    this.table = table;
    this.name = "adversarial_refuse_" + table;
  }

  public static RefusedInserts into(JdbcTemplate jdbc, String table) {
    var refused = new RefusedInserts(jdbc, table);
    refused.create();
    return refused;
  }

  public boolean wereAttempted() {
    return Boolean.TRUE.equals(
        jdbc.queryForObject("SELECT is_called FROM " + name + "_attempt", Boolean.class));
  }

  private void create() {
    jdbc.execute("CREATE SEQUENCE " + name + "_attempt");
    jdbc.execute(
        """
        CREATE FUNCTION %1$s() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          PERFORM nextval('%1$s_attempt');
          RAISE EXCEPTION 'adversarial insert into %2$s refused';
        END;
        $$
        """
            .formatted(name, table));
    try {
      jdbc.execute(
          "CREATE TRIGGER %1$s BEFORE INSERT ON %2$s FOR EACH ROW EXECUTE FUNCTION %1$s()"
              .formatted(name, table));
    } catch (RuntimeException exception) {
      dropFunctionAndSequence();
      throw exception;
    }
  }

  @Override
  public void close() {
    jdbc.execute("DROP TRIGGER IF EXISTS " + name + " ON " + table);
    dropFunctionAndSequence();
  }

  private void dropFunctionAndSequence() {
    jdbc.execute("DROP FUNCTION " + name + "()");
    jdbc.execute("DROP SEQUENCE " + name + "_attempt");
  }
}
