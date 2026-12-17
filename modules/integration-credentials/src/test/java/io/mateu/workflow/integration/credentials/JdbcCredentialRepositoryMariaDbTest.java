package io.mateu.workflow.integration.credentials;

/** The same tests, on MariaDB with the MariaDB migrations. Skipped without Docker. */
class JdbcCredentialRepositoryMariaDbTest extends JdbcCredentialRepositoryTest {

    @Override
    javax.sql.DataSource newDatabase() {
        return CredentialsMariaDb.freshDatabase();
    }
}
