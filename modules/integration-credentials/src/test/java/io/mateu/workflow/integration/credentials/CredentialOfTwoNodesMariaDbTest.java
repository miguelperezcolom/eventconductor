package io.mateu.workflow.integration.credentials;

/** The same tests, on MariaDB. Skipped without Docker. */
class CredentialOfTwoNodesMariaDbTest extends CredentialOfTwoNodesTest {

    @Override
    java.util.function.Supplier<Stores> newDatabase() throws Exception {
        return jdbc(CredentialsMariaDb.freshDatabase());
    }
}
