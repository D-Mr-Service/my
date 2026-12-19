package com.exchange.dmr.cn;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.entity.ContentType;
import org.apache.http.nio.entity.NStringEntity;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.elasticsearch.ElasticsearchClientAutoConfiguration;
import org.springframework.boot.autoconfigure.elasticsearch.ElasticsearchProperties;
import org.springframework.boot.autoconfigure.elasticsearch.ElasticsearchRestClientAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Elasticsearch 8.x / Spring Boot 3.4.5 / Java 21 integration tests against a real server. */
@SpringBootTest(classes = ElasticsearchIntegrationTest.EsOnlyConfig.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(120)
class ElasticsearchIntegrationTest {
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({ElasticsearchRestClientAutoConfiguration.class,
            ElasticsearchClientAutoConfiguration.class})
    static class EsOnlyConfig {}

    @Autowired ElasticsearchClient client;
    @Autowired RestClient rest;
    @Autowired ElasticsearchProperties properties;

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Set<String> ownedIndices = new LinkedHashSet<>();
    private record Result(int status, JsonNode body) {}

    private Result request(String method, String path, String body, boolean ndjson) throws IOException {
        String[] parts = path.split("\\?", 2);
        Request req = new Request(method, parts[0]);
        if (parts.length == 2) {
            for (String p : parts[1].split("&")) {
                String[] kv = p.split("=", 2);
                req.addParameter(kv[0], kv.length == 2 ? kv[1] : "");
            }
        }
        if (body != null) {
            req.setEntity(new NStringEntity(body, ContentType.create(
                    ndjson ? "application/x-ndjson" : "application/json", StandardCharsets.UTF_8)));
        }
        Response res;
        try {
            res = rest.performRequest(req);
        } catch (ResponseException e) {
            res = e.getResponse();
        }
        JsonNode data = JSON.createObjectNode();
        if (res.getEntity() != null) {
            try (var stream = res.getEntity().getContent()) {
                JsonNode parsed = JSON.readTree(stream);
                if (parsed != null) data = parsed;
            }
        }
        return new Result(res.getStatusLine().getStatusCode(), data);
    }

    private JsonNode ok(String method, String path, String body) throws IOException {
        Result r = request(method, path, body, false);
        assertTrue(r.status >= 200 && r.status < 300,
                () -> method + " " + path + " HTTP " + r.status + ": " + r.body);
        return r.body;
    }

    private static void status(int expected, Result actual) {
        assertEquals(expected, actual.status, () -> "Response: " + actual.body);
    }

    private static void ack(JsonNode body) { assertTrue(body.path("acknowledged").asBoolean(), body::toString); }
    private static int count(JsonNode body) { return body.path("hits").path("total").path("value").asInt(-1); }
    private static JsonNode hits(JsonNode body) { return body.path("hits").path("hits"); }
    private static Set<String> ids(JsonNode body) {
        Set<String> values = new HashSet<>();
        hits(body).forEach(hit -> values.add(hit.path("_id").asText()));
        return values;
    }

    private String index() throws IOException {
        String name = "ai-it-" + UUID.randomUUID().toString().replace("-", "");
        // Record before PUT so an ambiguous network timeout can still be cleaned up.
        ownedIndices.add(name);
        ack(ok("PUT", "/" + name, """
                {"settings":{"number_of_shards":1,"number_of_replicas":0},
                 "mappings":{"properties":{
                   "title":{"type":"text","analyzer":"cjk"},
                   "category":{"type":"keyword"},"score":{"type":"integer"},
                   "created_at":{"type":"date"},
                   "embedding":{"type":"dense_vector","dims":3,"index":true,"similarity":"cosine"}
                 }}}
                """));
        return name;
    }

    private String doc(String title, String category, int score, List<Double> vector) throws IOException {
        return JSON.writeValueAsString(Map.of("title", title, "category", category, "score", score,
                "created_at", "2025-01-01T00:00:00Z", "embedding", vector));
    }

    private String fixture() throws IOException {
        String idx = index();
        String body = "{\"index\":{\"_id\":\"1\"}}\n"
                + doc("智能体长期记忆", "memory", 10, List.of(1.0, 0.0, 0.0)) + "\n"
                + "{\"index\":{\"_id\":\"2\"}}\n"
                + doc("任务调度", "task", 20, List.of(0.0, 1.0, 0.0)) + "\n"
                + "{\"index\":{\"_id\":\"3\"}}\n"
                + doc("智能体知识检索", "memory", 30, List.of(0.9, 0.1, 0.0)) + "\n";
        Result r = request("POST", "/" + idx + "/_bulk?refresh=wait_for", body, true);
        status(200, r);
        assertFalse(r.body.path("errors").asBoolean(true), r.body::toString);
        assertEquals(3, r.body.path("items").size());
        return idx;
    }

    private JsonNode search(String idx, String body) throws IOException {
        return ok("POST", "/" + idx + "/_search", body);
    }

    @AfterEach
    void cleanup() throws IOException {
        List<String> failures = new ArrayList<>();
        for (String name : ownedIndices) {
            assertTrue(name.matches("ai-it-[0-9a-f]{32}"), "Refusing unsafe cleanup");
            try {
                Result r = request("DELETE", "/" + name, null, false);
                if (r.status != 404 && (r.status != 200 || !r.body.path("acknowledged").asBoolean())) {
                    failures.add(name + " HTTP " + r.status);
                }
            } catch (IOException e) {
                failures.add(name + ": " + e.getClass().getSimpleName());
            }
        }
        ownedIndices.clear();
        assertTrue(failures.isEmpty(), () -> "Cleanup failed; inspect only these temporary indices: " + failures);
    }

    @Test @DisplayName("01 - 官方 Java 客户端连接、产品及版本")
    void connection() throws IOException {
        assertTrue(client.ping().value());
        var info = client.info();
        assertTrue(info.version().number().startsWith("8."), info.version().number());
        assertFalse(info.clusterName().isBlank());
        System.out.println("Elasticsearch " + info.version().number() + " / " + info.clusterName());
    }

    @Test @DisplayName("02 - 账号认证和匿名访问拒绝")
    void authentication() throws Exception {
        JsonNode user = ok("GET", "/_security/_authenticate", null);
        assertEquals(properties.getUsername(), user.path("username").asText());
        assertTrue(user.path("enabled").asBoolean());
        assertTrue(user.path("roles").toString().contains("\"ai-es-application\""));
        URI base = URI.create(properties.getUris().getFirst());
        // No Authorization header, no redirects, no credentials in logs.
        assertEquals("http", base.getScheme(), "This test targets the HTTP deployment");
        try (HttpClient anonymous = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            var response = anonymous.send(HttpRequest.newBuilder(base.resolve("/"))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(401, response.statusCode());
        }
    }

    @Test @DisplayName("03 - 单节点集群健康")
    void health() throws IOException {
        JsonNode h = ok("GET", "/_cluster/health", null);
        assertTrue(Set.of("green", "yellow").contains(h.path("status").asText()), h::toString);
        assertEquals(1, h.path("number_of_nodes").asInt());
        assertFalse(h.path("timed_out").asBoolean());
    }

    @Test @DisplayName("04 - 索引创建、映射和分片配置")
    void mapping() throws IOException {
        String idx = index();
        JsonNode fields = ok("GET", "/" + idx + "/_mapping", null).path(idx)
                .path("mappings").path("properties");
        assertEquals("cjk", fields.path("title").path("analyzer").asText());
        assertEquals("dense_vector", fields.path("embedding").path("type").asText());
        assertEquals(3, fields.path("embedding").path("dims").asInt());
        JsonNode settings = ok("GET", "/" + idx + "/_settings", null).path(idx).path("settings").path("index");
        assertEquals("1", settings.path("number_of_shards").asText());
        assertEquals("0", settings.path("number_of_replicas").asText());
    }

    @Test @DisplayName("05 - 官方 Java 客户端文档 CRUD")
    void typedCrud() throws IOException {
        String idx = index();
        var payload = Map.of("title", "中文测试", "category", "memory", "score", 1);
        var created = client.index(i -> i.index(idx).id("1").document(payload));
        assertEquals("1", created.id());
        var found = client.get(g -> g.index(idx).id("1"), Map.class);
        assertTrue(found.found());
        assertNotNull(found.source());
        assertEquals("中文测试", found.source().get("title"));
        client.update(u -> u.index(idx).id("1").doc(Map.of("score", 9)), Map.class);
        var updated = client.get(g -> g.index(idx).id("1"), Map.class);
        assertEquals(9, ((Number) Objects.requireNonNull(updated.source()).get("score")).intValue());
        client.delete(d -> d.index(idx).id("1"));
        assertFalse(client.get(g -> g.index(idx).id("1"), Map.class).found());
    }

    @Test @DisplayName("06 - Bulk 批量写入和 MGET")
    void bulkAndMultiGet() throws IOException {
        String idx = fixture();
        JsonNode docs = ok("POST", "/" + idx + "/_mget", "{\"ids\":[\"1\",\"2\",\"missing\"]}").path("docs");
        assertEquals(3, docs.size());
        assertTrue(docs.get(0).path("found").asBoolean());
        assertTrue(docs.get(1).path("found").asBoolean());
        assertFalse(docs.get(2).path("found").asBoolean());
    }

    @Test @DisplayName("07 - 中文 CJK 全文检索")
    void cjk() throws IOException {
        String idx = fixture();
        JsonNode r = search(idx, "{\"query\":{\"match_phrase\":{\"title\":\"智能体\"}}}");
        assertEquals(2, count(r));
        assertEquals(Set.of("1", "3"), ids(r));
    }

    @Test @DisplayName("08 - 精确匹配、范围过滤、布尔查询")
    void filters() throws IOException {
        String idx = fixture();
        JsonNode r = search(idx, """
                {"query":{"bool":{"filter":[{"term":{"category":"memory"}},
                 {"range":{"score":{"gte":20}}}]}}}
                """);
        assertEquals(1, count(r));
        assertEquals(Set.of("3"), ids(r));
    }

    @Test @DisplayName("09 - 排序和分页")
    void pagination() throws IOException {
        String idx = fixture();
        JsonNode r = search(idx, "{\"from\":1,\"size\":1,\"sort\":[{\"score\":\"desc\"}],\"query\":{\"match_all\":{}}}");
        assertEquals(3, count(r));
        assertEquals(1, hits(r).size());
        assertEquals("2", hits(r).get(0).path("_id").asText());
    }

    @Test @DisplayName("10 - 聚合分析：分组、平均值")
    void aggregation() throws IOException {
        String idx = fixture();
        JsonNode a = search(idx, """
                {"size":0,"aggs":{"groups":{"terms":{"field":"category"}},"avg_score":{"avg":{"field":"score"}}}}
                """).path("aggregations");
        Map<String, Integer> groups = new HashMap<>();
        a.path("groups").path("buckets").forEach(b -> groups.put(b.path("key").asText(), b.path("doc_count").asInt()));
        assertEquals(Map.of("memory", 2, "task", 1), groups);
        assertEquals(20.0, a.path("avg_score").path("value").asDouble(), 0.001);
    }

    @Test @DisplayName("11 - dense_vector / kNN 向量检索")
    void knn() throws IOException {
        String idx = fixture();
        JsonNode r = search(idx, """
                {"size":2,"knn":{"field":"embedding","query_vector":[1,0,0],"k":2,"num_candidates":10}}
                """);
        assertEquals(2, hits(r).size());
        assertEquals("1", hits(r).get(0).path("_id").asText());
        assertEquals("3", hits(r).get(1).path("_id").asText());
    }

    @Test @DisplayName("12 - 向量检索与业务条件过滤")
    void filteredKnn() throws IOException {
        String idx = fixture();
        JsonNode r = search(idx, """
                {"size":1,"knn":{"field":"embedding","query_vector":[1,0,0],"k":1,"num_candidates":10,
                  "filter":{"term":{"category":"task"}}}}
                """);
        assertEquals(1, hits(r).size());
        assertEquals("2", hits(r).get(0).path("_id").asText());
    }

    @Test @DisplayName("13 - 乐观并发控制：旧版本写入应返回409")
    void optimisticConcurrency() throws IOException {
        String idx = fixture();
        JsonNode old = ok("GET", "/" + idx + "/_doc/1", null);
        assertTrue(old.has("_seq_no") && old.has("_primary_term"));
        String path = "/" + idx + "/_update/1?if_seq_no=" + old.path("_seq_no").asLong()
                + "&if_primary_term=" + old.path("_primary_term").asLong();
        String body = "{\"doc\":{\"score\":11}}";
        assertEquals("updated", ok("POST", path, body).path("result").asText());
        status(409, request("POST", path, "{\"doc\":{\"score\":99}}", false));
        assertEquals(11, ok("GET", "/" + idx + "/_doc/1", null).path("_source").path("score").asInt());
    }

    @Test @DisplayName("14 - 按条件更新和删除（只作用于临时索引）")
    void updateDeleteByQuery() throws IOException {
        String idx = fixture();
        JsonNode u = ok("POST", "/" + idx + "/_update_by_query?refresh=true", """
                {"query":{"term":{"category":"memory"}},"script":{"source":"ctx._source.score += params.delta","params":{"delta":5}}}
                """);
        assertEquals(2, u.path("updated").asInt(-1));
        assertEquals(0, u.path("failures").size());
        assertEquals(15, ok("GET", "/" + idx + "/_doc/1", null).path("_source").path("score").asInt());
        JsonNode d = ok("POST", "/" + idx + "/_delete_by_query?refresh=true", "{\"query\":{\"term\":{\"category\":\"task\"}}}");
        assertEquals(1, d.path("deleted").asInt(-1));
        assertEquals(0, d.path("failures").size());
        assertEquals(2, ok("GET", "/" + idx + "/_count", null).path("count").asInt(-1));
    }

    @Test @DisplayName("15 - 索引刷新、Flush 与统计信息")
    void refreshFlushStats() throws IOException {
        String idx = fixture();
        JsonNode refresh = ok("POST", "/" + idx + "/_refresh", null);
        assertEquals(0, refresh.path("_shards").path("failed").asInt(-1));
        JsonNode flush = ok("POST", "/" + idx + "/_flush", null);
        assertEquals(0, flush.path("_shards").path("failed").asInt(-1));
        JsonNode stats = ok("GET", "/" + idx + "/_stats/docs,store", null);
        assertEquals(3, stats.path("_all").path("primaries").path("docs").path("count").asInt(-1));
        assertTrue(stats.path("_all").path("primaries").path("store").path("size_in_bytes").asLong() > 0);
    }

    @Test @DisplayName("16 - 业务账号无安全管理权限")
    void permissions() throws IOException {
        // Read-only security endpoint: no attempt to change users or write outside ai-*.
        status(403, request("GET", "/_security/user", null, false));
        JsonNode privileges = ok("POST", "/_security/user/_has_privileges", """
                {"index":[{"names":["ai-it-permission-check"],"privileges":["read","write"]},
                          {"names":["outside-ai-it-permission-check"],"privileges":["read","write"]}]}
                """);
        JsonNode allowed = privileges.path("index").path("ai-it-permission-check");
        JsonNode denied = privileges.path("index").path("outside-ai-it-permission-check");
        assertTrue(allowed.path("read").asBoolean() && allowed.path("write").asBoolean());
        assertTrue(denied.path("read").isBoolean() && denied.path("write").isBoolean());
        assertFalse(denied.path("read").asBoolean() || denied.path("write").asBoolean());
    }

    @Test @DisplayName("17 - 删除索引与404验证")
    void deleteIndex() throws IOException {
        String idx = fixture();
        ack(ok("DELETE", "/" + idx, null));
        status(404, request("GET", "/" + idx + "/_mapping", null, false));
        ownedIndices.remove(idx);
    }
}
