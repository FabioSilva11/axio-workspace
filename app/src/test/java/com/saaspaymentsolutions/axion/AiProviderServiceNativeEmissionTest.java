package com.saaspaymentsolutions.axion;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.saaspaymentsolutions.axion.toolcalling.ToolCall;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Regression for the critical production bug: provider-structured (native)
 * tool calls were collected into ToolCallParseResult but NEVER emitted via
 * StreamListener.onToolCall. The AgentRuntime gateway collects tool calls ONLY
 * through onToolCall, so in NativeToolCallsOnly mode tools never executed.
 *
 * <p>This test drives the exact emission helper the native branch now uses
 * ({@link AiProviderService#emitToolCalls}).</p>
 */
public class AiProviderServiceNativeEmissionTest {

    private final List<String> emitted = new ArrayList<>();

    /** Captures (name, arguments, id) as "name|arguments|id". */
    private final AiProviderService.StreamListener recordingListener = new AiProviderService.StreamListener() {
        @Override
        public void onContent(String delta) {
        }

        @Override
        public void onReasoning(String delta) {
        }

        @Override
        public void onToolCall(String name, String arguments, String id) {
            emitted.add(name + "|" + arguments + "|" + id);
        }

        @Override
        public void onFinalMessage(String fullContent, String fullReasoning, String finishReason) {
        }

        @Override
        public void onDebug(String message) {
        }

        @Override
        public void onError(String message, Throwable t) {
        }
    };

    @Test
    public void nativeCallsAreEmittedThroughOnToolCall() {
        List<ToolCall> nativeCalls = new ArrayList<>();
        nativeCalls.add(new ToolCall("exec_command", "{\"cmd\":\"ls\"}", "call_1"));
        nativeCalls.add(new ToolCall("apply_patch", "{\"patch\":\"\"}", "call_2"));

        AiProviderService.emitToolCalls(nativeCalls, recordingListener);

        assertEquals("every native call is delivered via onToolCall", 2, emitted.size());
        assertTrue(emitted.get(0).startsWith("exec_command|"));
        assertTrue(emitted.get(0).endsWith("|call_1"));
        assertTrue(emitted.get(1).startsWith("apply_patch|"));
        assertTrue(emitted.get(1).endsWith("|call_2"));
    }

    @Test
    public void invalidAndNullCallsAreSkippedNotEmitted() {
        List<ToolCall> nativeCalls = new ArrayList<>();
        nativeCalls.add(null);
        nativeCalls.add(new ToolCall("", "{}", "call_empty_name"));
        nativeCalls.add(new ToolCall("bad_args", "{invalid json", "call_bad_args"));
        nativeCalls.add(new ToolCall("ok", "{}", "call_ok"));

        AiProviderService.emitToolCalls(nativeCalls, recordingListener);

        assertEquals("only the valid call is emitted", 1, emitted.size());
        assertTrue(emitted.get(0).startsWith("ok|"));
    }

    @Test
    public void nullListOrListenerIsSafe() {
        AiProviderService.emitToolCalls(null, recordingListener);
        AiProviderService.emitToolCalls(new ArrayList<ToolCall>(), null);
        assertEquals(0, emitted.size());
    }

    @Test
    public void convertToolsToGeminiOmitsEmptyParamsAndRecursesNestedObjects() throws Exception {
        org.json.JSONArray openAiTools = new org.json.JSONArray()
                .put(new org.json.JSONObject()
                        .put("type", "function")
                        .put("function", new org.json.JSONObject()
                                .put("name", "get_context_remaining")
                                .put("description", "Check remaining context window")
                                .put("parameters", new org.json.JSONObject()
                                        .put("type", "object")
                                        .put("properties", new org.json.JSONObject())
                                        .put("required", new org.json.JSONArray()))))
                .put(new org.json.JSONObject()
                        .put("type", "function")
                        .put("function", new org.json.JSONObject()
                                .put("name", "update_plan")
                                .put("description", "Update task plan")
                                .put("parameters", new org.json.JSONObject()
                                        .put("type", "object")
                                        .put("properties", new org.json.JSONObject()
                                                .put("explanation", new org.json.JSONObject()
                                                        .put("type", "string"))
                                                .put("plan", new org.json.JSONObject()
                                                        .put("type", "array")
                                                        .put("items", new org.json.JSONObject()
                                                                .put("type", "object")
                                                                .put("properties", new org.json.JSONObject()
                                                                        .put("step", new org.json.JSONObject()
                                                                                .put("type", "string"))
                                                                        .put("status", new org.json.JSONObject()
                                                                                .put("type", "string")
                                                                                .put("enum", new org.json.JSONArray()
                                                                                        .put("pending")
                                                                                        .put("in_progress")
                                                                                        .put("completed"))))
                                                                .put("required", new org.json.JSONArray()
                                                                        .put("step")
                                                                        .put("status")))))
                                        .put("required", new org.json.JSONArray().put("plan")))));

        org.json.JSONArray geminiTools = AiProviderService.convertToolsToGemini(openAiTools);
        org.junit.Assert.assertNotNull(geminiTools);
        assertEquals(1, geminiTools.length());

        org.json.JSONArray decls = geminiTools.getJSONObject(0).getJSONArray("functionDeclarations");
        assertEquals(2, decls.length());

        org.json.JSONObject zeroArg = decls.getJSONObject(0);
        assertEquals("get_context_remaining", zeroArg.getString("name"));
        org.junit.Assert.assertFalse(zeroArg.has("parameters"));

        org.json.JSONObject updatePlan = decls.getJSONObject(1);
        assertEquals("update_plan", updatePlan.getString("name"));
        org.junit.Assert.assertTrue(updatePlan.has("parameters"));
        org.json.JSONObject planProps = updatePlan.getJSONObject("parameters")
                .getJSONObject("properties")
                .getJSONObject("plan");
        assertEquals("ARRAY", planProps.getString("type"));
        org.json.JSONObject itemProps = planProps.getJSONObject("items")
                .getJSONObject("properties");
        assertEquals("STRING", itemProps.getJSONObject("step").getString("type"));
        assertEquals(3, itemProps.getJSONObject("status").getJSONArray("enum").length());
    }

    @Test
    public void malformedFunctionCallMetadataThrowsSpecificException() throws Exception {
        AiProviderService.OpenAiStreamState stopState = new AiProviderService.OpenAiStreamState();
        AiProviderService.applyGeminiFinishMetadata(stopState, "STOP", "");
        AiProviderService.throwIfMalformedFunctionCall(stopState);
        assertEquals("", stopState.finishReason);

        AiProviderService.OpenAiStreamState state = new AiProviderService.OpenAiStreamState();
        AiProviderService.applyGeminiFinishMetadata(
                state,
                "MALFORMED_FUNCTION_CALL",
                "Malformed function call: print(default_api.update_plan(...))");
        assertEquals("MALFORMED_FUNCTION_CALL", state.finishReason);

        try {
            AiProviderService.throwIfMalformedFunctionCall(state);
            org.junit.Assert.fail("Expected MalformedFunctionCallException");
        } catch (AiProviderService.MalformedFunctionCallException expected) {
            org.junit.Assert.assertTrue(expected.getMessage().contains("MALFORMED_FUNCTION_CALL"));
            org.junit.Assert.assertTrue(expected.getMessage().contains("update_plan"));
        }
    }

    @Test
    public void emitToolCallsForwardsThoughtSignatureToFourArgListener() {
        final List<String> signatures = new ArrayList<>();
        AiProviderService.StreamListener sigListener = new AiProviderService.StreamListener() {
            @Override
            public void onContent(String delta) {
            }

            @Override
            public void onReasoning(String delta) {
            }

            @Override
            public void onToolCall(String name, String arguments, String id) {
                org.junit.Assert.fail("4-arg overload should be invoked directly");
            }

            @Override
            public void onToolCall(String name, String arguments, String id, String thoughtSignature) {
                signatures.add(name + ":" + thoughtSignature);
            }

            @Override
            public void onFinalMessage(String fullContent, String fullReasoning, String finishReason) {
            }

            @Override
            public void onDebug(String message) {
            }

            @Override
            public void onError(String message, Throwable t) {
            }
        };

        List<ToolCall> calls = new ArrayList<>();
        calls.add(new ToolCall("update_plan", "{}", "c1", "sig_first", "turn_a"));
        calls.add(new ToolCall("ls_dir", "{}", "c2", "", "turn_a"));
        AiProviderService.emitToolCalls(calls, sigListener);

        assertEquals(2, signatures.size());
        assertEquals("update_plan:sig_first", signatures.get(0));
        assertEquals("ls_dir:", signatures.get(1));
    }

    @Test
    public void collectGeminiFunctionCallExtractsThoughtSignatureFromPart() throws Exception {
        AiProviderService.OpenAiStreamState state = new AiProviderService.OpenAiStreamState();
        org.json.JSONObject part1 = new org.json.JSONObject()
                .put("functionCall", new org.json.JSONObject()
                        .put("name", "update_plan")
                        .put("args", new org.json.JSONObject().put("explanation", "init")))
                .put("thoughtSignature", "Eq8CCtsB_sig1");
        org.json.JSONObject part2 = new org.json.JSONObject()
                .put("functionCall", new org.json.JSONObject()
                        .put("name", "ls_dir")
                        .put("args", new org.json.JSONObject().put("path", ".")));
        org.json.JSONObject part3 = new org.json.JSONObject()
                .put("functionCall", new org.json.JSONObject()
                        .put("name", "read_file")
                        .put("args", new org.json.JSONObject().put("uri", "index.html")))
                .put("thought_signature", "snake_sig3");

        AiProviderService.collectGeminiFunctionCall(part1, state);
        AiProviderService.collectGeminiFunctionCall(part2, state);
        AiProviderService.collectGeminiFunctionCall(part3, state);

        assertEquals(3, state.toolCalls.size());
        assertEquals("update_plan", state.toolCalls.get(0).getName());
        assertEquals("Eq8CCtsB_sig1", state.toolCalls.get(0).getThoughtSignature());
        assertEquals("ls_dir", state.toolCalls.get(1).getName());
        assertEquals("", state.toolCalls.get(1).getThoughtSignature());
        assertEquals("read_file", state.toolCalls.get(2).getName());
        assertEquals("snake_sig3", state.toolCalls.get(2).getThoughtSignature());
    }
}