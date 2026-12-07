package io.mateu.workflow.integration.credentials.console;

/**
 * Where the credential pages are declared for the console's Integrations menu (see {@code ConsoleMenuEntry}):
 * the menu links to these fields, and Mateu creates each page as a bean.
 */
public class CredentialPages {

    Credentials credentials;

    OAuth2Apps oauth2Apps;
}
