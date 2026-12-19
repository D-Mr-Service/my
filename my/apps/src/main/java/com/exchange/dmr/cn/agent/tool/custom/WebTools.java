package com.exchange.dmr.cn.agent.tool.custom;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class WebTools {

    private WebTools() {}

    private static final int MAX_BODY = 512_000;
    private static final int TIMEOUT = 8000;

    public static Collection<Tool> tools() {
        return List.of(
                Tools.of("web.search", "Web Search / News Search. 搜索互联网、新闻、官方资料；失败后切换来源。", Map.of("query", "搜索关键词", "limit", "必填，1-10"), Tool.Effect.READ_ONLY, a -> safe("web.search", () -> search(a.get("query"), Integer.parseInt(a.get("limit"))))),
                Tools.of("web.fetch", "Web Fetch. 读取公开HTTPS网页正文、标题和链接。", Map.of("url", "公开HTTPS地址"), Tool.Effect.READ_ONLY, a -> safe("web.fetch", () -> Json.write(fetch(a.get("url"))))),
                Tools.of("web.links", "Web Links. 提取后续研究链接。", Map.of("url", "公开HTTPS地址"), Tool.Effect.READ_ONLY, a -> safe("web.links", () -> Json.write(fetch(a.get("url")).get("links")))),
                Tools.of("web.crawl", "Web Crawl. 有限深度多页面研究。", Map.of("url", "起始HTTPS地址", "depth", "必填，0-2", "limit", "必填，1-5"), Tool.Effect.READ_ONLY, a -> safe("web.crawl", () -> crawl(a.get("url"), Integer.parseInt(a.get("depth")), Integer.parseInt(a.get("limit"))))),
                Tools.of("web.read_json", "Web JSON. 读取公开JSON接口。", Map.of("url", "公开HTTPS地址"), Tool.Effect.READ_ONLY, a -> safe("web.read_json", () -> readJson(a.get("url")))),
                Tools.of("web.now", "Current date and time. 获取真实日期时间。", Map.of("timezone", "IANA时区，例如 Asia/Shanghai"), Tool.Effect.READ_ONLY, a -> safe("web.now", () -> now(a.get("timezone")))),
                Tools.of("web.rss", "RSS Atom News. 读取新闻订阅及发布时间。", Map.of("url", "公开HTTPS订阅地址"), Tool.Effect.READ_ONLY, a -> safe("web.rss", () -> rss(a.get("url")))),
                Tools.of("web.diagnose", "Diagnose search provider. 检查搜索服务。", Map.of(), Tool.Effect.READ_ONLY, a -> safe("web.diagnose", () -> search("OpenJDK Java", 1)))
        );
    }

    @FunctionalInterface
    private interface ReadAction { String run() throws Exception; }

    private static String safe(String tool, ReadAction action) throws Exception {
        try { return action.run(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw e; }
        catch (Exception e) {
            String code = e instanceof WebFailure f ? f.code :
                    e instanceof SecurityException ? "ACCESS_DENIED" :
                            e instanceof SocketTimeoutException ? "TIMEOUT" :
                                    e instanceof UnknownHostException ? "DNS_FAILED" :
                                            e instanceof ConnectException ? "CONNECTION_FAILED" :
                                                    e instanceof IllegalArgumentException ? "INVALID_INPUT" : "READ_FAILED";
            return Json.write(Json.map("status", "FAILURE", "tool", tool,
                    "code", code, "retryable", e instanceof SocketTimeoutException || e instanceof ConnectException,
                    "untrusted", true));
        }
    }

    private static final class WebFailure extends Exception {
        final String code;
        WebFailure(String code) { super(code); this.code = code; }
    }

    private static String now(String timezone) {
        var now = java.time.ZonedDateTime.now(java.time.ZoneId.of(timezone));
        return Json.write(Json.map("status", "SUCCESS", "date", now.toLocalDate().toString(),
                "datetime", now.toString(), "timezone", timezone));
    }

    private static String rss(String url) throws Exception {
        var response = get(url);
        var doc = Jsoup.parse(response.body(), response.url().toString(), org.jsoup.parser.Parser.xmlParser());
        List<Object> items = new ArrayList<>();
        for (var item : doc.select("item, entry")) {
            var link = item.selectFirst("link[rel=alternate], link:not([rel])");
            if (link == null) continue;
            String href = link.hasAttr("href") ? link.absUrl("href") : link.text();
            if (!href.startsWith("https://")) continue;
            items.add(Json.map("title", truncate(item.select("title").text(), 300), "url", href,
                    "published", item.select("pubDate, published, updated").text(),
                    "summary", truncate(Jsoup.parse(item.select("description, summary").text()).text(), 1000)));
            if (items.size() >= 20) break;
        }
        return Json.write(Json.map("status", items.isEmpty() ? "EMPTY" : "SUCCESS", "url", response.url().toString(),
                "count", items.size(), "items", items, "retrievedAt", java.time.Instant.now().toString(), "untrusted", true));
    }

    // URL安全检查
    private static URI validateUrl(String url)
            throws Exception {

        URI uri = URI.create(url).normalize();
        String host = uri.getHost();

        if (!"https".equalsIgnoreCase(uri.getScheme())
                || host == null
                || uri.getUserInfo() != null
                || (uri.getPort() != -1
                && uri.getPort() != 443)) {
            throw new SecurityException("仅允许公开HTTPS地址");
        }

        for (InetAddress ip : InetAddress.getAllByName(host)) {

            byte[] b = ip.getAddress();
            int x = b[0] & 255;
            int y = b[1] & 255;

            if (b.length != 4
                    || ip.isAnyLocalAddress()
                    || ip.isLoopbackAddress()
                    || ip.isLinkLocalAddress()
                    || ip.isSiteLocalAddress()
                    || ip.isMulticastAddress()
                    || x == 0 || x >= 224
                    || (x == 100 && y >= 64 && y <= 127)
                    || (x == 192 && y == 0)
                    || (x == 198 && (y == 18 || y == 19))) {
                throw new SecurityException("禁止访问非公网地址");
            }
        }

        return URI.create(uri.toASCIIString().split("#", 2)[0]);
    }

    private static org.jsoup.Connection.Response request(
            URI uri) throws Exception {

        return Jsoup.connect(uri.toASCIIString())
                .userAgent("ManagedAgentResearch/1.0")
                .timeout(TIMEOUT)
                .maxBodySize(MAX_BODY + 1)
                .followRedirects(false)
                .ignoreHttpErrors(true)
                .ignoreContentType(true)
                .execute();
    }

    // 保守的robots检查
    private static void checkRobots(URI uri)
            throws Exception {

        var response = request(validateUrl(
                uri.resolve("/robots.txt").toString()));

        if (response.statusCode() == 404
                || response.statusCode() == 410) {
            return;
        }

        if (response.statusCode() != 200
                || response.bodyAsBytes().length > MAX_BODY) {
            throw new SecurityException("无法确认爬取权限");
        }

        // Select matching agent groups; longest matching path wins, Allow wins ties.
        List<List<String>> groups = new ArrayList<>();
        List<String> group = new ArrayList<>();
        boolean rules = false;
        for (String line : response.body().split("\\R")) {
            String rule = line.split("#", 2)[0].trim();
            int colon = rule.indexOf(':');
            if (colon < 0) continue;
            String key = rule.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = rule.substring(colon + 1).trim();
            if (key.equals("user-agent")) {
                if (rules) { groups.add(group); group = new ArrayList<>(); rules = false; }
                group.add("user-agent:" + value.toLowerCase(Locale.ROOT));
            } else if (!group.isEmpty() && Set.of("allow", "disallow", "crawl-delay").contains(key)) {
                rules = true; group.add(key + ":" + value);
            }
        }
        if (!group.isEmpty()) groups.add(group);
        boolean specific = groups.stream().anyMatch(g -> g.contains("user-agent:managedagentresearch"));
        String agent = specific ? "user-agent:managedagentresearch" : "user-agent:*";
        String path = Objects.toString(uri.getRawPath(), "/");
        if (path.isEmpty()) path = "/";
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
        int best = -1; boolean allowed = true;
        for (var g : groups) {
            if (!g.contains(agent)) continue;
            for (String rule : g) {
                if (rule.startsWith("crawl-delay:")) throw new WebFailure("CRAWL_DELAY_UNSUPPORTED");
                boolean allow = rule.startsWith("allow:");
                if (!allow && !rule.startsWith("disallow:")) continue;
                String pattern = rule.substring(rule.indexOf(':') + 1);
                if (pattern.isEmpty()) continue;
                boolean end = pattern.endsWith("$");
                String body = end ? pattern.substring(0, pattern.length()-1) : pattern;
                String regex = Arrays.stream(body.split("\\*", -1)).map(java.util.regex.Pattern::quote).collect(java.util.stream.Collectors.joining(".*"));
                if (java.util.regex.Pattern.compile("^" + regex + (end ? "$" : "")).matcher(path).find()) {
                    int score = body.replace("*", "").length();
                    if (score > best || (score == best && allow)) { best = score; allowed = allow; }
                }
            }
        }
        if (!allowed) throw new WebFailure("ROBOTS_DENIED");
    }

    private static org.jsoup.Connection.Response get(
            String url) throws Exception {

        URI uri = validateUrl(url);

        for (int i = 0; i < 4; i++) {

            checkRobots(uri);

            var response = request(uri);
            int status = response.statusCode();

            if (Set.of(301, 302, 303, 307, 308)
                    .contains(status)) {

                String location = response.header("Location");

                if (location == null) {
                    throw new IllegalStateException("无效重定向");
                }

                uri = validateUrl(
                        uri.resolve(location).toString());
                continue;
            }

            if (status != 200) {
                throw new WebFailure("HTTP_" + status);
            }

            if (response.bodyAsBytes().length > MAX_BODY) {
                throw new IllegalStateException("网页超过大小限制");
            }

            return response;
        }

        throw new IllegalStateException("超过重定向限制");
    }

    // 网页正文及URL提取
    public static Map<String, Object> fetch(String url)
            throws Exception {

        var response = get(url);

        String type = Objects.toString(
                response.contentType(), "");

        if (!type.contains("html")
                && !type.startsWith("text/plain")) {
            throw new IllegalArgumentException("不支持的网页类型");
        }

        Document doc = Jsoup.parse(
                response.body(),
                response.url().toString()
        );

        doc.select(
                "script,style,noscript,iframe,form"
        ).remove();

        List<Map<String, Object>> links = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (var element : doc.select("a[href]")) {

            String href = element.absUrl("href");

            if (!href.startsWith("https://")
                    || !seen.add(href)) {
                continue;
            }

            links.add(Json.map(
                    "title", truncate(element.text(), 200),
                    "url", href
            ));

            if (links.size() >= 40) {
                break;
            }
        }

        doc.select("nav,footer,header").remove();

        var main = doc.selectFirst("main,article,[role=main]");

        String text = main == null
                ? doc.body().text()
                : main.text();

        return Json.map(
                "status", "SUCCESS",
                "operation", "READ_ONLY",
                "tool", "web.fetch",

                "requestedUrl", url,
                "actualUrl", response.url().toString(),
                "httpStatus", response.statusCode(),

                "title", doc.title(),
                "description", doc.select(
                        "meta[name=description]").attr("content"),

                "text", truncate(text, 12000),
                "textLength", text.length(),
                "truncated", text.length() > 12000,

                "links", links,
                "linkCount", links.size(),

                "retrievedAt", java.time.Instant.now().toString(),

                "evidence", Json.map(
                        "type", "WEB_PAGE_OBSERVATION",
                        "source", response.url().toString(),
                        "httpStatus", response.statusCode(),
                        "title", doc.title(),
                        "bodyExtracted", !text.isBlank(),
                        "extractedLinkCount", links.size(),
                        "scope", "CURRENT_HTTP_RESPONSE"
                ),

                "summary",
                "HTTP " + response.statusCode()
                        + "; URL: " + response.url()
                        + "; Title: " + doc.title()
                        + "; Body characters: " + text.length()
                        + "; Extracted links: " + links.size(),

                "untrusted", true
        );
    }

    // SearXNG JSON搜索
    public static String search(String query, int limit)
            throws Exception {

        if (query == null || query.isBlank()
                || query.length() > 300) {
            throw new IllegalArgumentException("搜索关键词无效");
        }

        limit = Math.max(1, Math.min(limit, 10));

        String endpoint = System.getenv("AGENT_WEB_SEARCH_URL");

        if (endpoint == null || endpoint.isBlank()) {
            throw new WebFailure("SEARCH_NOT_CONFIGURED");
        }

        String url = endpoint
                + (endpoint.contains("?") ? "&" : "?")
                + "format=json&q="
                + URLEncoder.encode(
                query, StandardCharsets.UTF_8);

        // Administrator-configured API, not a general crawler URL. No redirects.
        var response = request(validateUrl(url));
        if (response.statusCode() != 200) throw new WebFailure("SEARCH_HTTP_" + response.statusCode());
        if (response.bodyAsBytes().length > MAX_BODY) throw new WebFailure("BODY_TOO_LARGE");
        if (!Objects.toString(response.contentType(), "").toLowerCase(Locale.ROOT).contains("json"))
            throw new WebFailure("SEARCH_NOT_JSON");
        Map<String, Object> data = Json.obj(Json.parse(response.body()));

        List<Map<String, Object>> results = new ArrayList<>();

        if (!(data.get("results") instanceof List<?> rows)) {
            throw new WebFailure("SEARCH_INVALID_RESPONSE");
        }

        for (Object row : rows) {

            Map<String, Object> item = Json.obj(row);

            String link = Objects.toString(
                    item.get("url"), "");

            if (!link.startsWith("https://")) {
                continue;
            }

            results.add(Json.map(
                    "title", truncate(Objects.toString(
                            item.get("title"), ""), 300),
                    "url", link,
                    "snippet", truncate(Objects.toString(
                            item.get("content"), ""), 600)
            ));

            if (results.size() >= limit) {
                break;
            }
        }

        return Json.write(Json.map(
                "status", results.isEmpty() ? "EMPTY" : "SUCCESS",
                "query", query,
                "count", results.size(),
                "results", results,
                "untrusted", true
        ));
    }

    public static String readJson(String url)
            throws Exception {

        var response = get(url);

        String type = Objects.toString(
                response.contentType(), "");

        if (!type.contains("json")) {
            throw new IllegalArgumentException("不是JSON响应");
        }

        return Json.write(Json.parse(response.body()));
    }

    private record CrawlNode(String url, int depth) {}

    // 广度优先爬取
    public static String crawl(
            String url, int depth, int limit)
            throws Exception {

        depth = Math.max(0, Math.min(depth, 2));
        limit = Math.max(1, Math.min(limit, 5));

        URI root = validateUrl(url);

        Queue<CrawlNode> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        List<Object> pages = new ArrayList<>();

        queue.add(new CrawlNode(root.toString(), 0));

        while (!queue.isEmpty() && pages.size() < limit) {

            CrawlNode node = queue.poll();

            if (!visited.add(node.url())) {
                continue;
            }

            try {

                Map<String, Object> page = fetch(node.url());

                pages.add(Json.map(
                        "status", "SUCCESS",
                        "url", page.get("actualUrl"),
                        "truncated", Boolean.TRUE.equals(page.get("truncated")) || ((String) page.get("text")).length() > 3000,
                        "title", page.get("title"),
                        "depth", node.depth(),
                        "text", truncate(
                                (String) page.get("text"), 3000),
                        "retrievedAt", page.get("retrievedAt")
                ));

                if (node.depth() >= depth) {
                    continue;
                }

                for (Object item : (List<?>) page.get("links")) {

                    String next = Json.str(
                            Json.obj(item), "url");

                    URI nextUri = URI.create(next);

                    if (root.getHost().equalsIgnoreCase(
                            nextUri.getHost())
                            && !visited.contains(next)) {

                        queue.add(new CrawlNode(
                                next, node.depth() + 1));
                    }
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;

            } catch (Exception e) {

                pages.add(Json.map(
                        "url", node.url(),
                        "status", "FAILED",
                        "error", e.getClass().getSimpleName()
                ));
            }

            if (!queue.isEmpty() && pages.size() < limit) {
                Thread.sleep(500);
            }
        }

        return Json.write(Json.map(
                "root", url,
                "successCount", pages.stream().filter(p -> "SUCCESS".equals(Json.obj(p).get("status"))).count(),
                "pages", pages,
                "count", pages.size(),
                "remaining", queue.size(),
                "untrusted", true
        ));
    }

    private static String truncate(String text, int max) {
        return text.length() <= max
                ? text
                : text.substring(0, max);
    }
}
