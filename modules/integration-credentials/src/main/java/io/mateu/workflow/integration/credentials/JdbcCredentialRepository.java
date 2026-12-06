package io.mateu.workflow.integration.credentials;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Credentials in the engine's database ({@code workflow_credential}, {@code workflow_credential_audit}). */
public final class JdbcCredentialRepository implements CredentialRepository {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COLUMNS = "name, type, description, hosts, settings, status, status_reason, key_id,"
            + " wrapped_key, ciphertext, created_at, created_by, updated_at, updated_by, last_used_at";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate ownTransaction;

    public JdbcCredentialRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        // A transaction of its own (REQUIRES_NEW): a refreshed — possibly rotated — token must be kept even when
        // the caller's transaction rolls back, or the store would hold a refresh token the provider has revoked.
        this.ownTransaction = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private final RowMapper<Stored> storedMapper = (rs, row) -> new Stored(
            new Credential(rs.getString("name"), CredentialType.of(rs.getString("type")), rs.getString("description"),
                    readList(rs.getString("hosts")), readMap(rs.getString("settings")),
                    CredentialStatus.valueOf(rs.getString("status")), rs.getString("status_reason"),
                    instant(rs.getTimestamp("created_at")), rs.getString("created_by"),
                    instant(rs.getTimestamp("updated_at")), rs.getString("updated_by"),
                    instant(rs.getTimestamp("last_used_at"))),
            new SealedSecrets(rs.getString("key_id"), rs.getString("wrapped_key"), rs.getString("ciphertext")));

    @Override
    public Optional<Stored> find(String name) {
        return jdbc.query("SELECT " + COLUMNS + " FROM workflow_credential WHERE name = ?", storedMapper, name)
                .stream().findFirst();
    }

    @Override
    public List<Credential> findAll() {
        return jdbc.query("SELECT " + COLUMNS + " FROM workflow_credential ORDER BY name", storedMapper)
                .stream().map(Stored::credential).toList();
    }

    @Override
    public boolean insert(Stored stored) {
        var c = stored.credential();
        var s = stored.secrets();
        try {
            jdbc.update("INSERT INTO workflow_credential (" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    c.name(), c.type().id(), c.description(), write(c.hosts()), write(c.settings()), c.status().name(),
                    c.statusReason(), s.keyId(), s.wrappedKey(), s.ciphertext(), ts(c.createdAt()), c.createdBy(),
                    ts(c.updatedAt()), c.updatedBy(), ts(c.lastUsedAt()));
            return true;
        } catch (DuplicateKeyException taken) {
            return false;
        }
    }

    @Override
    public void update(Stored stored) {
        var c = stored.credential();
        var s = stored.secrets();
        jdbc.update("UPDATE workflow_credential SET description = ?, hosts = ?, settings = ?, status = ?, status_reason = ?,"
                        + " key_id = ?, wrapped_key = ?, ciphertext = ?, updated_at = ?, updated_by = ? WHERE name = ?",
                c.description(), write(c.hosts()), write(c.settings()), c.status().name(), c.statusReason(),
                s.keyId(), s.wrappedKey(), s.ciphertext(), ts(c.updatedAt()), c.updatedBy(), c.name());
    }

    @Override
    public <T> T locked(String name, java.util.function.Function<Optional<Stored>, T> work) {
        return ownTransaction.execute(status -> work.apply(
                jdbc.query("SELECT " + COLUMNS + " FROM workflow_credential WHERE name = ? FOR UPDATE", storedMapper, name)
                        .stream().findFirst()));
    }

    @Override
    public void delete(String name) {
        jdbc.update("DELETE FROM workflow_credential WHERE name = ?", name);
    }

    @Override
    public void touch(String name, Instant usedAt) {
        jdbc.update("UPDATE workflow_credential SET last_used_at = ? WHERE name = ?", ts(usedAt), name);
    }

    @Override
    public void audit(CredentialAuditEntry entry) {
        jdbc.update("INSERT INTO workflow_credential_audit (id, credential_name, action, actor, at, detail) VALUES (?,?,?,?,?,?)",
                entry.id(), entry.credentialName(), entry.action(), entry.actor(), ts(entry.at()), entry.detail());
    }

    @Override
    public List<CredentialAuditEntry> auditOf(String name, int limit) {
        return jdbc.query("SELECT id, credential_name, action, actor, at, detail FROM workflow_credential_audit"
                        + " WHERE credential_name = ? ORDER BY at DESC",
                (rs, row) -> new CredentialAuditEntry(rs.getString("id"), rs.getString("credential_name"),
                        rs.getString("action"), rs.getString("actor"), instant(rs.getTimestamp("at")), rs.getString("detail")),
                name).stream().limit(limit).toList();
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
            throw new IllegalStateException("Unreadable credential hosts: " + json, e);
        }
    }

    private static Map<String, String> readMap(String json) {
        try {
            return json == null ? Map.of() : JSON.readValue(json, new TypeReference<Map<String, String>>() {
            });
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Unreadable credential settings", e);
        }
    }
}
