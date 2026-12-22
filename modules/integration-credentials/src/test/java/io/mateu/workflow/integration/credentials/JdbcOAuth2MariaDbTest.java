package io.mateu.workflow.integration.credentials;

/** The same tests, on MariaDB with the MariaDB migrations. Skipped without Docker. */
class JdbcOAuth2MariaDbTest extends JdbcOAuth2Test {

    @Override
    javax.sql.DataSource newDatabase() {
        return CredentialsMariaDb.freshDatabase();
    }
}
