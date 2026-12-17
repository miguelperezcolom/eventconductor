package io.mateu.workflow.infra.out.persistence;

import javax.sql.DataSource;
import java.sql.DatabaseMetaData;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The shape of a migrated schema, as JDBC metadata reports it on any database: each table's columns
 * (with whether they take NULL) and its index names, all lower-cased. Two databases migrated by their
 * own migrations must produce the same shape — that is what keeps the per-database migrations in step.
 */
record SchemaParity(Map<String, Set<String>> columns, Map<String, Set<String>> indexes) {

    static SchemaParity of(DataSource dataSource) throws Exception {
        var columns = new TreeMap<String, Set<String>>();
        var indexes = new TreeMap<String, Set<String>>();
        try (var connection = dataSource.getConnection()) {
            var meta = connection.getMetaData();
            var catalog = connection.getCatalog();
            var schema = connection.getSchema();
            try (var tables = meta.getTables(catalog, schema, "%", new String[]{"TABLE"})) {
                while (tables.next()) {
                    var table = tables.getString("TABLE_NAME");
                    var name = table.toLowerCase(Locale.ROOT);
                    if (name.contains("history")) {
                        continue;
                    }
                    var cols = new TreeSet<String>();
                    try (var rs = meta.getColumns(catalog, schema, table, "%")) {
                        while (rs.next()) {
                            cols.add(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT)
                                    + (rs.getInt("NULLABLE") == DatabaseMetaData.columnNoNulls ? " not null" : ""));
                        }
                    }
                    columns.put(name, cols);
                    var idx = new TreeSet<String>();
                    try (var rs = meta.getIndexInfo(catalog, schema, table, false, false)) {
                        while (rs.next()) {
                            var index = rs.getString("INDEX_NAME");
                            if (index != null && index.toLowerCase(Locale.ROOT).startsWith("idx_")) {
                                idx.add(index.toLowerCase(Locale.ROOT));
                            }
                        }
                    }
                    indexes.put(name, idx);
                }
            }
        }
        return new SchemaParity(columns, indexes);
    }
}
