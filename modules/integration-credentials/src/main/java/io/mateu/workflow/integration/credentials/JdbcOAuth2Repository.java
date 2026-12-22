package io.mateu.workflow.integration.credentials;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** OAuth2 apps and pending consent flows in the engine's database. */
public final class JdbcOAuth2Repository implements OAuth2Repository {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String APP_COLUMNS = "name, description, authorization_uri, token_uri, scopes, pkce,"
            + " client_authentication, authorization_parameters, hosts, key_id, wrapped_key, ciphertext, created_at,"
            + " created_by, updated_at, updated_by";
    private static final String AUTHORIZATION_COLUMNS = "state_hash, credential_name, app, %s, description, hosts,"
            + " scope, redirect_uri, key_id, wrapped_key, ciphertext, created_by, created_at, expires_at";

    private final JdbcTemplate jdbc;
    /** The authorization columns, {@code mode} quoted on Oracle, where it is a reserved word. */
    private volatile String authorizationColumns;

    public JdbcOAuth2Repository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private String authorizationColumns() {
        var columns = authorizationColumns;
        if (columns == null) {
            var product = jdbc.execute((java.sql.Connection c) -> c.getMetaData().getDatabaseProductName());
            var oracle = product != null && product.toLowerCase(java.util.Locale.ROOT).contains("oracle");
            columns = AUTHORIZATION_COLUMNS.formatted(oracle ? "\"MODE\"" : "mode");
            authorizationColumns = columns;
        }
        return columns;
    }

    private final RowMapper<StoredApp> appMapper = (rs, row) -> new StoredApp(
            new OAuth2App(rs.getString("name"), rs.getString("description"), rs.getString("authorization_uri"),
                    rs.getString("token_uri"), readList(rs.getString("scopes")), rs.getBoolean("pkce"),
                    rs.getString("client_authentication"), readMap(rs.getString("authorization_parameters")),
                    readList(rs.getString("hosts")), OAuth2App.STORE, instant(rs.getTimestamp("created_at")),
                    rs.getString("created_by"), instant(rs.getTimestamp("updated_at")), rs.getString("updated_by")),
            new SealedSecrets(rs.getString("key_id"), rs.getString("wrapped_key"), rs.getString("ciphertext")));

    private final RowMapper<PendingAuthorization> authorizationMapper = (rs, row) -> new PendingAuthorization(
            rs.getString("state_hash"), rs.getString("credential_name"), rs.getString("app"), rs.getString("mode"),
            rs.getString("description"), readList(rs.getString("hosts")), rs.getString("scope"),
            rs.getString("redirect_uri"), rs.getString("key_id") == null ? null
                    : new SealedSecrets(rs.getString("key_id"), rs.getString("wrapped_key"), rs.getString("ciphertext")),
            rs.getString("created_by"), instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("expires_at")));

    @Override
    public Optional<StoredApp> findApp(String name) {
        return jdbc.query("SELECT " + APP_COLUMNS + " FROM workflow_oauth2_app WHERE name = ?", appMapper, name)
                .stream().findFirst();
    }

    @Override
    public List<OAuth2App> findAllApps() {
        return jdbc.query("SELECT " + APP_COLUMNS + " FROM workflow_oauth2_app ORDER BY name", appMapper)
                .stream().map(StoredApp::app).toList();
    }

    @Override
    public boolean insertApp(StoredApp stored) {
        var a = stored.app();
        var s = stored.client();
        try {
            jdbc.update("INSERT INTO workflow_oauth2_app (" + APP_COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    a.name(), a.description(), a.authorizationUri(), a.tokenUri(), write(a.scopes()), a.pkce(),
                    a.clientAuthentication(), write(a.authorizationParameters()), write(a.hosts()), s.keyId(),
                    s.wrappedKey(), s.ciphertext(), ts(a.createdAt()), a.createdBy(), ts(a.updatedAt()), a.updatedBy());
            return true;
        } catch (DuplicateKeyException taken) {
            return false;
        }
    }

    @Override
    public void updateApp(StoredApp stored) {
        var a = stored.app();
        var s = stored.client();
        jdbc.update("UPDATE workflow_oauth2_app SET description = ?, authorization_uri = ?, token_uri = ?, scopes = ?,"
                        + " pkce = ?, client_authentication = ?, authorization_parameters = ?, hosts = ?, key_id = ?,"
                        + " wrapped_key = ?, ciphertext = ?, updated_at = ?, updated_by = ? WHERE name = ?",
                a.description(), a.authorizationUri(), a.tokenUri(), write(a.scopes()), a.pkce(), a.clientAuthentication(),
                write(a.authorizationParameters()), write(a.hosts()), s.keyId(), s.wrappedKey(), s.ciphertext(),
                ts(a.updatedAt()), a.updatedBy(), a.name());
    }

    @Override
    public void deleteApp(String name) {
        jdbc.update("DELETE FROM workflow_oauth2_app WHERE name = ?", name);
    }

    @Override
    public void insertAuthorization(PendingAuthorization p) {
        var v = p.verifier();
        jdbc.update("INSERT INTO workflow_oauth2_authorization (" + authorizationColumns() + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                p.stateHash(), p.credentialName(), p.app(), p.mode(), p.description(), write(p.hosts()), p.scope(),
                p.redirectUri(), v == null ? null : v.keyId(), v == null ? null : v.wrappedKey(),
                v == null ? null : v.ciphertext(), p.createdBy(), ts(p.createdAt()), ts(p.expiresAt()));
    }

    @Override
    public Optional<PendingAuthorization> takeAuthorization(String stateHash) {
        var found = jdbc.query("SELECT " + authorizationColumns() + " FROM workflow_oauth2_authorization WHERE state_hash = ?",
                authorizationMapper, stateHash).stream().findFirst();
        // Only the caller whose DELETE removed the row completes the flow: a replayed state gets nothing.
        if (found.isEmpty() || jdbc.update("DELETE FROM workflow_oauth2_authorization WHERE state_hash = ?", stateHash) != 1) {
            return Optional.empty();
        }
        return found;
    }

    @Override
    public void discardAuthorizations(String app) {
        jdbc.update("DELETE FROM workflow_oauth2_authorization WHERE app = ?", app);
    }

    @Override
    public void purgeAuthorizations(Instant now) {
        jdbc.update("DELETE FROM workflow_oauth2_authorization WHERE expires_at < ?", ts(now));
    }

    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> readList(String json) {
        try {
            return json == null ? List.of() : JSON.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Unreadable OAuth2 list column", e);
        }
    }

    private static Map<String, String> readMap(String json) {
        try {
            return json == null ? Map.of() : JSON.readValue(json, new TypeReference<Map<String, String>>() {
            });
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Unreadable OAuth2 parameters column", e);
        }
    }
}
