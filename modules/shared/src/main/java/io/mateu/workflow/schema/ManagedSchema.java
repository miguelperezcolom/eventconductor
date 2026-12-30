package io.mateu.workflow.schema;

import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;

/**
 * The database schema of one EventConductor engine, owned and applied by that engine.
 *
 * <p>The migrations ship inside the engine's own jar, and the engine runs them itself at startup.
 * They used to live in the standalone applications instead, which meant the schema only existed for
 * the deployment shape we happened to ship: anyone <em>embedding</em> the engine got no migrations
 * at all and ran on whatever {@code ddl-auto} produced — primary keys and nothing else, because
 * Hibernate's {@code update} path emits no index DDL. Every deadline scan, outbox claim and message
 * correlation then becomes a sequential scan. The engine's schema is part of the engine, so it
 * travels with it.
 *
 * <p><b>Its own history table.</b> Flyway identifies a migration by version number, and the host
 * application has its own migrations numbered from V1 as well. Sharing one history table would
 * collide the two numbering spaces on the first migration either side adds. Each engine therefore
 * records its history in a table of its own and never touches the host's, so the engine's schema
 * and the application's evolve independently in the same database.
 *
 * <p><b>Baselining at 0, not at 1.</b> {@code baselineOnMigrate} treats a non-empty schema as
 * "already up to date" and skips the baseline version — a fair guess for one application per
 * database, and wrong for both shapes we actually run: an embedder whose tables are the host's,
 * and the chart's deployment where the orchestrator, forms and rules apps share one database.
 * Whichever engine starts second finds tables (somebody else's), skips its own V1 and then dies on
 * the first migration that touches a table it never created. Every V1 creates only
 * {@code IF NOT EXISTS}, so applying it to a schema that already has those tables does nothing —
 * which is also what makes adopting this over a schema {@code ddl-auto} already built safe.
 *
 * <p><b>One set of migrations per database.</b> The migrations under {@code db/migration/<engine>} are
 * PostgreSQL's (H2 runs them in its PostgreSQL mode). MariaDB and Oracle read theirs from
 * {@code db/vendor/mariadb/<engine>} and {@code db/vendor/oracle/<engine>}: a baseline at the version
 * PostgreSQL had reached when that database was added, then every later migration written for it too.
 * The database is read from the connection, so nothing is configured. MySQL is refused: its
 * {@code CREATE INDEX} has no {@code IF NOT EXISTS}, and it is not tested.
 */
public final class ManagedSchema {

    private static final Logger log = LoggerFactory.getLogger(ManagedSchema.class);

    private static final boolean POSTGRES_SUPPORT = present("org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension");

    private static boolean present(String className) {
        try {
            Class.forName(className, false, ManagedSchema.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    private final String engine;
    private final String location;
    private final String historyTable;

    /**
     * @param engine       the engine whose schema this is ({@code workflow}, {@code forms},
     *                     {@code rules}) — used only in log lines
     * @param location     the Flyway location inside the engine jar, e.g.
     *                     {@code classpath:db/migration/workflow}
     * @param historyTable the table this engine records its own migration history in
     */
    public ManagedSchema(String engine, String location, String historyTable) {
        this.engine = engine;
        this.location = location;
        this.historyTable = historyTable;
    }

    /** The engine this schema belongs to ({@code workflow}, {@code forms}, {@code rules}). */
    public String engine() {
        return engine;
    }

    /** The Flyway location these migrations are read from. */
    public String location() {
        return location;
    }

    /**
     * Brings the engine's schema up to date on the given data source. Runs before the
     * {@code EntityManagerFactory} is built, so Hibernate always sees the finished schema.
     */
    public void migrate(DataSource dataSource) {
        var vendor = Vendor.of(dataSource);
        var location = vendor.location(this.location);
        vendor.requireFlywaySupport(engine);
        warnUnlessReadCommitted(dataSource);
        // The engine's own classloader rather than the thread context one: the migrations are
        // resources of the engine jar, and this has to resolve the same way whether the engine is
        // on a plain classpath, inside a Boot fat jar, or in a host application's module layer.
        var configuration = Flyway.configure(getClass().getClassLoader())
                .dataSource(dataSource)
                .locations(location)
                .table(historyTable)
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
                .outOfOrder(false);

        if (POSTGRES_SUPPORT && vendor == Vendor.POSTGRESQL) {
            // A session-level advisory lock rather than one held in an open transaction: an index built
            // CONCURRENTLY (2.33's V56.1) waits for every older transaction to end, Flyway's own included, and would
            // wait behind a transactional lock until it gave up. Only set where Flyway's PostgreSQL support is on the
            // classpath: elsewhere the property is unknown to Flyway, and there is no PostgreSQL to need it.
            configuration.configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false"));
        }
        var flyway = configuration.load();
        var result = waitingForAnotherReplica(flyway::migrate, engine, historyTable, CONCURRENT_START_WAIT);

        if (result.migrationsExecuted == 0) {
            log.info("EventConductor {} schema is up to date (history in {}, {}).", engine, historyTable, location);
        } else {
            log.info("EventConductor {} schema migrated to {} ({} migration(s) applied, history in {}, {}).",
                    engine, result.targetSchemaVersion, result.migrationsExecuted, historyTable, location);
        }
    }

    /** How long a replica waits for another one that is creating the schema at the same time. */
    static final java.time.Duration CONCURRENT_START_WAIT = java.time.Duration.ofSeconds(90);

    /**
     * {@code flyway.migrate()}, waiting while another replica creates the schema. Replicas started together on an
     * empty database race: one creates the history table, and another, finding it "already exists, and is empty"
     * (the first one's migrations not yet committed), is refused by Flyway's baseline and fails to start. That
     * state only means somebody else is migrating: wait and try again, and the history is there (or the lock
     * makes this one wait its turn). An empty history table that stays empty — a replica that died between
     * creating it and its first migration — still fails, with Flyway's own message, once the wait is over.
     *
     * <p>The interleaving: this replica finds no history table; the other creates it; this one then finds the
     * schema not empty (that table), so it baselines, and its baseline finds the table there and empty. Or no longer
     * empty, when the other one's migrations were committed just before: the next try finds the history and goes on.
     */
    static <T> T waitingForAnotherReplica(java.util.function.Supplier<T> migrate, String engine, String historyTable,
                                          java.time.Duration wait) {
        var deadline = System.nanoTime() + wait.toNanos();
        var pause = 250L;
        while (true) {
            try {
                return migrate.get();
            } catch (org.flywaydb.core.api.FlywayException e) {
                var message = String.valueOf(e.getMessage());
                var creating = message.contains("already exists, and is empty")
                        || message.contains("as it already contains migrations");
                if (!creating || System.nanoTime() > deadline) {
                    throw e;
                }
                log.info("EventConductor {} schema: another instance is creating it ({}); waiting {} ms.",
                        engine, historyTable, pause);
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                pause = Math.min(pause * 2, 4_000L);
            }
        }
    }

    /**
     * The engine is written for READ COMMITTED, PostgreSQL's and Oracle's default. MariaDB's is REPEATABLE READ, and any
     * database can be set to it. A transaction there does not see what others commit after its first read; on MariaDB
     * its gap locks also make the engine's concurrent claims ({@code FOR UPDATE SKIP LOCKED} on the outbox and the HTTP
     * task queue) deadlock each other under load.
     */
    private void warnUnlessReadCommitted(DataSource dataSource) {
        try (var connection = dataSource.getConnection()) {
            if (connection.getTransactionIsolation() != java.sql.Connection.TRANSACTION_READ_COMMITTED) {
                log.warn("EventConductor {} needs READ COMMITTED transactions, the isolation it is written for, and this "
                        + "database gives it another. In REPEATABLE READ (MariaDB's default) and SERIALIZABLE a transaction does "
                        + "not see what others have stored since it began: a process can stop for good, waiting for a lock or a "
                        + "message that is there already, and concurrent work is refused and repeated. Set "
                        + "spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED (DB_TRANSACTION_ISOLATION in "
                        + "the standalone apps), or READ COMMITTED as the default of the server.", engine);
            }
        } catch (java.sql.SQLException e) {
            log.debug("Could not read the transaction isolation", e);
        }
    }

    /** The database a data source points at, as far as the choice of migrations goes. */
    public enum Vendor {
        /** PostgreSQL, H2, and anything not recognised: the migrations under {@code db/migration}. */
        POSTGRESQL(null, null),
        MARIADB("mariadb", "org.flywaydb.database.mysql.mariadb.MariaDBDatabaseType"),
        ORACLE("oracle", "org.flywaydb.database.oracle.OracleDatabaseType");

        private final String folder;
        private final String flywaySupport;

        Vendor(String folder, String flywaySupport) {
            this.folder = folder;
            this.flywaySupport = flywaySupport;
        }

        /** Reads the database from a connection of the data source. */
        public static Vendor of(DataSource dataSource) {
            try (var connection = dataSource.getConnection()) {
                var meta = connection.getMetaData();
                return of(meta.getDatabaseProductName(), meta.getDatabaseProductVersion());
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException("Could not read the database product from the data source", e);
            }
        }

        /** From the JDBC product name and version ({@code DatabaseMetaData}). */
        public static Vendor of(String product, String version) {
            var name = product == null ? "" : product.toLowerCase(java.util.Locale.ROOT);
            var v = version == null ? "" : version.toLowerCase(java.util.Locale.ROOT);
            if (name.contains("mariadb") || (name.contains("mysql") && v.contains("mariadb"))) {
                return MARIADB;
            }
            if (name.contains("mysql")) {
                throw new IllegalStateException("MySQL is not supported by EventConductor's schema migrations: use "
                        + "MariaDB, or set <engine>.schema.enabled=false (workflow.schema.enabled, forms.schema.enabled, "
                        + "rules.schema.enabled) and own the schema yourself.");
            }
            if (name.contains("oracle")) {
                return ORACLE;
            }
            return POSTGRESQL;
        }

        /** Where this database's migrations of the given (PostgreSQL) location are. */
        public String location(String location) {
            if (folder == null) {
                return location;
            }
            var marker = "db/migration/";
            var at = location.indexOf(marker);
            if (at < 0) {
                throw new IllegalArgumentException("Not an engine migration location: " + location);
            }
            return location.substring(0, at) + "db/vendor/" + folder + "/" + location.substring(at + marker.length());
        }

        void requireFlywaySupport(String engine) {
            if (flywaySupport != null && !present(flywaySupport)) {
                var module = this == MARIADB ? "flyway-mysql" : "flyway-database-oracle";
                throw new IllegalStateException("The EventConductor " + engine + " schema needs Flyway's " + name()
                        + " support on the classpath: add org.flywaydb:" + module + ".");
            }
        }
    }
}
