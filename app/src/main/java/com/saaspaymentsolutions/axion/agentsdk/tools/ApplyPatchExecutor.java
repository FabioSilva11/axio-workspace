package com.saaspaymentsolutions.axion.agentsdk.tools;

import com.saaspaymentsolutions.axion.agentsdk.AgentToolResult;
import com.saaspaymentsolutions.axion.agentsdk.ApplyPatchTool;
import com.saaspaymentsolutions.axion.agentsdk.EventStream;
import com.saaspaymentsolutions.axion.agentsdk.RunContext;

/**
 * Core {@code apply_patch} executor operating on the raw FREEFORM patch
 * document (Codex contract: the input is the patch text itself, never the
 * legacy {@code {"patch": "..."}} JSON envelope). All parse/validate/mutate
 * logic lives in the existing {@link ApplyPatchTool}; this class is the thin
 * freeform adapter that feeds the raw string through infrastructure capable of
 * producing an {@link ApplyPatchTool} bound to the run's workspace and event
 * stream.
 *
 * <p>Execution requires the {@link RunContext} workspace to be resolvable —
 * the same fail-closed rule {@code ApplyPatchTool.apply} enforces, so a run
 * without a pinned filesystem can never mutate the wrong project.</p>
 */
public final class ApplyPatchExecutor implements ToolExecutor {

    private final PatchToolFactory factory;

    /** Strategy producing a bound ApplyPatchTool for a run context. */
    public interface PatchToolFactory {
        ApplyPatchTool create(RunContext context, EventStream events, String scId);
    }

    public ApplyPatchExecutor(PatchToolFactory factory) {
        this.factory = factory;
    }

    @Override
    public AgentToolResult execute(ToolExecutionContext ctx) {
        String raw = ctx.freeformInput();
        if ((raw == null || raw.trim().isEmpty()) && ctx.functionArguments() != null) {
            raw = ctx.functionArguments().toString();
        }
        String patch = unwrapPatchInput(raw);
        if (patch.trim().isEmpty()) {
            return AgentToolResult.error(
                    "Error: the patch document is empty. Provide a valid '*** Begin Patch' document.");
        }
        ApplyPatchTool tool = factory.create(ctx.runContext(), ctx.events(), ctx.scId());
        return tool.apply(ctx.runContext(), patch);
    }

    static String unwrapPatchInput(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("{")) {
            return raw;
        }
        try {
            org.json.JSONObject obj = new org.json.JSONObject(trimmed);
            String[] candidateKeys = {"patch", "input", "diff", "content"};
            for (String key : candidateKeys) {
                String value = obj.optString(key, "");
                if (!value.trim().isEmpty()) {
                    return value;
                }
            }
            java.util.Iterator<String> keys = obj.keys();
            String singleValue = "";
            int stringCount = 0;
            while (keys.hasNext()) {
                Object val = obj.opt(keys.next());
                if (val instanceof String && !((String) val).trim().isEmpty()) {
                    singleValue = (String) val;
                    stringCount++;
                }
            }
            if (stringCount == 1) {
                return singleValue;
            }
        } catch (org.json.JSONException ignored) {
            // Fall back to raw patch text when input starts with '{' but is not JSON.
        }
        return raw;
    }
}