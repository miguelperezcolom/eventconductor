package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.sql.SQLException;

@Configuration
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
@Slf4j
public class DbLockDialectFactory {

    private final DataSource dataSource;

    @Bean
    public DbLockDialect dbLockDialect() {
        DbLockDialect dialect;
        try (var con = dataSource.getConnection()) {
            dialect = forProductName(con.getMetaData().getDatabaseProductName().toLowerCase());
            // A privilege the locks need and the user lacks fails the start, with the grant to give, rather than
            // every lock call afterwards (an engine that accepts processes and runs none).
            dialect.verify(con);
            return dialect;
        } catch (SQLException e) {
            // The database may simply not be up yet (the engine boots without it and its
            // pollers reconnect once it appears), so fall back to the JDBC url. The dialect
            // only shapes the lock SQL used later, once connections actually exist.
            var url = jdbcUrl();
            log.warn("Database unreachable while choosing the lock dialect, inferring it from "
                    + "JDBC url {} ({})", url, e.getMessage());
            return forProductName(vendorOf(url));
        }
    }

    private String jdbcUrl() {
        return dataSource instanceof HikariDataSource hikari ? hikari.getJdbcUrl() : null;
    }

    /**
     * The database a JDBC url names, from its scheme only: a host or a database called {@code auth2} is not an H2,
     * whose locks are this JVM's and would let two nodes into one process.
     */
    static String vendorOf(String url) {
        var parts = (url == null ? "" : url.toLowerCase(java.util.Locale.ROOT)).split(":", 3);
        return parts.length < 2 || !"jdbc".equals(parts[0]) ? "" : parts[1];
    }

    static DbLockDialect forProductName(String dbProduct) {
        if (dbProduct.contains("oracle")) {
            log.info("Distributed lock dialect: Oracle DBMS_LOCK");
            return new OracleDbLockDialect();
        } else if (dbProduct.contains("mariadb") || dbProduct.contains("mysql")) {
            log.info("Distributed lock dialect: MariaDB/MySQL GET_LOCK");
            return new MariaDbLockDialect();
        } else if (dbProduct.contains("h2")) {
            log.info("Distributed lock dialect: H2 in-process locks");
            return new H2DbLockDialect();
        } else {
            log.info("Distributed lock dialect: PostgreSQL advisory locks");
            return new PostgresDbLockDialect();
        }
    }
}
