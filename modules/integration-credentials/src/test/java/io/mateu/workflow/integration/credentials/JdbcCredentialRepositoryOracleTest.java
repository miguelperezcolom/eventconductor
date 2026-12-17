package io.mateu.workflow.integration.credentials;

/** The same tests, on Oracle with the Oracle migrations. Skipped without Docker. */
class JdbcCredentialRepositoryOracleTest extends JdbcCredentialRepositoryTest {

    @Override
    javax.sql.DataSource newDatabase() {
        return CredentialsOracle.freshDatabase();
    }
}
