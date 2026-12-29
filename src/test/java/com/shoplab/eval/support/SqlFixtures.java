package com.shoplab.eval.support;

import io.r2dbc.postgresql.codec.Json;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.r2dbc.core.DatabaseClient;

/**
 * Seeds, cleans, counts and reads rows of the eval tables without {@code JdbcTemplate}: in {@code r2dbc} mode the
 * application has no {@code DataSource}. It blocks on purpose, because a test thread is not an event loop.
 *
 * <p>Parameters are positional and written as {@code $1}, {@code $2}... A {@code null} argument is bound as
 * {@code text}, so a nullable {@code jsonb} parameter is written {@code CAST($n AS jsonb)}. {@code jsonb} columns that
 * come back as {@link Json} are returned as their text, so queries and assertions written for JDBC keep working.
 */
public final class SqlFixtures {

    private final DatabaseClient client;

    public SqlFixtures(DatabaseClient client) {
        this.client = client;
    }

    /** Runs an {@code INSERT}, {@code UPDATE} or {@code DELETE} and returns the number of rows it touched. */
    public long update(String sql, Object... args) {
        return bind(client.sql(sql), args).fetch().rowsUpdated().block();
    }

    /** The first column of the single row of the query. */
    public <T> T queryForObject(String sql, Class<T> type, Object... args) {
        List<T> rows = queryForList(sql, type, args);
        if (rows.size() != 1) {
            throw new IllegalStateException("Expected one row and got " + rows.size() + " for: " + sql);
        }
        return rows.get(0);
    }

    /** The first column of every row of the query. */
    public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
        return bind(client.sql(sql), args).map((row, metadata) -> row.get(0, type)).all().collectList().block();
    }

    /** Every row of the query as column name to value; {@code jsonb} values are their text. */
    public List<Map<String, Object>> queryForList(String sql, Object... args) {
        return bind(client.sql(sql), args).map((row, metadata) -> {
            Map<String, Object> values = new LinkedHashMap<>();
            metadata.getColumnMetadatas().forEach(column -> {
                Object value = row.get(column.getName());
                values.put(column.getName(), value instanceof Json json ? json.asString() : value);
            });
            return values;
        }).all().collectList().block();
    }

    /** {@code count(*)}-like query: one number as an {@code int}. */
    public int count(String sql, Object... args) {
        return queryForObject(sql, Long.class, args).intValue();
    }

    private static DatabaseClient.GenericExecuteSpec bind(DatabaseClient.GenericExecuteSpec spec, Object... args) {
        DatabaseClient.GenericExecuteSpec bound = spec;
        for (int index = 0; index < args.length; index++) {
            bound = args[index] == null ? bound.bindNull(index, String.class) : bound.bind(index, args[index]);
        }
        return bound;
    }
}
