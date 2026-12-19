package com.exchange.dmr.cn.agent.tool.api;

import java.util.LinkedHashMap;
import java.util.Map;

public final class Tools {
    private Tools() {
    }

    /**
     * Adapter-owned pure preflight; keep the same effect, inverse and readback capabilities.
     */
    public static Tool checked(Tool base, java.util.function.Consumer<Map<String, String>> validator) {
        return new Tool() {
            public String id() {
                return base.id();
            }

            public String description() {
                return base.description();
            }

            public Map<String, String> arguments() {
                return base.arguments();
            }

            public ToolContract contract() {
                return base.contract();
            }

            public Effect effect() {
                return base.effect();
            }

            public boolean reversible() {
                return base.reversible();
            }

            public Map<String, Object> inverse(Map<String, Object> a) {
                return base.inverse(a);
            }

            public java.util.Optional<com.exchange.dmr.cn.agent.runtime.repair.WriteReadback.Plan> readback(Map<String, Object> a) {
                return base.readback(a);
            }

            public void validateInput(Map<String, String> a) {
                base.validateInput(a);
                validator.accept(a);
            }

            public String execute(Map<String, String> a) throws Exception {
                return base.execute(a);
            }
        };
    }

    /**
     * Supply typed contracts without changing the adapter's validated string wire implementation.
     */
    public static Tool withContract(Tool base, ToolContract contract) {
        if (!contract.descriptions().keySet().equals(base.arguments().keySet()))
            throw new IllegalArgumentException("Contract argument mismatch");
        return new Tool() {
            public String id() {
                return base.id();
            }

            public String description() {
                return base.description();
            }

            public Map<String, String> arguments() {
                return contract.descriptions();
            }

            public ToolContract contract() {
                return contract;
            }

            public Effect effect() {
                return base.effect();
            }

            public boolean reversible() {
                return base.reversible();
            }

            public Map<String, Object> inverse(Map<String, Object> a) {
                return base.inverse(a);
            }

            public java.util.Optional<com.exchange.dmr.cn.agent.runtime.repair.WriteReadback.Plan> readback(Map<String, Object> a) {
                return base.readback(a);
            }

            public void validateInput(Map<String, String> a) {
                base.validateInput(a);
            }

            public String execute(Map<String, String> a) throws Exception {
                return base.execute(a);
            }
        };
    }

    public static Tool typedFields(Tool base, Map<String, ToolContract.Type> types) {
        if (types.isEmpty() || base.contract() != null) return base;
        var fields = new LinkedHashMap<String, ToolContract.Field>();
        base.arguments().forEach((k, v) -> fields.put(k, ToolContract.required(types.getOrDefault(k, ToolContract.Type.STRING), v)));
        return withContract(base, new ToolContract(fields));
    }

    /**
     * Typed JSON wire contract for adapters retaining a string implementation.
     */
    public static Tool wire(String id, String description, ToolContract contract, Tool.Effect effect, Action action) {
        return new Tool() {
            public String id() {
                return id;
            }

            public String description() {
                return description;
            }

            public Map<String, String> arguments() {
                return contract.descriptions();
            }

            public ToolContract contract() {
                return contract;
            }

            public Effect effect() {
                return effect;
            }

            public String execute(Map<String, String> a) throws Exception {
                return action.run(a);
            }
        };
    }

    @FunctionalInterface
    public interface TypedAction {
        String run(Map<String, Object> args) throws Exception;
    }

    public static Tool typed(String id, String description, ToolContract contract, Tool.Effect effect, TypedAction action) {
        return new Tool() {
            public String id() {
                return id;
            }

            public String description() {
                return description;
            }

            public Tool.Effect effect() {
                return effect;
            }

            public ToolContract contract() {
                return contract;
            }

            public Map<String, String> arguments() {
                return contract.descriptions();
            }

            public String execute(Map<String, String> a) throws Exception {
                return action.run(contract.bind(a));
            }
        };
    }

    public static Tool reversible(String id, String description, ToolContract contract, TypedAction action, java.util.function.Function<Map<String, Object>, Map<String, Object>> inverse) {
        return new Tool() {
            public String id() {
                return id;
            }

            public String description() {
                return description;
            }

            public Tool.Effect effect() {
                return Tool.Effect.WRITE;
            }

            public ToolContract contract() {
                return contract;
            }

            public Map<String, String> arguments() {
                return contract.descriptions();
            }

            public boolean reversible() {
                return true;
            }

            public Map<String, Object> inverse(Map<String, Object> a) {
                return Map.copyOf(inverse.apply(contract.bind(contract.normalize(a))));
            }

            public String execute(Map<String, String> a) throws Exception {
                return action.run(contract.bind(a));
            }
        };
    }

    @FunctionalInterface
    public interface Action {
        String run(Map<String, String> args) throws Exception;
    }

    public static Tool of(String id, String description, Map<String, String> schema, Action action) {
        return of(id, description, schema, Tool.Effect.UNKNOWN, action);
    }

    public static Tool of(String id, String description, Map<String, String> schema, Tool.Effect effect, Action action) {
        return new Tool() {
            public Tool.Effect effect() {
                return effect;
            }

            public String id() {
                return id;
            }

            public String description() {
                return description;
            }

            public Map<String, String> arguments() {
                return Map.copyOf(schema);
            }

            public String execute(Map<String, String> a) throws Exception {
                if (!a.keySet().equals(schema.keySet()) || a.values().stream().anyMatch(v -> v.length() > 65536))
                    throw new IllegalArgumentException("Invalid arguments");
                return action.run(a);
            }
        };
    }
}
