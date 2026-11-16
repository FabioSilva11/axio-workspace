package com.saaspaymentsolutions.axion.toolcalling;

import org.json.JSONObject;

import java.util.UUID;

public final class ToolCall {
    private final String name;
    private final String arguments;
    private final String id;
    private final String thoughtSignature;
    private final String turnGroupId;

    public ToolCall(String name, String arguments, String id) {
        this(name, arguments, id, "", "");
    }

    public ToolCall(String name, String arguments, String id,
                    String thoughtSignature, String turnGroupId) {
        this.name = name == null ? "" : name.trim();
        this.arguments = normalizeArguments(arguments);
        this.id = id == null || id.trim().isEmpty()
                ? "tool_" + UUID.randomUUID()
                : id.trim();
        this.thoughtSignature = thoughtSignature == null ? "" : thoughtSignature.trim();
        this.turnGroupId = turnGroupId == null ? "" : turnGroupId.trim();
    }

    public String getName() {
        return name;
    }

    public String getArguments() {
        return arguments;
    }

    public String getId() {
        return id;
    }

    public String getThoughtSignature() {
        return thoughtSignature;
    }

    public String getTurnGroupId() {
        return turnGroupId;
    }

    public ToolCall withTurnGroupId(String turnGroupId) {
        return new ToolCall(name, arguments, id, thoughtSignature, turnGroupId);
    }

    public boolean isValid() {
        return !name.isEmpty() && hasValidArguments(arguments);
    }

    public static boolean hasValidArguments(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty() || "null".equalsIgnoreCase(value)) {
            return true;
        }
        try {
            new JSONObject(value);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String normalizeArguments(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty() || "null".equalsIgnoreCase(value)) {
            return "{}";
        }
        try {
            return new JSONObject(value).toString();
        } catch (Exception ignored) {
            // Preserve the original payload for diagnostics. isValid() will reject it.
            return value;
        }
    }
}
