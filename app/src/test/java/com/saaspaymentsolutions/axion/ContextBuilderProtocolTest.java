package com.saaspaymentsolutions.axion;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class ContextBuilderProtocolTest {

    @Test
    public void prioritizedPromptKeepsTerminalStateAheadOfOptionalBulkContext() {
        String largeRules = "RULES " + repeated("important ", 800);
        String terminalState = "TERMINATION CONDITION: return the final answer now.";
        String optionalTree = "FILES " + repeated("path/to/file ", 800);

        String prompt = ContextBuilder.composePrioritizedSections(
                Arrays.asList("IDENTITY", largeRules, terminalState),
                Arrays.asList(optionalTree),
                220);

        assertTrue(prompt.contains("IDENTITY"));
        assertTrue(prompt.contains("RULES"));
        assertTrue(prompt.contains("TERMINATION CONDITION"));
        assertTrue(prompt.length() <= 220 * 4);
    }

    @Test
    public void nativeToolGuidanceAllowsSafeBatchesWhileXmlRemainsSingleCall() throws Exception {
        ContextBuilder builder = new ContextBuilder("1", new ArrayList<>());
        Method method = ContextBuilder.class.getDeclaredMethod(
                "buildVoidImportantDetails", String.class, ContextBuilder.ProviderFormat.class);
        method.setAccessible(true);

        String nativePrompt = (String) method.invoke(
                builder, "agent", ContextBuilder.ProviderFormat.OPENAI);
        String xmlPrompt = (String) method.invoke(
                builder, "agent", ContextBuilder.ProviderFormat.XML_FALLBACK);

        assertTrue(nativePrompt.contains("multiple tool calls"));
        assertFalse(nativePrompt.contains("exactly one tool call per response"));
        assertTrue(xmlPrompt.contains("exactly one XML tool call"));
    }

    @Test
    public void openAiToolTurnOmitsArtificialAssistantContentAndPairsId() throws Exception {
        ContextBuilder builder = builderWithToolTurn();
        List<?> simpleMessages = simpleMessages(builder);
        Method method = ContextBuilder.class.getDeclaredMethod(
                "buildOpenAiMessages", List.class, String.class);
        method.setAccessible(true);

        JSONArray messages = (JSONArray) method.invoke(builder, simpleMessages, "openai");
        JSONObject assistant = messages.getJSONObject(1);
        JSONObject tool = messages.getJSONObject(2);

        assertEquals("assistant", assistant.getString("role"));
        assertFalse(assistant.has("content"));
        assertEquals("call_1",
                assistant.getJSONArray("tool_calls").getJSONObject(0).getString("id"));
        assertEquals("call_1", tool.getString("tool_call_id"));
        assertEquals("tool output", tool.getString("content"));
    }

    @Test
    public void deepSeekToolTurnPreservesReasoningContentForContinuation() throws Exception {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(new ChatMessage("inspect", true, 1L));
        ChatMessage assistant = new ChatMessage("", false, 2L);
        assistant.setReasoning("reasoning trace");
        messages.add(assistant);
        ChatMessage tool = new ChatMessage(
                "read_file", "{\"uri\":\"A.java\"}", 3L, "call_1");
        tool.setToolResult("tool output");
        messages.add(tool);
        ContextBuilder builder = new ContextBuilder("1", messages);
        Field currentModel = ContextBuilder.class.getDeclaredField("currentModelName");
        currentModel.setAccessible(true);
        currentModel.set(builder, "axion_managed/opencode-deepseek-v4-flash");

        Method method = ContextBuilder.class.getDeclaredMethod(
                "buildOpenAiMessages", List.class, String.class);
        method.setAccessible(true);
        JSONArray built = (JSONArray) method.invoke(builder, simpleMessages(builder), "axion_managed");
        JSONObject builtAssistant = built.getJSONObject(1);

        assertEquals("reasoning trace", builtAssistant.getString("reasoning_content"));
        assertTrue(builtAssistant.has("tool_calls"));
    }

    @Test
    public void deepSeekFinalAssistantMessageDoesNotReplayReasoningContent() throws Exception {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(new ChatMessage("question", true, 1L));
        ChatMessage assistant = new ChatMessage("answer", false, 2L);
        assistant.setReasoning("private reasoning");
        messages.add(assistant);
        ContextBuilder builder = new ContextBuilder("1", messages);
        Field currentModel = ContextBuilder.class.getDeclaredField("currentModelName");
        currentModel.setAccessible(true);
        currentModel.set(builder, "deepseek-v4-flash");

        Method method = ContextBuilder.class.getDeclaredMethod(
                "buildOpenAiMessages", List.class, String.class);
        method.setAccessible(true);
        JSONArray built = (JSONArray) method.invoke(builder, simpleMessages(builder), "axion_managed");

        assertFalse(built.getJSONObject(1).has("reasoning_content"));
    }

    @Test
    public void anthropicToolTurnContainsOnlyToolUseBeforeResult() throws Exception {
        ContextBuilder builder = builderWithToolTurn();
        List<?> simpleMessages = simpleMessages(builder);
        Method method = ContextBuilder.class.getDeclaredMethod(
                "buildAnthropicMessages", List.class);
        method.setAccessible(true);

        JSONArray messages = (JSONArray) method.invoke(builder, simpleMessages);
        JSONArray assistantContent = messages.getJSONObject(1).getJSONArray("content");
        JSONArray userContent = messages.getJSONObject(2).getJSONArray("content");

        assertEquals(1, assistantContent.length());
        assertEquals("tool_use", assistantContent.getJSONObject(0).getString("type"));
        assertEquals("call_1", assistantContent.getJSONObject(0).getString("id"));
        assertEquals("tool_result", userContent.getJSONObject(0).getString("type"));
        assertEquals("call_1", userContent.getJSONObject(0).getString("tool_use_id"));
    }

    @Test
    public void terminalPhaseEndsHistoryWithExplicitUserDirective() throws Exception {
        ContextBuilder builder = builderWithToolTurn().setFinalResponseOnly(true);
        Method method = ContextBuilder.class.getDeclaredMethod(
                "buildOpenAiMessages", List.class, String.class);
        method.setAccessible(true);

        JSONArray messages = (JSONArray) method.invoke(builder, simpleMessages(builder), "openai");
        JSONObject last = messages.getJSONObject(messages.length() - 1);

        assertEquals("user", last.getString("role"));
        assertTrue(last.getString("content").contains("no tools are available"));
        assertTrue(last.getString("content").contains("Do not emit a tool call"));
    }

    @Test
    public void geminiParallelToolBatchSharesSingleModelTurnAndCombinesResponses() throws Exception {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(new ChatMessage("crie um projeto", true, 1L));
        ChatMessage assistant = new ChatMessage("Vou planejar e listar.", false, 2L);
        messages.add(assistant);

        ChatMessage tool1 = new ChatMessage("update_plan", "{\"plan\":[]}", 3L, "call_1");
        tool1.setGeminiToolMetadata("sig_parallel_1", "turn_1");
        tool1.setToolResult("ok1");
        messages.add(tool1);

        ChatMessage tool2 = new ChatMessage("ls_dir", "{\"path\":\".\"}", 4L, "call_2");
        tool2.setGeminiToolMetadata("", "turn_1");
        tool2.setToolResult("ok2");
        messages.add(tool2);

        ContextBuilder builder = new ContextBuilder("1", messages);
        Method method = ContextBuilder.class.getDeclaredMethod("buildGeminiMessages", List.class);
        method.setAccessible(true);

        JSONArray built = (JSONArray) method.invoke(builder, simpleMessages(builder));
        assertEquals(3, built.length());

        JSONObject modelTurn = built.getJSONObject(1);
        assertEquals("model", modelTurn.getString("role"));
        JSONArray modelParts = modelTurn.getJSONArray("parts");
        assertEquals(3, modelParts.length());
        assertEquals("Vou planejar e listar.", modelParts.getJSONObject(0).getString("text"));
        assertEquals("update_plan", modelParts.getJSONObject(1).getJSONObject("functionCall").getString("name"));
        assertEquals("sig_parallel_1", modelParts.getJSONObject(1).getString("thoughtSignature"));
        assertEquals("ls_dir", modelParts.getJSONObject(2).getJSONObject("functionCall").getString("name"));
        assertFalse(modelParts.getJSONObject(2).has("thoughtSignature"));

        JSONObject userTurn = built.getJSONObject(2);
        assertEquals("user", userTurn.getString("role"));
        JSONArray userParts = userTurn.getJSONArray("parts");
        assertEquals(2, userParts.length());
        assertEquals("update_plan", userParts.getJSONObject(0).getJSONObject("functionResponse").getString("name"));
        assertEquals("ok1", userParts.getJSONObject(0).getJSONObject("functionResponse")
                .getJSONObject("response").getString("result"));
        assertEquals("ls_dir", userParts.getJSONObject(1).getJSONObject("functionResponse").getString("name"));
        assertEquals("ok2", userParts.getJSONObject(1).getJSONObject("functionResponse")
                .getJSONObject("response").getString("result"));
    }

    @Test
    public void geminiSequentialToolTurnsStaySeparateEvenWithoutAssistantText() throws Exception {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(new ChatMessage("crie um projeto", true, 1L));

        ChatMessage turn1Tool = new ChatMessage("update_plan", "{\"plan\":[]}", 2L, "call_1");
        turn1Tool.setGeminiToolMetadata("sig_turn_1", "turn_1");
        turn1Tool.setToolResult("ok1");
        messages.add(turn1Tool);

        ChatMessage turn2Tool = new ChatMessage("create_file_or_folder", "{\"uri\":\"index.html\"}", 3L, "call_2");
        turn2Tool.setGeminiToolMetadata("sig_turn_2", "turn_2");
        turn2Tool.setToolResult("ok2");
        messages.add(turn2Tool);

        ContextBuilder builder = new ContextBuilder("1", messages);
        Method method = ContextBuilder.class.getDeclaredMethod("buildGeminiMessages", List.class);
        method.setAccessible(true);

        JSONArray built = (JSONArray) method.invoke(builder, simpleMessages(builder));
        assertEquals(5, built.length());
        assertEquals("sig_turn_1",
                built.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getString("thoughtSignature"));
        assertEquals("update_plan",
                built.getJSONObject(2).getJSONArray("parts").getJSONObject(0)
                        .getJSONObject("functionResponse").getString("name"));
        assertEquals("sig_turn_2",
                built.getJSONObject(3).getJSONArray("parts").getJSONObject(0).getString("thoughtSignature"));
        assertEquals("create_file_or_folder",
                built.getJSONObject(4).getJSONArray("parts").getJSONObject(0)
                        .getJSONObject("functionResponse").getString("name"));
    }

    @Test
    public void geminiLegacyToolTurnWithoutSignatureUsesValidatorSkipSentinel() throws Exception {
        ContextBuilder builder = builderWithToolTurn();
        Method method = ContextBuilder.class.getDeclaredMethod("buildGeminiMessages", List.class);
        method.setAccessible(true);

        JSONArray built = (JSONArray) method.invoke(builder, simpleMessages(builder));
        JSONObject firstCallPart = built.getJSONObject(1).getJSONArray("parts").getJSONObject(0);
        assertEquals("skip_thought_signature_validator", firstCallPart.getString("thoughtSignature"));
    }

    private static ContextBuilder builderWithToolTurn() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(new ChatMessage("inspect", true, 1L));
        ChatMessage tool = new ChatMessage(
                "read_file", "{\"uri\":\"A.java\"}", 2L, "call_1");
        tool.setToolResult("tool output");
        messages.add(tool);
        return new ContextBuilder("1", messages);
    }

    private static List<?> simpleMessages(ContextBuilder builder) throws Exception {
        Method method = ContextBuilder.class.getDeclaredMethod("toSimpleMessages");
        method.setAccessible(true);
        return (List<?>) method.invoke(builder);
    }

    private static String repeated(String value, int count) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < count; i++) {
            builder.append(value);
        }
        return builder.toString();
    }
}
