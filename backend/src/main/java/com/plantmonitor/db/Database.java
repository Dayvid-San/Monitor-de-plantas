package com.plantmonitor.db;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Conexão única e síncrona ao SQLite (data/plants.db), no mesmo espírito do
 * better-sqlite3 usado na versão Node.js: sem pool, sem ORM, helpers finos
 * sobre JDBC puro.
 */
public class Database {
    /** Diretório de dados (plants.db, photos/, vapid.json). Sobrescrevível com a env DATA_DIR. */
    public static String DATA_DIR = System.getenv().getOrDefault("DATA_DIR", "data");
    public static String PHOTOS_DIR = DATA_DIR + File.separator + "photos";

    private static Connection connection;

    public static synchronized Connection get() {
        if (connection == null) {
            throw new IllegalStateException("Database.init() precisa ser chamado antes de Database.get()");
        }
        return connection;
    }

    public static synchronized void init() {
        init(DATA_DIR);
    }

    /** Abre (ou cria) o banco em {@code dataDir}; usado pelos testes com um diretório temporário. */
    public static synchronized void init(String dataDir) {
        close();
        DATA_DIR = dataDir;
        PHOTOS_DIR = dataDir + File.separator + "photos";
        new File(PHOTOS_DIR).mkdirs();
        try {
            connection = DriverManager.getConnection("jdbc:sqlite:" + DATA_DIR + File.separator + "plants.db");
            try (Statement st = connection.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA foreign_keys=ON");
            }
            applySchema();
            addMissingColumns();
        } catch (SQLException e) {
            throw new RuntimeException("Falha ao abrir o banco de dados", e);
        }
    }

    public static synchronized void close() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // nada a fazer: a conexão será descartada de qualquer forma
            }
            connection = null;
        }
    }

    private static void applySchema() throws SQLException {
        String schema = readResource("/schema.sql");
        try (Statement st = connection.createStatement()) {
            for (String statement : schema.split(";")) {
                String trimmed = statement.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
            // O esquema não migra sozinho: coluna nova em tabela existente entra aqui, tolerando já existir.
            try {
                st.execute("ALTER TABLE plants ADD COLUMN camera_id TEXT");
            } catch (SQLException e) {
                if (e.getMessage() == null || !e.getMessage().contains("duplicate column")) throw e;
            }
        }
    }

    // CREATE TABLE IF NOT EXISTS não altera tabelas já criadas: bancos de versões
    // anteriores recebem aqui as colunas novas (mesma definição do schema.sql).
    private static final String[][] ADDED_COLUMNS = {
        {"plants", "has_soil_sensor", "INTEGER NOT NULL DEFAULT 1"},
        {"plants", "has_pump", "INTEGER NOT NULL DEFAULT 1"},
        {"plants", "has_light_sensor", "INTEGER NOT NULL DEFAULT 1"},
        {"plants", "has_lamp", "INTEGER NOT NULL DEFAULT 0"},
        {"plants", "has_camera", "INTEGER NOT NULL DEFAULT 1"},
        {"plants", "water_mode", "TEXT NOT NULL DEFAULT 'moisture'"},
        {"plants", "water_time_min", "INTEGER NOT NULL DEFAULT 480"},
        {"plants", "water_time2_min", "INTEGER"},
        {"plants", "water_every_days", "INTEGER NOT NULL DEFAULT 1"},
        {"plants", "water_seconds", "INTEGER NOT NULL DEFAULT 5"},
        {"plants", "water_since", "INTEGER NOT NULL DEFAULT 0"},
        {"plants", "water_start_day", "INTEGER NOT NULL DEFAULT 0"},
        {"plants", "light_min", "INTEGER NOT NULL DEFAULT 40"},
        {"plants", "light_start_min", "INTEGER NOT NULL DEFAULT 420"},
        {"plants", "light_end_min", "INTEGER NOT NULL DEFAULT 1140"},
        {"plants", "lamp_mode", "TEXT NOT NULL DEFAULT 'off'"},
        {"plants", "lamp_mode_at", "TEXT"},
        {"plants", "lamp_return_mode", "TEXT NOT NULL DEFAULT 'off'"},
        {"plants", "soil_raw_dry", "INTEGER"},
        {"plants", "soil_raw_wet", "INTEGER"},
        {"plants", "light_raw_dark", "INTEGER"},
        {"plants", "light_raw_bright", "INTEGER"},
        {"plants", "water_lockout", "INTEGER NOT NULL DEFAULT 0"},
        {"readings", "soil_raw", "INTEGER"},
        {"readings", "light_raw", "INTEGER"},
        {"readings", "lamp_on", "INTEGER NOT NULL DEFAULT 0"},
    };

    private static void addMissingColumns() throws SQLException {
        for (String[] c : ADDED_COLUMNS) {
            boolean exists = queryAll("PRAGMA table_info(" + c[0] + ")").stream()
                .anyMatch(row -> c[1].equals(row.get("name")));
            if (exists) continue;
            try (Statement st = connection.createStatement()) {
                st.execute("ALTER TABLE " + c[0] + " ADD COLUMN " + c[1] + " " + c[2]);
                // water_mode substituiu a coluna auto_water
                if (c[1].equals("water_mode")) st.execute("UPDATE plants SET water_mode = 'manual' WHERE auto_water = 0");
            }
        }
    }

    private static String readResource(String path) {
        try (InputStream is = Database.class.getResourceAsStream(path)) {
            if (is == null) throw new IOException("Recurso não encontrado: " + path);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Equivalente a db.prepare(sql).all(params) do better-sqlite3. */
    public static List<Map<String, Object>> queryAll(String sql, Object... params) {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement ps = get().prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                rows.addAll(toMaps(rs));
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        return rows;
    }

    /** Equivalente a db.prepare(sql).get(params) do better-sqlite3 (null se não achar). */
    public static Map<String, Object> queryOne(String sql, Object... params) {
        List<Map<String, Object>> rows = queryAll(sql, params);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Equivalente a db.prepare(sql).run(params) — retorna o id gerado (ou -1 se não houver). */
    public static long update(String sql, Object... params) {
        try (PreparedStatement ps = get().prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bind(ps, params);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) return keys.getLong(1);
            }
            return -1;
        } catch (SQLException e) {
            throw new DbException(e);
        }
    }

    private static void bind(PreparedStatement ps, Object[] params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            if (params[i] == null) {
                ps.setNull(i + 1, java.sql.Types.NULL);
            } else {
                ps.setObject(i + 1, params[i]);
            }
        }
    }

    private static List<Map<String, Object>> toMaps(ResultSet rs) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        ResultSetMetaData meta = rs.getMetaData();
        int columns = meta.getColumnCount();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= columns; i++) {
                row.put(meta.getColumnLabel(i), rs.getObject(i));
            }
            rows.add(row);
        }
        return rows;
    }

    /** Envolve SQLException para expor o código de erro do SQLite (ex. constraint UNIQUE) sem checked exceptions. */
    public static class DbException extends RuntimeException {
        public final String sqliteErrorCode;

        DbException(SQLException cause) {
            super(cause);
            this.sqliteErrorCode = extractCode(cause);
        }

        private static String extractCode(SQLException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains("UNIQUE constraint failed")) return "SQLITE_CONSTRAINT_UNIQUE";
            return "SQLITE_ERROR";
        }
    }
}
