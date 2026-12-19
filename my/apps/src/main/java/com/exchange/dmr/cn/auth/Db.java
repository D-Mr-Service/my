package com.exchange.dmr.cn.auth;

import com.exchange.dmr.cn.Log;

import javax.sql.DataSource;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/**
 * One table, one encrypted envelope. All runtime keys are persisted in payload.
 */
final class Db implements AuthService.Store {
    private final DataSource source;
    // Resolve once under the startup lock. Pool connections may have different search paths.
    private final String table;

    Db(DataSource source, String legacyMaster) throws Exception {
        this.source = source;
        Log.info("Authorization DB initialization started");
        try (Connection c = source.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (Statement s = c.createStatement()) {
                    s.execute("SELECT pg_catalog.pg_advisory_xact_lock(618743920351)");
                    table = resolveTable(s);
                }
                byte[] old = read(c);
                MasterKey.Opened opened;
                boolean migrate = false;
                if (old == null) {
                    opened = MasterKey.create(new Properties());
                    Log.info("Random database data key initialized");
                } else if (MasterKey.isEnvelope(old)) {
                    opened = MasterKey.open(old);
                    Log.info("Database key envelope and state decrypted");
                } else {
                    if (old.length == 0 || old[0] != 1)
                        throw new GeneralSecurityException("Unknown authorization state format; restore backup");
                    if (legacyMaster == null || legacyMaster.isBlank())
                        throw new GeneralSecurityException("Legacy encrypted state exists; original AUTH_MASTER_KEY required once for migration; no data overwritten");
                    Properties restored = AuthState.decode(old, AuthState.master(legacyMaster));
                    opened = MasterKey.create(restored);
                    migrate = true;
                    Log.info("Legacy state authenticated; migrating database envelope");
                }
                Properties p = opened.state();
                boolean changed = AuthState.initialize(p, old != null);
                // This application is a single owner, single backend instance. Restart ends all old login leases.
                if (AuthService.invalidateOnStartup(p)) {
                    changed = true;
                    Log.info("Previous login sessions revoked on backend startup");
                }
                if (old == null || changed || migrate) {
                    write(c, opened);
                    Log.info("Encrypted authorization envelope saved");
                } else Log.info("Existing authorization data preserved");
                c.commit();
                Log.info("Authorization DB initialization committed");
            } catch (Exception e) {
                c.rollback();
                Log.error("Authorization DB transaction rolled back", e);
                throw e;
            }
        }
    }

    private static String tableIn(String schema) {
        return "\"" + schema.replace("\"", "\"\"") + "\".\"pa_auth_secure\"";
    }

    private static String resolveTable(Statement s) throws SQLException {
        // to_regclass('pa_auth_secure') misses tables outside the effective search path.
        // Look for stored state before creating anything. Never move, drop or copy login data.
        String existing = null;
        try (ResultSet r = s.executeQuery("""
                SELECT n.nspname, c.relkind, pg_catalog.pg_table_is_visible(c.oid),
                       c.relowner = (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user),
                       pg_catalog.has_schema_privilege(n.oid, 'USAGE')
                FROM pg_catalog.pg_class c
                JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                WHERE c.relname = 'pa_auth_secure' AND c.relpersistence <> 't'
                ORDER BY n.nspname LIMIT 2
                """)) {
            if (r.next()) {
                String schema = r.getString(1);
                boolean knownOwner = r.getBoolean(4) && ("public".equals(schema) || "pa_auth".equals(schema));
                if (!"r".equals(r.getString(2)) || !r.getBoolean(5) || (!r.getBoolean(3) && !knownOwner))
                    throw new SQLException("Existing pa_auth_secure is inaccessible or outside the trusted schema. Check search_path, USAGE and table ownership. No new login state created.");
                if (r.next())
                    throw new SQLException("Several schemas contain pa_auth_secure. Verify the intended login database before continuing.");
                existing = tableIn(schema);
            }
        }
        if (existing != null) {
            Log.info("Authorization table found; keeping existing location");
            return existing;
        }

        String schema;
        try (ResultSet r = s.executeQuery("SELECT pg_catalog.current_schema()")) {
            if (!r.next()) throw new SQLException("Could not determine PostgreSQL schema");
            schema = r.getString(1);
        }
        if (schema == null) {
            // No default schema. Do not change database-wide settings or grant privileges.
            s.execute("CREATE SCHEMA IF NOT EXISTS pa_auth");
            schema = "pa_auth";
        }
        if (schema.startsWith("pg_") || "information_schema".equals(schema))
            throw new SQLException("Select an application schema for pa_auth_secure");
        String target = tableIn(schema);
        s.executeUpdate("CREATE TABLE " + target + " (id SMALLINT PRIMARY KEY CHECK (id=1), payload BYTEA NOT NULL)");
        Log.info("Authorization table created");
        return target;
    }

    private byte[] read(Connection c) throws SQLException {
        try (var s = c.prepareStatement("SELECT payload FROM " + table + " WHERE id=1 FOR UPDATE"); var r = s.executeQuery()) {
            return r.next() ? r.getBytes(1) : null;
        }
    }

    private void write(Connection c, MasterKey.Opened opened) throws Exception {
        try (var s = c.prepareStatement("INSERT INTO " + table + " (id,payload) VALUES(1,?) ON CONFLICT(id) DO UPDATE SET payload=EXCLUDED.payload")) {
            s.setBytes(1, MasterKey.seal(opened));
            s.executeUpdate();
        }
    }

    public <T> T transaction(AuthService.Work<T> work) throws Exception {
        try (Connection c = source.getConnection()) {
            c.setAutoCommit(false);
            try {
                Log.info("Authorization DB transaction started");
                byte[] old = read(c);
                if (old == null) throw new SQLException("Authorization state missing");
                Log.info("Decrypting database key and authorization state");
                MasterKey.Opened opened = MasterKey.open(old);
                Properties p = opened.state(), before = new Properties();
                before.putAll(p);
                T result = work.apply(p);
                if (!p.equals(before)) {
                    Log.info("Encrypting changed authorization state");
                    write(c, opened);
                }
                c.commit();
                Log.info("Authorization DB transaction committed");
                return result;
            } catch (Exception e) {
                c.rollback();
                Log.error("Authorization DB transaction rolled back", e);
                throw e;
            }
        }
    }
}
