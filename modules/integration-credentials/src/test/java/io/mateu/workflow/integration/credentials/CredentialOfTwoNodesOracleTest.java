package io.mateu.workflow.integration.credentials;

/** The same tests, on Oracle. Skipped without Docker. */
class CredentialOfTwoNodesOracleTest extends CredentialOfTwoNodesTest {

    @Override
    java.util.function.Supplier<Stores> newDatabase() throws Exception {
        return jdbc(CredentialsOracle.freshDatabase());
    }
}
