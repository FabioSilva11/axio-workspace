package com.saaspaymentsolutions.axion.port;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import okhttp3.OkHttpClient;

/**
 * Unit tests for Gemini-only configuration, curated model filtering/ordering,
 * endpoint normalization, and Gemini model list fetching.
 */
public class ProviderModelFetchTest {

    @Test
    public void modelListUrl_stripsKnownInferenceAndResponseSuffixes() {
        assertEquals("https://api.anthropic.com/v1/models",
                VoidPortRefreshModelService.modelListUrl("https://api.anthropic.com/v1/messages"));
        assertEquals("https://api.openai.com/v1/models",
                VoidPortRefreshModelService.modelListUrl("https://api.openai.com/v1/responses"));
        assertEquals("https://api.groq.com/openai/v1/models",
                VoidPortRefreshModelService.modelListUrl("https://api.groq.com/openai/v1/chat/completions/"));
        assertEquals("https://api.llm7.io/v1/models",
                VoidPortRefreshModelService.modelListUrl("https://api.llm7.io/v1/"));
        assertEquals("https://openrouter.ai/api/v1/models",
                VoidPortRefreshModelService.modelListUrl("https://openrouter.ai/api/v1/models"));
    }

    @Test
    public void parseModelListResponse_supportsStandardNonStandardAndErrorPayloads() throws Exception {
        List<String> openai = VoidPortRefreshModelService.parseModelListResponse(
                "{\"object\":\"list\",\"data\":[{\"id\":\"DeepSeek-V4-Flash-0731\"},{\"id\":\"codestral-latest\"}]}");
        assertEquals(List.of("DeepSeek-V4-Flash-0731", "codestral-latest"), openai);

        List<String> rootArray = VoidPortRefreshModelService.parseModelListResponse(
                "[{\"id\":\"model-a\"},\"model-b\"]");
        assertEquals(List.of("model-a", "model-b"), rootArray);

        List<String> modelsArray = VoidPortRefreshModelService.parseModelListResponse(
                "{\"models\":[{\"name\":\"models/gemini-2.5-flash\"}]}");
        assertEquals(List.of("gemini-2.5-flash"), modelsArray);

        try {
            VoidPortRefreshModelService.parseModelListResponse("{\"error\":{\"message\":\"Invalid key\"}}");
            fail("Expected error payload to throw");
        } catch (Exception e) {
            assertTrue(e.getMessage().contains("Invalid key"));
        }

        try {
            VoidPortRefreshModelService.parseModelListResponse("<html>502 Bad Gateway</html>");
            fail("Expected HTML error to throw");
        } catch (Exception e) {
            assertTrue(e.getMessage().contains("HTML") || e.getMessage().contains("Resposta"));
        }
    }

    @Test
    public void geminiOnlySettings_enforcesBuiltInGeminiAndFiltersModels() throws Exception {
        List<VoidPortSettings.ProviderCardSpec> cards = VoidPortSettings.getProviderCards();
        assertEquals(1, cards.size());
        assertEquals("gemini", cards.get(0).providerId);
        assertEquals("Gemini", cards.get(0).title);

        InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        assertTrue(VoidPortSettings.isProviderSupportedInChat("gemini"));
        assertFalse(VoidPortSettings.isProviderSupportedInChat("openai"));
        assertFalse(VoidPortSettings.isProviderSupportedInChat("anthropic"));
        assertTrue(VoidPortSettings.isProviderConfigured(prefs, "gemini"));
        assertFalse(VoidPortSettings.isProviderConfigured(prefs, "openai"));

        // Migrates stale non-Gemini provider or unsupported/deprecated model to Gemini default
        prefs.edit()
                .putString(VoidPortSettings.PREF_CURRENT_PROVIDER, "groq")
                .putString(VoidPortSettings.PREF_CURRENT_MODEL, "gemini-4-carbon")
                .apply();
        VoidPortSettings.ensureValidCurrentSelection(prefs);
        assertEquals("gemini", prefs.getString(VoidPortSettings.PREF_CURRENT_PROVIDER, ""));
        assertEquals(BuiltInGeminiConfig.DEFAULT_MODEL,
                prefs.getString(VoidPortSettings.PREF_CURRENT_MODEL, ""));

        List<String> curated = BuiltInGeminiConfig.mergeAndSortModels(List.of(
                "models/gemini-2.5-flash",
                "models/gemini-4-carbon",
                "models/gemini-2.5-pro",
                "models/gemini-2.5-flash-lite",
                "models/gemini-2.5-flash-preview-tts",
                "models/gemini-3.5-flash-lite",
                "models/gemini-3-flash-preview",
                "models/embedding-001"
        ));
        assertEquals(List.of("gemini-3-flash-preview", "gemini-3.5-flash-lite", "gemini-2.5-flash"),
                curated);
    }

    @Test
    public void llmMessageConfig_resolvesHardcodedGeminiAndRejectsOtherProviders() {
        InMemorySharedPreferences prefs = new InMemorySharedPreferences();
        VoidPortLlmMessage.ProviderConfig gemini = VoidPortLlmMessage.resolveProviderConfig(prefs, "gemini");
        assertNotNull(gemini);
        assertEquals(VoidPortLlmMessage.ProviderFamily.GEMINI, gemini.family);
        assertEquals(BuiltInGeminiConfig.BASE_URL, gemini.baseUrl);
        assertFalse(gemini.apiKey.isEmpty());
        assertTrue(gemini.supportsNativeTools);

        assertEquals(null, VoidPortLlmMessage.resolveProviderConfig(prefs, "openai"));
        assertEquals(null, VoidPortLlmMessage.resolveProviderConfig(prefs, "anthropic"));
        assertEquals(null, VoidPortLlmMessage.resolveProviderConfig(prefs, "groq"));
    }

    @Test
    public void fetchGeminiModels_sendsApiKeyHandlesPaginationAndFiltersGenerateContentOnly() throws Exception {
        try (LocalHttpHarness server = new LocalHttpHarness()) {
            String baseHost = "http://127.0.0.1:" + server.port();
            OkHttpClient client = new OkHttpClient.Builder()
                    .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                            .header("User-Agent", "Mozilla/5.0")
                            .build()))
                    .build();
            VoidPortLlmMessage.ProviderConfig config = new VoidPortLlmMessage.ProviderConfig(
                    "gemini",
                    VoidPortLlmMessage.ProviderFamily.GEMINI,
                    baseHost + "/gem/v1beta",
                    "AIza-test",
                    null,
                    true);

            List<String> models = VoidPortRefreshModelService.fetchGeminiModels(client, config);
            assertEquals(List.of("gemini-3-flash-preview", "gemini-3.5-flash-lite", "gemini-2.5-flash"),
                    models);
        }
    }

    private static final class LocalHttpHarness implements AutoCloseable {
        private final ServerSocket socket;
        private final Thread worker;
        private volatile boolean running = true;

        LocalHttpHarness() throws IOException {
            this.socket = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            this.worker = new Thread(this::serveLoop, "provider-model-fetch-test-http");
            this.worker.setDaemon(true);
            this.worker.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        private void serveLoop() {
            while (running) {
                try (Socket conn = socket.accept()) {
                    handleConnection(conn);
                } catch (IOException e) {
                    if (running) {
                        break;
                    }
                }
            }
        }

        private void handleConnection(Socket conn) throws IOException {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            String pathAndQuery = parts.length > 1 ? parts[1] : "/";
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(Locale.US),
                            line.substring(idx + 1).trim());
                }
            }

            int status = 404;
            String body = "{\"error\":\"unexpected path: " + pathAndQuery + "\"}";
            String ua = headers.getOrDefault("user-agent", "");
            if (ua.isEmpty() || ua.contains("okhttp") || ua.contains("Java")) {
                status = 403;
                body = "{\"error\":{\"message\":\"error code: 1010\"}}";
            } else if (pathAndQuery.startsWith("/anthropic/v1/models")) {
                if (!"sk-ant-test".equals(headers.get("x-api-key"))
                        || !"2023-06-01".equals(headers.get("anthropic-version"))) {
                    status = 401;
                    body = "{\"error\":{\"message\":\"missing anthropic headers\"}}";
                } else {
                    status = 200;
                    body = "{\"data\":[{\"id\":\"claude-sonnet-4-5\"}]}";
                }
            } else if (pathAndQuery.startsWith("/gem/v1beta/models")) {
                if (!"AIza-test".equals(headers.get("x-goog-api-key"))) {
                    status = 401;
                    body = "{\"error\":{\"message\":\"missing x-goog-api-key\"}}";
                } else if (pathAndQuery.contains("pageToken=p2")) {
                    status = 200;
                    body = "{\"models\":[{\"name\":\"models/gemini-3.5-flash-lite\",\"supportedGenerationMethods\":[\"generateContent\"]},{\"name\":\"models/gemini-4-carbon\",\"supportedGenerationMethods\":[\"generateContent\"]}]}";
                } else {
                    status = 200;
                    body = "{\"models\":[{\"name\":\"models/gemini-2.5-flash\",\"supportedGenerationMethods\":[\"generateContent\"]},{\"name\":\"models/gemini-3-flash-preview\",\"supportedGenerationMethods\":[\"generateContent\"]},{\"name\":\"models/gemini-embedding-001\",\"supportedGenerationMethods\":[\"embedContent\"]},{\"name\":\"models/ignored-aqa\",\"supportedGenerationMethods\":[\"generateAnswer\"]}],\"nextPageToken\":\"p2\"}";
                }
            } else if (pathAndQuery.equals("/openai/v1/models")) {
                if (!"Bearer gsk-test".equals(headers.get("authorization"))) {
                    status = 401;
                    body = "{\"error\":{\"message\":\"unauthorized\"}}";
                } else {
                    status = 200;
                    body = "{\"data\":[{\"id\":\"llama-3.3-70b-versatile\"}]}";
                }
            } else if (pathAndQuery.equals("/ollama_fallback/api/tags")) {
                status = 404;
                body = "{\"error\":\"not found\"}";
            } else if (pathAndQuery.equals("/ollama_fallback/models")) {
                status = 200;
                body = "{\"data\":[{\"id\":\"qwen2.5-coder:7b\"}]}";
            } else if (pathAndQuery.equals("/plain_ok/models")) {
                status = 200;
                body = "OK";
            }

            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            String responseHeaders = "HTTP/1.1 " + status + " " + (status == 200 ? "OK" : "ERR") + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + payload.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = conn.getOutputStream();
            out.write(responseHeaders.getBytes(StandardCharsets.US_ASCII));
            out.write(payload);
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            socket.close();
        }
    }

    private static final class InMemorySharedPreferences implements SharedPreferences {
        private final Map<String, Object> map = new HashMap<>();

        @Override
        public Map<String, ?> getAll() {
            return new HashMap<>(map);
        }

        @Override
        public String getString(String key, String defValue) {
            Object val = map.get(key);
            return val instanceof String ? (String) val : defValue;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Set<String> getStringSet(String key, Set<String> defValues) {
            Object val = map.get(key);
            return val instanceof Set ? (Set<String>) val : defValues;
        }

        @Override
        public int getInt(String key, int defValue) {
            Object val = map.get(key);
            return val instanceof Integer ? (Integer) val : defValue;
        }

        @Override
        public long getLong(String key, long defValue) {
            Object val = map.get(key);
            return val instanceof Long ? (Long) val : defValue;
        }

        @Override
        public float getFloat(String key, float defValue) {
            Object val = map.get(key);
            return val instanceof Float ? (Float) val : defValue;
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            Object val = map.get(key);
            return val instanceof Boolean ? (Boolean) val : defValue;
        }

        @Override
        public boolean contains(String key) {
            return map.containsKey(key);
        }

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> pending = new HashMap<>();
                private boolean clearFirst;

                @Override
                public Editor putString(String key, String value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor putStringSet(String key, Set<String> values) {
                    pending.put(key, values);
                    return this;
                }

                @Override
                public Editor putInt(String key, int value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor putLong(String key, long value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor putFloat(String key, float value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor putBoolean(String key, boolean value) {
                    pending.put(key, value);
                    return this;
                }

                @Override
                public Editor remove(String key) {
                    pending.put(key, null);
                    return this;
                }

                @Override
                public Editor clear() {
                    clearFirst = true;
                    return this;
                }

                @Override
                public boolean commit() {
                    apply();
                    return true;
                }

                @Override
                public void apply() {
                    if (clearFirst) {
                        map.clear();
                    }
                    for (Map.Entry<String, Object> entry : pending.entrySet()) {
                        if (entry.getValue() == null) {
                            map.remove(entry.getKey());
                        } else {
                            map.put(entry.getKey(), entry.getValue());
                        }
                    }
                }
            };
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }
    }
}
