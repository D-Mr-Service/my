package com.exchange.dmr.cn;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.*;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Java 21 / Spring Boot 3.4.x / PostgreSQL 17 + Pgpool-II integration tests.
 * Run: mvn test -Dtest=PostgreSQLIntegrationTest
 * Reads spring.datasource.url/username/password from the active Spring environment.
 * Only creates objects in a random, suite-owned schema. No business tables,
 * admin credentials, service restarts, failover, scale or backup operations.
 */
@SpringBootTest(classes = PostgreSQLIntegrationTest.JdbcOnlyConfig.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(value = 90, threadMode = Timeout.ThreadMode.SAME_THREAD)
class PostgreSQLIntegrationTest {
    @Configuration(proxyBeanMethods = false)
    static class JdbcOnlyConfig {}

    @Autowired private Environment environment;
    private String url, username, password;
    private final String schema = "ai_it_" + UUID.randomUUID().toString().replace("-", "");
    private final AtomicInteger sequence = new AtomicInteger();
    private boolean schemaCreated;
    private static final int QUERY_TIMEOUT = 15;

    @BeforeAll
    void setup() throws Exception {
        url = environment.getRequiredProperty("spring.datasource.url");
        username = environment.getRequiredProperty("spring.datasource.username");
        password = environment.getRequiredProperty("spring.datasource.password");
        // Safety guard: refuse to create test objects in another database or on a direct backend.
        assertTrue(url.matches("jdbc:postgresql://[^/?]+:55432/ai(?:\\?.*)?"),
                "请使用部署脚本的 Pgpool JDBC 入口：jdbc:postgresql://<host>:55432/ai");
        assertFalse(username.equalsIgnoreCase("postgres"), "请使用业务账号而非管理员");
        assertFalse(password.isBlank(), "数据库密码不能为空");
        // URL-level credentials override Properties in pgJDBC. Reject them so negative auth is valid.
        for (String part : url.substring(url.indexOf('?') < 0 ? url.length() : url.indexOf('?') + 1).split("&")) {
            String key = part.split("=", 2)[0];
            assertFalse(key.equalsIgnoreCase("user") || key.equalsIgnoreCase("password"),
                    "请将账号密码配置在独立的 datasource 属性中");
        }
        Class.forName("org.postgresql.Driver");
        try (Connection c = connect()) {
            assertEquals("ai", text(c, "SELECT current_database()"));
            assertEquals(username, text(c, "SELECT current_user"));
            // Confirm this is the proxy before creating anything.
            assertTrue(nodes().stream().anyMatch(n -> n.role.equals("primary")), "Pgpool 主节点不可见");
            execute(c, "CREATE SCHEMA " + schema);
            schemaCreated = true;
        }
        System.out.println("[PostgreSQL IT] isolated schema: " + schema);
    }

    @AfterAll
    void cleanup() throws SQLException {
        if (!schemaCreated) return;
        try (Connection c = connect()) {
            execute(c, "DROP SCHEMA " + schema + " CASCADE");
            schemaCreated = false;
            System.out.println("[PostgreSQL IT] cleaned: " + schema);
        }
    }

    private Properties credentials(String pw) {
        Properties p = new Properties();
        p.setProperty("user", username);
        p.setProperty("password", pw);
        p.setProperty("connectTimeout", "15");
        p.setProperty("sslResponseTimeout", "15000");
        p.setProperty("socketTimeout", "60");
        p.setProperty("tcpKeepAlive", "true");
        p.setProperty("cancelSignalTimeout", "5");
        p.setProperty("ApplicationName", "ai-postgresql-it");
        return p;
    }

    private Connection connect() throws SQLException {
        return connectWithRetry(url);
    }

    // Retry the initial connection only, never SQL or transaction commits.
    private Connection connectWithRetry(String jdbcUrl) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try { return DriverManager.getConnection(jdbcUrl, credentials(password)); }
            catch (SQLException failure) {
                boolean temporary = false;
                for (Throwable t = failure; t != null; t = t.getCause()) {
                    if (t instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("28")) throw failure;
                    if (t instanceof javax.net.ssl.SSLException) throw failure;
                    if (t instanceof java.net.SocketTimeoutException || t instanceof java.net.ConnectException || t instanceof java.io.EOFException) temporary = true;
                    if (t.getCause() == t) break;
                }
                if (!temporary || attempt >= 3) throw failure;
                System.err.println("PostgreSQL connection establishment retry " + attempt + "/2: " + failure.getSQLState());
                try { Thread.sleep(500L * attempt); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); failure.addSuppressed(interrupted); throw failure; }
            }
        }
    }

    // Preserve the configured URL for normal tests. Override protocol only for explicit diagnostics.
    private String protocolUrl(String mode, int threshold) {
        int q = url.indexOf('?');
        String base = q < 0 ? url : url.substring(0, q);
        List<String> params = new ArrayList<>();
        if (q >= 0) for (String param : url.substring(q + 1).split("&")) {
            String key = param.split("=", 2)[0];
            if (!param.isBlank() && !key.equalsIgnoreCase("preferQueryMode") && !key.equalsIgnoreCase("prepareThreshold")) params.add(param);
        }
        params.add("preferQueryMode=" + mode);
        params.add("prepareThreshold=" + threshold);
        return base + "?" + String.join("&", params);
    }

    private Connection simple() throws SQLException {
        return connectWithRetry(protocolUrl("simple", 0));
    }

    private PreparedStatement prepare(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement p = c.prepareStatement(sql);
        try {
            p.setQueryTimeout(QUERY_TIMEOUT);
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            return p;
        } catch (SQLException | RuntimeException ex) {
            try { p.close(); } catch (SQLException close) { ex.addSuppressed(close); }
            throw ex;
        }
    }

    private void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) { s.setQueryTimeout(QUERY_TIMEOUT); s.execute(sql); }
    }

    private int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = prepare(c, sql, args)) { return p.executeUpdate(); }
    }

    private Object value(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement p = prepare(c, sql, args); ResultSet r = p.executeQuery()) {
            assertTrue(r.next(), "查询未返回预期记录");
            Object result = r.getObject(1);
            assertFalse(r.next(), "查询返回多条记录而非单值");
            return result;
        }
    }

    private long number(Connection c, String sql, Object... args) throws SQLException {
        return ((Number) value(c, sql, args)).longValue();
    }

    private String text(Connection c, String sql, Object... args) throws SQLException {
        return (String) value(c, sql, args);
    }

    private String objectName(String prefix) { return schema + "." + prefix + sequence.incrementAndGet(); }

    private String table(Connection c) throws SQLException {
        String t = objectName("t");
        execute(c, "CREATE TABLE " + t + " (id bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, " +
                "label text NOT NULL UNIQUE, amount integer NOT NULL CHECK (amount >= 0), " +
                "payload jsonb NOT NULL DEFAULT '{}'::jsonb)");
        return t;
    }

    private void insert(Connection c, String t, String label, int amount) throws SQLException {
        assertEquals(1, update(c, "INSERT INTO " + t + " (label,amount) VALUES (?,?)", label, amount));
    }

    private long amount(Connection c, String t, String label) throws SQLException {
        return number(c, "SELECT amount FROM " + t + " WHERE label=?", label);
    }

    private void sqlState(String expected, AssertionsSql work) {
        SQLException ex = assertThrows(SQLException.class, work::run);
        assertEquals(expected, ex.getSQLState(), () -> "SQLState 不符: " + ex.getMessage());
    }

    @FunctionalInterface private interface AssertionsSql { void run() throws SQLException; }

    private record Node(int id, int port, String status, String role, long selects, String replication, String sync) {}

    private List<Node> nodes() throws SQLException {
        List<Node> list = new ArrayList<>();
        try (Connection c = simple(); Statement s = c.createStatement()) {
            s.setQueryTimeout(QUERY_TIMEOUT);
            try (ResultSet r = s.executeQuery("SHOW POOL_NODES")) {
                while (r.next()) list.add(new Node(r.getInt("node_id"), r.getInt("port"), r.getString("status"),
                        r.getString("role"), r.getLong("select_cnt"), r.getString("replication_state"),
                        r.getString("replication_sync_state")));
            }
        }
        return list;
    }

    @Test @Order(1) @DisplayName("01 - JDBC 连接、PostgreSQL 17、数据库和业务账号")
    void connectionAndVersion() throws SQLException {
        try (Connection c = connect()) {
            assertEquals(17, c.getMetaData().getDatabaseMajorVersion());
            assertEquals("ai", text(c, "SELECT current_database()"));
            assertEquals(username, text(c, "SELECT current_user"));
            assertEquals("UTF8", text(c, "SHOW server_encoding"));
            assertEquals(1, number(c, "SELECT 1"));
            System.out.println("PostgreSQL " + c.getMetaData().getDatabaseProductVersion());
        }
    }

    @Test @Order(2) @DisplayName("02 - 错误密码拒绝（不把网络故障当认证成功）")
    void invalidPassword() {
        SQLException ex = assertThrows(SQLException.class, () -> {
            try (Connection ignored = DriverManager.getConnection(url, credentials("invalid_" + UUID.randomUUID()))) {
                fail("错误密码竟然通过认证");
            }
        });
        String state = Objects.toString(ex.getSQLState(), "");
        String message = Objects.toString(ex.getMessage(), "").toLowerCase(Locale.ROOT);
        assertTrue(state.startsWith("28") || message.contains("password authentication failed") ||
                message.contains("authentication failed"), "预期认证错误，实际 SQLState=" + state + ": " + message);
    }

    @Test @Order(3) @DisplayName("03 - Pgpool 拓扑：1 主节点 + 1 至 4 个同步备节点")
    void topology() throws SQLException {
        List<Node> ns = nodes();
        ns.forEach(n -> System.out.println("[Pgpool] " + n));
        assertTrue(ns.size() >= 2 && ns.size() <= 5, "拓扑与部署脚本不符: " + ns);
        assertEquals(1, ns.stream().filter(n -> n.role.equals("primary")).count());
        for (Node n : ns) {
            assertEquals("up", n.status, "节点不可用: " + n);
            assertEquals(5433 + n.id, n.port);
            if (n.id == 0) assertEquals("primary", n.role);
            else {
                assertEquals("standby", n.role);
                assertEquals("streaming", n.replication, "备节点未在流复制: " + n);
                assertTrue(Set.of("sync", "quorum").contains(n.sync), "备节点未加入同步提交: " + n);
            }
        }
        try (Connection c = simple()) { assertEquals("remote_apply", text(c, "SHOW synchronous_commit")); }
    }

    @Test @Order(4) @DisplayName("04 - DDL、CRUD、RETURNING、中文及参数绑定")
    void crud() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c);
            long id = number(c, "INSERT INTO " + t + " (label,amount) VALUES (?,?) RETURNING id", "智能体长期记忆 'SQL'", 10);
            assertTrue(id > 0);
            assertEquals("智能体长期记忆 'SQL'", text(c, "SELECT label FROM " + t + " WHERE id=?", id));
            assertEquals(1, update(c, "UPDATE " + t + " SET amount=? WHERE id=?", 99, id));
            assertEquals(99, number(c, "SELECT amount FROM " + t + " WHERE id=?", id));
            assertEquals(1, update(c, "DELETE FROM " + t + " WHERE id=?", id));
            assertEquals(0, number(c, "SELECT count(*) FROM " + t));
            execute(c, "ALTER TABLE " + t + " ADD COLUMN note text");
            execute(c, "DROP TABLE " + t);
        }
    }

    @Test @Order(5) @DisplayName("05 - INSERT/UPDATE RETURNING 验证写请求进入主库 5433")
    void writeOnPrimary() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c);
            for (String sql : List.of("INSERT INTO " + t + " (label,amount) VALUES ('primary',1) RETURNING inet_server_port(),pg_is_in_recovery()",
                    "UPDATE " + t + " SET amount=2 WHERE label='primary' RETURNING inet_server_port(),pg_is_in_recovery()")) {
                try (PreparedStatement p = prepare(c, sql); ResultSet r = p.executeQuery()) {
                    assertTrue(r.next()); assertEquals(5433, r.getInt(1)); assertFalse(r.getBoolean(2)); assertFalse(r.next());
                }
            }
            assertEquals(2, amount(c, t, "primary"));
        }
    }

    @Test @Order(6) @DisplayName("06 - 事务提交及新连接立即读到提交结果")
    void commitAndReadAfterCommit() throws SQLException {
        String t;
        try (Connection c = connect()) {
            t = table(c); c.setAutoCommit(false);
            insert(c, t, "committed", 7);
            assertEquals(7, amount(c, t, "committed"));
            c.commit();
        }
        try (Connection c = connect()) { assertEquals(7, amount(c, t, "committed")); }
    }

    @Test @Order(7) @DisplayName("07 - 事务回滚：插入和更新均不生效")
    void rollback() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c); insert(c, t, "original", 10);
            c.setAutoCommit(false);
            update(c, "UPDATE " + t + " SET amount=999 WHERE label='original'");
            insert(c, t, "rolled-back", 20);
            c.rollback(); c.setAutoCommit(true);
            assertEquals(10, amount(c, t, "original"));
            assertEquals(1, number(c, "SELECT count(*) FROM " + t));
        }
    }

    @Test @Order(8) @DisplayName("08 - 同事务读写一致性（读→写→读，JDBC extended）")
    void extendedTransactionReadYourWrites() throws SQLException {
        try (Connection c = connectWithRetry(protocolUrl("extended", 0))) {
            String t = table(c); insert(c, t, "rw", 1);
            c.setAutoCommit(false);
            assertEquals(1, amount(c, t, "rw"));
            update(c, "UPDATE " + t + " SET amount=2 WHERE label=?", "rw");
            assertEquals(2, amount(c, t, "rw"));
            update(c, "UPDATE " + t + " SET amount=3 WHERE label=?", "rw");
            assertEquals(3, amount(c, t, "rw"));
            c.commit();
        }
    }

    @Test @Order(9) @DisplayName("09 - Savepoint 部分回滚")
    void savepoint() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c); c.setAutoCommit(false);
            insert(c, t, "kept", 1);
            Savepoint sp = c.setSavepoint("it_point");
            insert(c, t, "discarded", 2);
            c.rollback(sp); c.releaseSavepoint(sp); c.commit(); c.setAutoCommit(true);
            assertEquals(1, number(c, "SELECT count(*) FROM " + t));
            assertEquals(1, amount(c, t, "kept"));
        }
    }

    @Test @Order(10) @DisplayName("10 - 主键、唯一、CHECK、NOT NULL 约束和 SQLState")
    void constraints() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c); insert(c, t, "unique", 1);
            sqlState("23505", () -> insert(c, t, "unique", 2));
            sqlState("23505", () -> update(c, "INSERT INTO " + t + " (id,label,amount) VALUES (1,'pk',1)"));
            sqlState("23514", () -> update(c, "INSERT INTO " + t + " (label,amount) VALUES ('bad',-1)"));
            sqlState("23502", () -> update(c, "INSERT INTO " + t + " (label,amount) VALUES (NULL,1)"));
            assertEquals(1, number(c, "SELECT count(*) FROM " + t));
        }
    }

    @Test @Order(11) @DisplayName("11 - 外键及级联删除")
    void foreignKey() throws SQLException {
        try (Connection c = connect()) {
            String parent = table(c), child = objectName("child");
            execute(c, "CREATE TABLE " + child + " (id integer PRIMARY KEY, parent_id bigint NOT NULL REFERENCES " + parent + "(id) ON DELETE CASCADE)");
            insert(c, parent, "p", 1);
            long id = number(c, "SELECT id FROM " + parent + " WHERE label='p'");
            update(c, "INSERT INTO " + child + " VALUES (1,?)", id);
            sqlState("23503", () -> update(c, "INSERT INTO " + child + " VALUES (2,?)", id + 10000));
            update(c, "DELETE FROM " + parent + " WHERE id=?", id);
            assertEquals(0, number(c, "SELECT count(*) FROM " + child));
        }
    }

    @Test @Order(12) @DisplayName("12 - UPSERT（ON CONFLICT）")
    void upsert() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c);
            String sql = "INSERT INTO " + t + " (label,amount) VALUES (?,?) ON CONFLICT (label) DO UPDATE SET amount=EXCLUDED.amount";
            assertEquals(1, update(c, sql, "task", 10)); assertEquals(1, update(c, sql, "task", 20));
            assertEquals(1, number(c, "SELECT count(*) FROM " + t)); assertEquals(20, amount(c, t, "task"));
        }
    }

    @Test @Order(13) @DisplayName("13 - JDBC 批量写入")
    void batch() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c); c.setAutoCommit(false);
            try (PreparedStatement p = prepare(c, "INSERT INTO " + t + " (label,amount) VALUES (?,?)")) {
                for (int i = 1; i <= 32; i++) { p.setString(1, "batch-" + i); p.setInt(2, i); p.addBatch(); }
                int[] results = p.executeBatch(); assertEquals(32, results.length);
                for (int result : results) assertTrue(result == 1 || result == Statement.SUCCESS_NO_INFO);
            }
            c.commit(); c.setAutoCommit(true);
            assertEquals(32, number(c, "SELECT count(*) FROM " + t));
            assertEquals(528, number(c, "SELECT sum(amount) FROM " + t));
        }
    }

    @Test @Order(14) @DisplayName("14 - JSONB、GIN 索引、包含查询和局部更新")
    void jsonb() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c); execute(c, "CREATE INDEX ON " + t + " USING GIN (payload)");
            update(c, "INSERT INTO " + t + " (label,amount,payload) VALUES (?,?,CAST(? AS jsonb))", "json", 1, "{\"kind\":\"memory\",\"name\":\"长期记忆\",\"score\":7}");
            assertEquals("长期记忆", text(c, "SELECT payload->>'name' FROM " + t + " WHERE payload @> CAST(? AS jsonb)", "{\"kind\":\"memory\"}"));
            update(c, "UPDATE " + t + " SET payload=jsonb_set(payload,'{score}', '9'::jsonb) WHERE label='json'");
            assertEquals(9, number(c, "SELECT (payload->>'score')::integer FROM " + t));
        }
    }

    @Test @Order(15) @DisplayName("15 - UUID、NUMERIC、TIMESTAMPTZ、BYTEA、ARRAY、NULL")
    void dataTypes() throws SQLException {
        try (Connection c = connect()) {
            String t = objectName("types");
            execute(c, "CREATE TABLE " + t + " (id uuid PRIMARY KEY, money numeric(20,4), ts timestamptz, bytes bytea, tags text[], note text)");
            UUID id = UUID.randomUUID(); BigDecimal money = new BigDecimal("123456789.1250");
            OffsetDateTime time = OffsetDateTime.parse("2026-01-02T03:04:05+08:00"); byte[] bytes = {0,1,2,-1};
            Array tags = c.createArrayOf("text", new String[]{"中文", "agent"});
            try (PreparedStatement p = prepare(c, "INSERT INTO " + t + " VALUES (?,?,?,?,?,?)")) {
                p.setObject(1,id); p.setBigDecimal(2,money); p.setObject(3,time); p.setBytes(4,bytes); p.setArray(5,tags); p.setNull(6,Types.VARCHAR);
                assertEquals(1,p.executeUpdate());
            } finally { tags.free(); }
            try (PreparedStatement p = prepare(c, "SELECT * FROM " + t + " WHERE id=?", id); ResultSet r = p.executeQuery()) {
                assertTrue(r.next()); assertEquals(id,r.getObject("id", UUID.class)); assertEquals(money,r.getBigDecimal("money"));
                assertEquals(time.toInstant(),r.getObject("ts",OffsetDateTime.class).toInstant()); assertArrayEquals(bytes,r.getBytes("bytes"));
                Array result = r.getArray("tags"); try { assertArrayEquals(new String[]{"中文","agent"}, (Object[]) result.getArray()); } finally { result.free(); }
                assertNull(r.getString("note")); assertTrue(r.wasNull()); assertFalse(r.next());
            }
        }
    }

    @Test @Order(16) @DisplayName("16 - JOIN、聚合、CTE 和窗口函数")
    void advancedQueries() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c), other = table(c);
            insert(c,t,"a",10); insert(c,t,"b",20); insert(c,t,"c",30); insert(c,other,"b",7);
            assertEquals(27,number(c,"SELECT a.amount+b.amount FROM " + t + " a JOIN " + other + " b ON a.label=b.label"));
            assertEquals(60,number(c,"WITH totals AS (SELECT sum(amount) AS s FROM " + t + ") SELECT s FROM totals"));
            assertEquals("c",text(c,"SELECT label FROM (SELECT label,row_number() OVER (ORDER BY amount DESC) rn FROM " + t + ") x WHERE rn=1"));
        }
    }

    @Test @Order(17) @DisplayName("17 - B-tree 索引、视图、EXPLAIN（不强制小表使用索引）")
    void indexAndView() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c), v = objectName("v"); insert(c,t,"indexed",5);
            execute(c,"CREATE INDEX ON " + t + " (amount)");
            execute(c,"CREATE VIEW " + v + " AS SELECT label,amount FROM " + t + " WHERE amount>0");
            assertEquals(5,number(c,"SELECT amount FROM " + v + " WHERE label='indexed'"));
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("EXPLAIN SELECT label FROM " + t + " WHERE amount=5")) { assertTrue(r.next()); }
        }
    }

    @Test @Order(18) @DisplayName("18 - PostgreSQL 内置全文检索（simple 字典）")
    void fullText() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c); insert(c,t,"agent memory",1); insert(c,t,"task scheduler",2);
            execute(c,"CREATE INDEX ON " + t + " USING GIN (to_tsvector('simple',label))");
            assertEquals("agent memory",text(c,"SELECT label FROM " + t + " WHERE to_tsvector('simple',label) @@ plainto_tsquery('simple',?)","memory"));
        }
    }

    @Test @Order(19) @DisplayName("19 - READ COMMITTED：其他连接看不到未提交写入")
    void readCommitted() throws SQLException {
        try (Connection writer = connect(); Connection reader = connect()) {
            String t = table(writer); insert(writer,t,"isolation",1);
            writer.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED); writer.setAutoCommit(false);
            update(writer,"UPDATE " + t + " SET amount=2 WHERE label='isolation'");
            assertEquals(1,amount(reader,t,"isolation"));
            writer.commit(); assertEquals(2,amount(reader,t,"isolation"));
        }
    }

    @Test @Order(20) @DisplayName("20 - 只读事务禁止写操作")
    void readOnlyTransaction() throws SQLException {
        try (Connection c = connect()) {
            String t = table(c); insert(c,t,"readonly",1); c.setAutoCommit(false);
            execute(c,"SET TRANSACTION READ ONLY");
            assertEquals(1,amount(c,t,"readonly"));
            sqlState("25006", () -> update(c,"UPDATE " + t + " SET amount=2 WHERE label='readonly'"));
            c.rollback(); c.setAutoCommit(true); assertEquals(1,amount(c,t,"readonly"));
        }
    }

    @Test @Order(21) @DisplayName("21 - 行锁和 lock_timeout（仅测试表）")
    void rowLock() throws SQLException {
        try (Connection a = connect(); Connection b = connect()) {
            String t = table(a); insert(a,t,"locked",1);
            a.setAutoCommit(false); b.setAutoCommit(false);
            try {
                update(a,"UPDATE " + t + " SET amount=2 WHERE label='locked'");
                execute(b,"SET LOCAL lock_timeout='1200ms'");
                sqlState("55P03", () -> update(b,"UPDATE " + t + " SET amount=3 WHERE label='locked'"));
                b.rollback(); a.commit();
            } finally { if (!a.getAutoCommit()) a.rollback(); if (!b.getAutoCommit()) b.rollback(); }
            b.setAutoCommit(true); assertEquals(2,amount(b,t,"locked"));
        }
    }

    @Test @Order(22) @DisplayName("22 - 2 路并发更新：无丢失更新")
    void concurrentUpdates() throws Exception {
        String t;
        try (Connection c = connect()) { t=table(c); insert(c,t,"counter",0); }
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i=0;i<2;i++) futures.add(workers.submit(() -> {
                try (Connection c=connect()) {
                    assertTrue(start.await(10,TimeUnit.SECONDS));
                    for(int j=0;j<12;j++) assertEquals(1,update(c,"UPDATE " + t + " SET amount=amount+1 WHERE label='counter'"));
                }
                return null;
            }));
            start.countDown(); for(Future<Void> f:futures) f.get(45,TimeUnit.SECONDS);
        } finally { start.countDown(); workers.shutdownNow(); assertTrue(workers.awaitTermination(25,TimeUnit.SECONDS),"并发线程未结束"); }
        try (Connection c=connect()) { assertEquals(24,amount(c,t,"counter")); }
    }

    @Test @Order(23) @DisplayName("23 - Extended 协议及服务端 PreparedStatement 反复复用")
    void namedPreparedStatement() throws SQLException {
        try (Connection c=connectWithRetry(protocolUrl("extended",3))) {
            String t=table(c); insert(c,t,"prepared",11);
            try (PreparedStatement p=prepare(c,"SELECT amount FROM " + t + " WHERE label=?","prepared")) {
                for(int i=0;i<10;i++) try(ResultSet r=p.executeQuery()) { assertTrue(r.next()); assertEquals(11,r.getInt(1)); assertFalse(r.next()); }
                update(c,"UPDATE " + t + " SET amount=12 WHERE label='prepared'");
                try(ResultSet r=p.executeQuery()) { assertTrue(r.next()); assertEquals(12,r.getInt(1)); }
            }
        }
    }

    @Test @Order(24) @DisplayName("24 - Pgpool 读分离与每个备节点 SELECT 计数变化")
    void readDistribution() throws SQLException {
        String t;
        try(Connection c=connect()) { t=table(c); insert(c,t,"routing",42); }
        List<Node> before=nodes();
        List<Node> readers=before.stream().filter(n -> n.role.equals("standby")).toList();
        assertFalse(readers.isEmpty(),"没有备节点");
        for(Node n:readers) assertEquals("up",n.status,"备节点不可用: " + n);
        // Low-rate, small result sets. Statement-level balancing is enabled by deployment script.
        try(Connection c=simple(); Statement s=c.createStatement()) {
            s.setQueryTimeout(QUERY_TIMEOUT);
            for(int i=0;i<80;i++) try(ResultSet r=s.executeQuery("SELECT amount FROM " + t + " WHERE label='routing'")) {
                assertTrue(r.next()); assertEquals(42,r.getInt(1)); assertFalse(r.next());
            }
        }
        Map<Integer,Node> after=new HashMap<>(); for(Node n:nodes()) after.put(n.id,n);
        assertEquals(before.size(),after.size(),"测试期间拓扑变化，请重新执行");
        for(Node old:readers) {
            Node now=after.get(old.id); assertNotNull(now,"节点消失"); assertEquals("up",now.status);
            long delta=now.selects-old.selects;
            System.out.println("[Pgpool] standby " + old.id + " SELECT delta=" + delta);
            assertTrue(delta>0,"备节点未观察到 SELECT 增量: " + now + "（请检查负载均衡、复制延迟或计数重置）");
        }
    }

    @Test @Order(25) @DisplayName("25 - HikariCP + Spring JdbcTemplate + Spring 事务提交/回滚")
    void springJdbcAndHikari() throws SQLException {
        // Isolated pool, max 2 connections; does not start the project's normal DataSource or other middleware.
        HikariConfig cfg=new HikariConfig(); cfg.setJdbcUrl(url); cfg.setUsername(username); cfg.setPassword(password);
        cfg.setMaximumPoolSize(2); cfg.setMinimumIdle(0); cfg.setConnectionTimeout(30000); cfg.setValidationTimeout(10000); cfg.setInitializationFailTimeout(30000);
        cfg.setDataSourceProperties(credentials(password)); cfg.setPoolName("ai-it-pg-pool");
        try(HikariDataSource ds=new HikariDataSource(cfg)) {
            String t; try(Connection c=ds.getConnection()) { t=table(c); }
            JdbcTemplate jdbc=new JdbcTemplate(ds); jdbc.setQueryTimeout(QUERY_TIMEOUT);
            TransactionTemplate tx=new TransactionTemplate(new DataSourceTransactionManager(ds)); tx.setTimeout(20);
            tx.executeWithoutResult(status -> { assertEquals(1,jdbc.update("INSERT INTO " + t + " (label,amount) VALUES (?,?)","spring",4)); });
            tx.executeWithoutResult(status -> { jdbc.update("UPDATE " + t + " SET amount=99 WHERE label='spring'"); status.setRollbackOnly(); });
            assertEquals(Integer.valueOf(4),jdbc.queryForObject("SELECT amount FROM " + t + " WHERE label=?",Integer.class,"spring"));
            assertTrue(ds.getHikariPoolMXBean().getTotalConnections()<=2);
        }
    }

    @Test @Order(26) @DisplayName("26 - 客户端重连后数据仍可读取（不重启数据库）")
    void reconnect() throws SQLException {
        String t;
        try(Connection c=connect()) { t=table(c); insert(c,t,"reconnect",88); }
        try(Connection c=connect()) { assertEquals(88,amount(c,t,"reconnect")); }
    }
}
