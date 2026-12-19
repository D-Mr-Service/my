package com.exchange.dmr.cn.agent.tool.database;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.tool.api.ResourceArguments;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolInputException;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.util.*;

final class DatabasePreflight {
    private DatabasePreflight() {
    }

    static List<ManagedSchema.Field> fields(String table, String wire, String parameter) {
        try {
            var raw = Json.obj(Json.parse(wire));
            var fields = new ArrayList<ManagedSchema.Field>();
            for (String name : raw.keySet())
                fields.add(new ManagedSchema.Field(name, ManagedSchema.Type.parse(Json.str(raw, name))));
            ManagedSchema.validateBusiness(table, fields);
            return fields;
        } catch (IllegalArgumentException e) {
            throw ToolInputException.invalid(parameter, "JSON object of 1..32 distinct lower-case field names to TEXT, INTEGER, DECIMAL, BOOLEAN, JSON or TIME. Do not include tenant_id or row_id.");
        }
    }

    static void validate(String tool, Map<String, String> a) {
        if (a.containsKey("table") && !Set.of("db.columns").contains(tool)) try {
            ManagedSchema.businessTable(a.get("table"));
        } catch (IllegalArgumentException e) {
            throw ToolInputException.invalid("table", "Logical table: [a-z][a-z0-9_]{0,39}, without schema/data_ prefix unless part of the logical name.");
        }
        if (a.containsKey("id") && (a.get("id").isBlank() || a.get("id").length() > 120))
            throw ToolInputException.invalid("id", "Nonempty row ID, at most 120 characters.");
        if (a.containsKey("column")) field("column", a.get("column"));
        if (a.containsKey("newName")) {
            if (tool.equals("db.rename_table")) {
                try {
                    ManagedSchema.businessTable(a.get("newName"));
                } catch (IllegalArgumentException e) {
                    throw ToolInputException.invalid("newName", "Expected logical table name, 1..40 lower-case characters.");
                }
            } else field("newName", a.get("newName"));
        }
        if (a.containsKey("confirm") && !Objects.equals(a.get("confirm"), a.get(tool.equals("db.drop_constraint") ? "name" : a.containsKey("column") ? "column" : "table")))
            throw ToolInputException.invalid("confirm", "Must exactly match the specified column or table.");
        if (a.containsKey("type")) try {
            ManagedSchema.Type.parse(a.get("type"));
        } catch (IllegalArgumentException e) {
            throw ToolInputException.invalid("type", "Use TEXT, INTEGER, DECIMAL, BOOLEAN, JSON or TIME.");
        }
        if (a.containsKey("offset")) number(a, "offset", 0, tool.equals("db.list") ? 10000 : 1000000);
        if (a.containsKey("limit")) number(a, "limit", 1, tool.equals("db.all_tables") ? 100 : 50);
        if (tool.equals("db.ensure_table")) fields(a.get("table"), a.get("fields"), "fields");
        if (tool.equals("db.put")) ManagedDatabaseTools.validatePut(a);
        if (tool.equals("db.query")) try {
            for (String k : Json.obj(Json.parse(a.get("filter"))).keySet()) if (!k.equals("row_id")) field("filter", k);
        } catch (IllegalArgumentException e) {
            throw ToolInputException.invalid("filter", "JSON object of exact field matches; {} means all. No reserved tenant_id field.");
        }
    }

    private static void field(String parameter, String name) {
        try {
            ManagedSchema.identifier(name);
            if (Set.of("tenant_id", "row_id").contains(name)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            throw ToolInputException.invalid(parameter, "Lower-case field identifier, 1..48 characters, not tenant_id or row_id.");
        }
    }

    private static void number(Map<String, String> a, String key, int min, int max) {
        try {
            ResourceArguments.integer(a.get(key), min, max);
        } catch (IllegalArgumentException e) {
            throw ToolInputException.invalid(key, "Integer " + min + ".." + max);
        }
    }

    static Tool checked(Tool t) {
        return Tools.checked(t, a -> validate(t.id(), a));
    }
}
