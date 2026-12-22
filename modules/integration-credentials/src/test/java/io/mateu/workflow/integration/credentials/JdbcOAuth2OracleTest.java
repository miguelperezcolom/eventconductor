package io.mateu.workflow.integration.credentials;

/** The same tests, on Oracle with the Oracle migrations. Skipped without Docker. */
class JdbcOAuth2OracleTest extends JdbcOAuth2Test {

    @Override
    javax.sql.DataSource newDatabase() {
        return CredentialsOracle.freshDatabase();
    }
}
