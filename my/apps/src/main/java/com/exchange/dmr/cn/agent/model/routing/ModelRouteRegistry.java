package com.exchange.dmr.cn.agent.model.routing;

import com.exchange.dmr.cn.agent.api.Model;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Trusted host model routes. Selection never calls or fans out to multiple providers.
 */
public final class ModelRouteRegistry {
    public record Route(String id, Model model, int contextWindow, int maxOutput, int priority,
                        Set<String> capabilities) {
        public Route {
            if (id == null || !id.matches("[a-zA-Z0-9_.-]{1,80}") || contextWindow < 4096 || contextWindow > 2_000_000 || maxOutput < 128 || maxOutput >= contextWindow - 1024)
                throw new IllegalArgumentException("Route configuration");
            Objects.requireNonNull(model);
            capabilities = Set.copyOf(capabilities);
        }

        /**
         * Freeze selected route identity for the root task. No implicit retries/fallback.
         */
        public Model pinned() {
            var target = model;
            String route = id + ":" + target.identity();
            return new Model() {
                public String identity() {
                    return route;
                }

                public long inputUpperBound(Request r) {
                    return target.inputUpperBound(r);
                }

                public Reply call(Request r) throws Exception {
                    return target.call(r);
                }
            };
        }
    }

    public enum Strategy {
        PRIORITY, WEIGHTED, LATENCY, LEAST_CONCURRENT;

        public static Strategy parse(String s) {
            return valueOf(s.toUpperCase(Locale.ROOT).replace('-', '_'));
        }
    }

    private final java.util.concurrent.atomic.AtomicLong cursor = new java.util.concurrent.atomic.AtomicLong();

    private static com.exchange.dmr.cn.agent.model.network.NetworkManager.Metrics metrics(Route r) {
        return r.model() instanceof com.exchange.dmr.cn.agent.model.network.NetworkManager.Metrics m ? m : null;
    }

    private static boolean available(Route r) {
        var m = metrics(r);
        return m == null || m.available();
    }

    private List<Route> order(List<Route> source, Strategy strategy) {
        var a = new ArrayList<Route>(source);
        a.removeIf(r -> !available(r));
        switch (strategy) {
            case PRIORITY -> {
            }
            case LATENCY ->
                    a.sort(Comparator.comparingLong((Route r) -> metrics(r) == null ? Long.MAX_VALUE : metrics(r).latency() == Long.MAX_VALUE ? -1 : metrics(r).latency()).thenComparingInt(Route::priority));
            case LEAST_CONCURRENT ->
                    a.sort(Comparator.comparingInt((Route r) -> metrics(r) == null ? 0 : metrics(r).concurrent()).thenComparingInt(Route::priority));
            case WEIGHTED -> {
                long total = a.stream().mapToLong(r -> metrics(r) == null ? 1 : metrics(r).weight()).sum();
                if (total > 0) {
                    long slot = Math.floorMod(cursor.getAndIncrement(), total);
                    int selected = 0;
                    for (int i = 0; i < a.size(); i++) {
                        slot -= metrics(a.get(i)) == null ? 1 : metrics(a.get(i)).weight();
                        if (slot < 0) {
                            selected = i;
                            break;
                        }
                    }
                    Collections.rotate(a, -selected);
                }
            }
        }
        return a;
    }

    private final Map<String, Route> routes = new ConcurrentHashMap<>();

    public void register(Route route) {
        Objects.requireNonNull(route);
        if (routes.putIfAbsent(route.id(), route) != null) throw new IllegalArgumentException("Duplicate model route");
    }

    public void replace(Route route) {
        Objects.requireNonNull(route);
        routes.put(route.id(), route);
    }

    public List<Route> all() {
        return routes.values().stream().sorted(Comparator.comparingInt(Route::priority).thenComparing(Route::id)).toList();
    }

    public void remove(String id) {
        routes.remove(id);
    }

    public boolean isEmpty() {
        return routes.isEmpty();
    }

    public Model byIdentity(String identity) {
        for (var r : routes.values()) {
            var m = r.pinned();
            if (m.identity().equals(identity)) return m;
            if (r.model().identity().equals(identity)) return r.model();
        }
        if (identity.startsWith("pool:")) {
            int sep = identity.indexOf(':', 5);
            if (sep < 0) return null;
            try {
                Strategy strategy = Strategy.valueOf(identity.substring(5, sep));
                var requested = Arrays.asList(identity.substring(sep + 1).split(","));
                var found = new ArrayList<Route>();
                for (String id : requested) {
                    var r = routes.values().stream().filter(x -> x.pinned().identity().equals(id)).findFirst().orElse(null);
                    if (r != null) found.add(r);
                }
                return found.isEmpty() ? null : pool(found, strategy, identity);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        if (identity.startsWith("fallback:")) {
            String desired = identity.substring(9);
            var requested = Arrays.asList(desired.split(","));
            var found = routes.values().stream().filter(r -> requested.contains(r.pinned().identity())).sorted(Comparator.comparingInt(Route::priority).thenComparing(Route::id)).toList();
            if (found.size() == requested.size() && found.stream().map(r -> r.pinned().identity()).toList().equals(requested))
                return fallback(found);
        }
        return null;
    }

    public Model safeFallback(String capability, int minWindow) {
        var eligible = routes.values().stream().filter(r -> r.contextWindow() >= minWindow && (capability == null || capability.isBlank() || r.capabilities().contains(capability))).sorted(Comparator.comparingInt(Route::priority).thenComparing(Route::id)).toList();
        if (eligible.isEmpty()) throw new IllegalArgumentException("No eligible model route");
        return fallback(eligible);
    }

    public Model scheduled(String capability, int minWindow, int minOutput, Strategy strategy) {
        var eligible = all().stream().filter(r -> r.contextWindow() >= minWindow && r.maxOutput() >= minOutput && (capability == null || capability.isBlank() || r.capabilities().contains(capability))).toList();
        if (eligible.isEmpty()) throw new IllegalArgumentException("No eligible model route");
        return pool(eligible, strategy);
    }

    private Model pool(List<Route> eligible, Strategy strategy) {
        String identity = "pool:" + strategy.name() + ":" + eligible.stream().map(r -> r.pinned().identity()).reduce((a, b) -> a + "," + b).orElseThrow();
        return pool(eligible, strategy, identity);
    }

    private Model pool(List<Route> eligible, Strategy strategy, String identity) {
        return new Model() {
            public String identity() {
                return identity;
            }

            public long inputUpperBound(Request req) {
                long max = 0;
                for (var r : eligible)
                    max = Math.max(max, com.exchange.dmr.cn.agent.budget.RequestBudget.reserve(r.model(), req.system(), req.context(), req.maxOutputTokens()) - req.maxOutputTokens() - 512L);
                return max;
            }

            public Reply call(Request req) throws Exception {
                var current = new ArrayList<Route>();
                for (var saved : eligible) {
                    var r = routes.get(saved.id());
                    if (r != null && r.pinned().identity().equals(saved.pinned().identity())) current.add(r);
                }
                for (var r : order(current, strategy)) {
                    if (req.maxOutputTokens() > r.maxOutput() || com.exchange.dmr.cn.agent.budget.RequestBudget.reserve(r.model(), req.system(), req.context(), req.maxOutputTokens()) > r.contextWindow())
                        continue;
                    try {
                        return r.model().call(req);
                    } catch (Model.NotSent e) {/* only proven no-send */}
                }
                throw new Model.Unavailable("No available compatible model route; no request sent");
            }
        };
    }

    private Model fallback(List<Route> eligible) {
        String identity = "fallback:" + eligible.stream().map(r -> r.pinned().identity()).reduce((a, b) -> a + "," + b).orElseThrow();
        return new Model() {
            public String identity() {
                return identity;
            }

            public long inputUpperBound(Request request) {
                long max = 0;
                for (var r : eligible)
                    max = Math.max(max, com.exchange.dmr.cn.agent.budget.RequestBudget.reserve(r.model(), request.system(), request.context(), request.maxOutputTokens()) - request.maxOutputTokens() - 512L);
                return max;
            }

            public Reply call(Request request) throws Exception {
                for (var r : eligible) {
                    if (request.maxOutputTokens() > r.maxOutput() || com.exchange.dmr.cn.agent.budget.RequestBudget.reserve(r.model(), request.system(), request.context(), request.maxOutputTokens()) > r.contextWindow())
                        continue;
                    try {
                        return r.model().call(request);
                    } catch (Model.NotSent e) {/* explicitly proven no send only */}
                }
                throw new Model.NotSent("No eligible route could send request");
            }
        };
    }

    public Route choose(String id, String capability, int minWindow) {
        if (minWindow < 0) throw new IllegalArgumentException("Context requirement");
        return routes.values().stream().filter(r -> (id == null || id.isBlank() || r.id().equals(id)) && (capability == null || capability.isBlank() || r.capabilities().contains(capability)) && r.contextWindow() >= minWindow).sorted(Comparator.comparingInt(Route::priority).thenComparing(Route::id)).findFirst().orElseThrow(() -> new IllegalArgumentException("No eligible model route"));
    }
}
