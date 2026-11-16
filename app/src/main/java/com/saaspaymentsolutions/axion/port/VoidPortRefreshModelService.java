package com.saaspaymentsolutions.axion.port;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import com.saaspaymentsolutions.axion.SslUtils;

/**
 * Android port of common/refreshModelService.ts for local model discovery.
 */
public final class VoidPortRefreshModelService {
    private static final long REFRESH_INTERVAL_MS = 5_000L;
    private static final String DEFAULT_USER_AGENT = "Axion/1.0";
    private static final OkHttpClient CLIENT = SslUtils.relaxedClientBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .addInterceptor(chain -> {
                Request original = chain.request();
                Request.Builder builder = original.newBuilder();
                if (original.header("User-Agent") == null) {
                    builder.header("User-Agent", DEFAULT_USER_AGENT);
                }
                if (original.header("Accept") == null) {
                    builder.header("Accept", "application/json");
                }
                return chain.proceed(builder.build());
            })
            .build();

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static boolean autoRefreshStarted = false;

    private VoidPortRefreshModelService() {
    }

    public enum RefreshState {
        INIT,
        REFRESHING,
        FINISHED,
        ERROR
    }

    public static final class RefreshResult {
        public final String providerId;
        public final RefreshState state;
        public final List<String> models;
        public final String error;

        RefreshResult(String providerId, RefreshState state, List<String> models, String error) {
            this.providerId = providerId == null ? "" : providerId;
            this.state = state == null ? RefreshState.INIT : state;
            this.models = models == null ? new ArrayList<>() : models;
            this.error = error == null ? "" : error;
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("providerId", providerId);
                obj.put("state", state.name().toLowerCase(java.util.Locale.US));
                obj.put("models", new JSONArray(models));
                obj.put("error", error);
            } catch (Exception ignored) {
            }
            return obj;
        }
    }

    public interface Listener {
        void onResult(RefreshResult result);
    }

    public static void startAutoRefresh(Context context) {
        if (context == null || autoRefreshStarted) {
            return;
        }
        autoRefreshStarted = true;
        Context appContext = context.getApplicationContext();
        MAIN.post(() -> scheduleAutoRefresh(appContext));
    }

    public static void refreshProviderAsync(Context context, String providerId, boolean enableProviderOnSuccess,
                                            Listener listener) {
        Context appContext = context == null ? null : context.getApplicationContext();
        new Thread(() -> {
            RefreshResult result = refreshProvider(appContext, providerId, enableProviderOnSuccess);
            if (listener != null) {
                MAIN.post(() -> listener.onResult(result));
            }
        }, "void-refresh-models-" + providerId).start();
    }

    public static RefreshResult refreshProvider(Context context, String providerId, boolean enableProviderOnSuccess) {
        if (context == null) {
            return new RefreshResult(providerId, RefreshState.ERROR, null, "Context unavailable.");
        }
        String normalizedProvider = BuiltInGeminiConfig.PROVIDER_ID;
        try {
            SharedPreferences prefs = VoidPortSettings.prefs(context);
            List<String> models = fetchModelsForProvider(prefs, normalizedProvider);
            VoidPortSettings.setProviderModels(prefs, normalizedProvider, models);
            if (enableProviderOnSuccess) {
                prefs.edit().putString(VoidPortSettings.PREF_CURRENT_PROVIDER, normalizedProvider).apply();
                VoidPortSettings.ensureValidCurrentSelection(prefs);
            }
            List<String> saved = VoidPortSettings.getProviderModels(prefs, normalizedProvider);
            return new RefreshResult(normalizedProvider, RefreshState.FINISHED, saved, "");
        } catch (Exception e) {
            return new RefreshResult(normalizedProvider, RefreshState.ERROR, null, e.getMessage());
        }
    }

    public static JSONArray refreshAll(Context context, boolean enableProviderOnSuccess) {
        JSONArray array = new JSONArray();
        array.put(refreshProvider(context, BuiltInGeminiConfig.PROVIDER_ID, enableProviderOnSuccess).toJson());
        return array;
    }

    private static void scheduleAutoRefresh(Context context) {
        SharedPreferences prefs = VoidPortSettings.prefs(context);
        if (prefs.getBoolean(VoidPortSettings.PREF_AUTO_REFRESH_MODELS, true)) {
            new Thread(() -> {
                refreshProvider(context, BuiltInGeminiConfig.PROVIDER_ID, true);
                MAIN.postDelayed(() -> scheduleAutoRefresh(context), REFRESH_INTERVAL_MS);
            }, "void-auto-refresh-models").start();
        } else {
            MAIN.postDelayed(() -> scheduleAutoRefresh(context), REFRESH_INTERVAL_MS);
        }
    }

    private static final class HttpStatusException extends Exception {
        final int code;

        HttpStatusException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static List<String> fetchOllamaModels(OkHttpClient httpClient, String baseUrl,
                                                  VoidPortLlmMessage.ProviderConfig config) throws Exception {
        String url = ollamaTagsUrl(baseUrl);
        Request.Builder request = new Request.Builder().url(url).get();
        if (config != null && config.apiKey != null && !config.apiKey.trim().isEmpty()) {
            request.header("Authorization", "Bearer " + config.apiKey.trim());
        }
        applyExtraHeaders(request, config != null ? config.extraHeaders : null);
        JSONObject json = fetchJsonObject(httpClient, request.build());
        return extractModelsFromJsonObject(json);
    }

    static List<String> fetchGeminiModels(OkHttpClient httpClient,
                                          VoidPortLlmMessage.ProviderConfig config) throws Exception {
        if (config == null || config.apiKey == null || config.apiKey.trim().isEmpty()) {
            throw new Exception("Chave da API Gemini não configurada");
        }
        String base = stripKnownModelEndpointSuffixes(config.baseUrl);
        Set<String> names = new LinkedHashSet<>();
        String pageToken = "";
        int pages = 0;
        do {
            StringBuilder url = new StringBuilder(base).append("/models?pageSize=1000");
            if (!pageToken.isEmpty()) {
                url.append("&pageToken=").append(java.net.URLEncoder.encode(pageToken, "UTF-8"));
            }
            Request.Builder request = new Request.Builder()
                    .url(url.toString())
                    .header("x-goog-api-key", config.apiKey.trim())
                    .get();
            applyExtraHeaders(request, config.extraHeaders);
            JSONObject json;
            try {
                json = fetchJsonObject(httpClient, request.build());
            } catch (HttpStatusException e) {
                boolean isGoogleHost = base.toLowerCase(java.util.Locale.US).contains("googleapis.com");
                if (!isGoogleHost && (e.code == 401 || e.code == 403 || e.code == 404)) {
                    Request.Builder fallbackReq = new Request.Builder()
                            .url(modelListUrl(config.baseUrl))
                            .header("Authorization", "Bearer " + config.apiKey.trim())
                            .get();
                    applyExtraHeaders(fallbackReq, config.extraHeaders);
                    return fetchOpenAiCompatibleModels(httpClient, fallbackReq.build(), config.baseUrl);
                }
                throw e;
            }
            JSONArray models = json.optJSONArray("models");
            if (models != null) {
                for (int i = 0; i < models.length(); i++) {
                    JSONObject model = models.optJSONObject(i);
                    if (model == null) continue;
                    JSONArray methods = model.optJSONArray("supportedGenerationMethods");
                    boolean supported = methods == null;
                    for (int j = 0; methods != null && j < methods.length(); j++) {
                        String method = methods.optString(j, "");
                        if ("generateContent".equals(method)) {
                            supported = true;
                            break;
                        }
                    }
                    if (!supported) continue;
                    String name = BuiltInGeminiConfig.normalizeModelId(model.optString("name", ""));
                    if (name.isEmpty()) name = BuiltInGeminiConfig.normalizeModelId(model.optString("id", ""));
                    if (BuiltInGeminiConfig.isSupportedChatModel(name)) names.add(name);
                }
            } else if (json.has("data")) {
                names.addAll(extractModelsFromJsonObject(json));
                break;
            }
            pageToken = json.optString("nextPageToken", "").trim();
            pages++;
        } while (!pageToken.isEmpty() && pages < 10);
        return BuiltInGeminiConfig.mergeAndSortModels(new ArrayList<>(names));
    }

    static List<String> fetchModelsForProvider(SharedPreferences prefs, String providerId) throws Exception {
        OkHttpClient httpClient = clientForProvider(prefs, BuiltInGeminiConfig.PROVIDER_ID);
        Set<String> triedKeys = new LinkedHashSet<>();
        Exception lastException = null;
        for (int i = 0; i < BuiltInGeminiConfig.getKeyCount(); i++) {
            String activeKey = BuiltInGeminiConfig.getNextAlternativeKey("", triedKeys);
            if (activeKey == null) {
                break;
            }
            triedKeys.add(activeKey);
            VoidPortLlmMessage.ProviderConfig config = new VoidPortLlmMessage.ProviderConfig(
                    BuiltInGeminiConfig.PROVIDER_ID,
                    VoidPortLlmMessage.ProviderFamily.GEMINI,
                    BuiltInGeminiConfig.BASE_URL,
                    activeKey,
                    null,
                    true
            );
            try {
                List<String> models = fetchGeminiModels(httpClient, config);
                BuiltInGeminiConfig.markKeySuccess(activeKey);
                return models;
            } catch (Exception error) {
                lastException = error;
                BuiltInGeminiConfig.reportKeyFailure(activeKey, -1, error.getMessage(), 0L);
            }
        }
        if (lastException != null) {
            android.util.Log.w("VoidPortRefreshModel", "Failed to fetch models with all Gemini keys, using fallback models: "
                    + lastException.getMessage());
        }
        return BuiltInGeminiConfig.FALLBACK_MODELS;
    }

    private static List<String> fetchOpenAiCompatibleModels(OkHttpClient httpClient, Request request,
                                                            String configuredBaseUrl) throws Exception {
        String body;
        try (Response response = httpClient.newCall(request).execute()) {
            body = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                if (response.code() == 404 && isGitHubModelsHost(configuredBaseUrl)
                        && !request.url().toString().contains("/catalog/models")) {
                    Request catalogReq = request.newBuilder()
                            .url("https://models.github.ai/catalog/models")
                            .build();
                    return fetchOpenAiCompatibleModels(httpClient, catalogReq, configuredBaseUrl);
                }
                throw new HttpStatusException(response.code(), buildHttpErrorMessage(response.code(), body));
            }
        }
        String trimmed = body == null ? "" : body.trim();
        if ("OK".equalsIgnoreCase(trimmed)) {
            if (isGitHubModelsHost(configuredBaseUrl)
                    && !request.url().toString().contains("/catalog/models")) {
                Request catalogReq = request.newBuilder()
                        .url("https://models.github.ai/catalog/models")
                        .build();
                return fetchOpenAiCompatibleModels(httpClient, catalogReq, configuredBaseUrl);
            }
            throw new Exception("O endpoint respondeu 'OK' sem lista JSON de modelos; adicione os modelos manualmente.");
        }
        return parseModelListResponse(trimmed);
    }

    static List<String> parseModelListResponse(String body) throws Exception {
        if (body == null || body.trim().isEmpty()) {
            throw new Exception("Resposta vazia do endpoint de modelos");
        }
        Object parsed;
        try {
            parsed = new org.json.JSONTokener(body.trim()).nextValue();
        } catch (Exception e) {
            throw new Exception("Resposta inválida (não JSON) do endpoint de modelos: " + previewSnippet(body));
        }
        if (parsed instanceof JSONObject) {
            return extractModelsFromJsonObject((JSONObject) parsed);
        }
        if (parsed instanceof JSONArray) {
            return extractModelsFromJsonArray((JSONArray) parsed);
        }
        throw new Exception("Formato inesperado na lista de modelos: " + previewSnippet(body));
    }

    private static List<String> extractModelsFromJsonObject(JSONObject json) throws Exception {
        Set<String> names = new LinkedHashSet<>();
        JSONArray data = json.optJSONArray("data");
        if (data != null) {
            names.addAll(extractModelsFromJsonArray(data));
        }
        JSONArray models = json.optJSONArray("models");
        if (models != null) {
            names.addAll(extractModelsFromJsonArray(models));
        }
        if (names.isEmpty()) {
            String err = extractJsonErrorDetail(json);
            if (!err.isEmpty()) {
                throw new Exception(err);
            }
        }
        return new ArrayList<>(names);
    }

    private static List<String> extractModelsFromJsonArray(JSONArray array) {
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; array != null && i < array.length(); i++) {
            Object item = array.opt(i);
            if (item instanceof JSONObject) {
                JSONObject model = (JSONObject) item;
                String id = normalizeModelName(model.optString("id", ""));
                if (id.isEmpty()) id = normalizeModelName(model.optString("name", ""));
                if (id.isEmpty()) id = normalizeModelName(model.optString("model", ""));
                if (!id.isEmpty()) names.add(id);
            } else if (item instanceof String) {
                String id = normalizeModelName((String) item);
                if (!id.isEmpty()) names.add(id);
            }
        }
        return new ArrayList<>(names);
    }

    private static JSONObject fetchJsonObject(OkHttpClient httpClient, Request request) throws Exception {
        try (Response response = httpClient.newCall(request).execute()) {
            String body = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throw new HttpStatusException(response.code(), buildHttpErrorMessage(response.code(), body));
            }
            Object parsed;
            try {
                parsed = new org.json.JSONTokener(body.trim()).nextValue();
            } catch (Exception e) {
                throw new Exception("Resposta inválida (não JSON): " + previewSnippet(body));
            }
            if (!(parsed instanceof JSONObject)) {
                throw new Exception("Resposta inesperada (esperado objeto JSON): " + previewSnippet(body));
            }
            return (JSONObject) parsed;
        }
    }

    private static Request buildModelListRequest(String url,
                                                 VoidPortLlmMessage.ProviderFamily family,
                                                 VoidPortLlmMessage.ProviderConfig config) {
        Request.Builder request = new Request.Builder().url(url).get();
        String apiKey = config != null && config.apiKey != null ? config.apiKey.trim() : "";
        if (!apiKey.isEmpty() && family == VoidPortLlmMessage.ProviderFamily.ANTHROPIC) {
            request.header("x-api-key", apiKey);
            request.header("anthropic-version", "2023-06-01");
        } else if (!apiKey.isEmpty() && family == VoidPortLlmMessage.ProviderFamily.GEMINI
                && url.toLowerCase(java.util.Locale.US).contains("googleapis.com")) {
            request.header("x-goog-api-key", apiKey);
        } else if (!apiKey.isEmpty()) {
            request.header("Authorization", "Bearer " + apiKey);
        }
        applyExtraHeaders(request, config != null ? config.extraHeaders : null);
        return request.build();
    }

    private static void applyExtraHeaders(Request.Builder builder, JSONObject extraHeaders) {
        if (extraHeaders == null || extraHeaders.length() == 0) {
            return;
        }
        java.util.Iterator<String> keys = extraHeaders.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key == null || key.trim().isEmpty()) continue;
            String value = extraHeaders.optString(key, "").trim();
            if (!value.isEmpty()) {
                builder.header(key.trim(), value);
            }
        }
    }

    private static OkHttpClient clientForProvider(SharedPreferences prefs, String providerId) {
        if (prefs == null) {
            return CLIENT;
        }
        boolean enabled = prefs.getBoolean("provider_proxy_enabled_" + providerId,
                prefs.getBoolean("proxy_enabled", false));
        String host = prefs.getString("provider_proxy_host_" + providerId,
                prefs.getString("proxy_host", "")).trim();
        String portRaw = prefs.getString("provider_proxy_port_" + providerId,
                prefs.getString("proxy_port", "")).trim();
        if (!enabled || host.isEmpty() || portRaw.isEmpty()) {
            return CLIENT;
        }
        int port;
        try {
            port = Integer.parseInt(portRaw);
        } catch (NumberFormatException ignored) {
            return CLIENT;
        }
        if (port <= 0 || port > 65535) {
            return CLIENT;
        }
        String type = prefs.getString("provider_proxy_type_" + providerId,
                prefs.getString("proxy_type", "http")).trim().toLowerCase(java.util.Locale.US);
        java.net.Proxy.Type proxyType = "socks5".equals(type) ? java.net.Proxy.Type.SOCKS : java.net.Proxy.Type.HTTP;
        OkHttpClient.Builder builder = CLIENT.newBuilder()
                .proxy(new java.net.Proxy(proxyType, new java.net.InetSocketAddress(host, port)));
        String username = prefs.getString("provider_proxy_username_" + providerId,
                prefs.getString("proxy_username", "")).trim();
        String password = prefs.getString("provider_proxy_password_" + providerId,
                prefs.getString("proxy_password", ""));
        if (!username.isEmpty() && proxyType == java.net.Proxy.Type.HTTP) {
            builder.proxyAuthenticator((route, response) -> response.request().newBuilder()
                    .header("Proxy-Authorization", okhttp3.Credentials.basic(username, password))
                    .build());
        }
        return builder.build();
    }

    private static String resolveConfiguredRawBaseUrl(SharedPreferences prefs, String providerId,
                                                      VoidPortLlmMessage.ProviderConfig config) {
        if (prefs != null && providerId != null) {
            JSONArray configs = VoidPortSettings.readProviderConfigs(prefs);
            for (int i = 0; i < configs.length(); i++) {
                JSONObject item = configs.optJSONObject(i);
                if (item != null && providerId.equals(item.optString("id", "").trim())) {
                    String configured = trimTrailingSlash(item.optString("baseUrl", ""));
                    if (!configured.isEmpty()) {
                        return configured;
                    }
                }
            }
            if ("ollama".equals(providerId)) {
                String legacy = trimTrailingSlash(endpoint(prefs, "local_provider_ollama_url", ""));
                if (!legacy.isEmpty()) {
                    return legacy;
                }
            }
        }
        return config != null && config.baseUrl != null ? trimTrailingSlash(config.baseUrl) : "";
    }

    private static boolean isOllamaProvider(SharedPreferences prefs, String providerId) {
        if ("ollama".equals(providerId)) {
            return true;
        }
        if (prefs == null || providerId == null) {
            return false;
        }
        JSONArray configs = VoidPortSettings.readProviderConfigs(prefs);
        for (int i = 0; i < configs.length(); i++) {
            JSONObject item = configs.optJSONObject(i);
            if (item != null && providerId.equals(item.optString("id", "").trim())) {
                return "ollama".equals(VoidPortSettings.providerType(item));
            }
        }
        return false;
    }

    private static boolean isOllamaNativeTagsEndpoint(String rawBaseUrl) {
        String lower = rawBaseUrl == null ? "" : rawBaseUrl.trim().toLowerCase(java.util.Locale.US);
        if (lower.isEmpty()) return true;
        if (lower.contains("/v1") || lower.contains("/chat/completions") || lower.contains("/responses")
                || lower.contains("/openai")) {
            return false;
        }
        return true;
    }

    private static String ollamaTagsUrl(String baseUrl) {
        String trimmed = stripKnownModelEndpointSuffixes(baseUrl);
        if (trimmed.endsWith("/api/tags")) {
            return trimmed;
        }
        if (trimmed.endsWith("/api")) {
            return trimmed + "/tags";
        }
        return trimmed + "/api/tags";
    }

    private static boolean looksLikeOpenAiEndpoint(String url) {
        return VoidPortLlmMessage.looksLikeOpenAiCompatibleEndpoint(url);
    }

    private static boolean isGitHubModelsHost(String url) {
        return url != null && url.toLowerCase(java.util.Locale.US).contains("models.github.ai");
    }

    private static String normalizeModelName(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.startsWith("models/")) {
            trimmed = trimmed.substring("models/".length());
        }
        return trimmed;
    }

    private static String buildHttpErrorMessage(int code, String body) {
        String detail = "";
        if (body != null && !body.trim().isEmpty()) {
            try {
                Object parsed = new org.json.JSONTokener(body.trim()).nextValue();
                if (parsed instanceof JSONObject) {
                    detail = extractJsonErrorDetail((JSONObject) parsed);
                }
            } catch (Exception ignored) {
            }
            if (detail.isEmpty()) {
                detail = previewSnippet(body);
            }
        }
        return "HTTP " + code + (detail.isEmpty() ? "" : ": " + detail);
    }

    private static String extractJsonErrorDetail(JSONObject parsed) {
        if (parsed == null) return "";
        Object errObj = parsed.opt("error");
        if (errObj instanceof JSONObject) {
            String msg = ((JSONObject) errObj).optString("message", "").trim();
            if (!msg.isEmpty()) return msg;
            String code = ((JSONObject) errObj).optString("code", "").trim();
            if (!code.isEmpty()) return code;
        } else if (errObj instanceof String && !((String) errObj).trim().isEmpty()) {
            return ((String) errObj).trim();
        }
        String msg = parsed.optString("message", "").trim();
        if (!msg.isEmpty()) return msg;
        return parsed.optString("detail", "").trim();
    }

    private static String previewSnippet(String text) {
        if (text == null) return "";
        String flat = text.replaceAll("\\s+", " ").trim();
        if (flat.startsWith("<!DOCTYPE") || flat.startsWith("<html") || flat.startsWith("<HTML")) {
            return "HTML error page";
        }
        return flat.length() > 140 ? flat.substring(0, 140) + "..." : flat;
    }

    private static String endpoint(SharedPreferences prefs, String key, String fallback) {
        return prefs.getString(key, fallback).trim();
    }

    static String modelListUrl(String baseUrl) {
        String trimmed = stripKnownModelEndpointSuffixes(baseUrl);
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.endsWith("/models")) {
            return trimmed;
        }
        return trimmed + "/models";
    }

    private static String stripKnownModelEndpointSuffixes(String baseUrl) {
        String trimmed = trimTrailingSlash(baseUrl);
        if (trimmed.isEmpty()) {
            return "";
        }
        String[] suffixes = {
                ":streamGenerateContent",
                ":generateContent",
                "/chat/completions",
                "/responses",
                "/messages",
                "/api/chat",
                "/api/generate"
        };
        boolean changed;
        do {
            changed = false;
            for (String suffix : suffixes) {
                if (trimmed.endsWith(suffix)) {
                    trimmed = trimTrailingSlash(trimmed.substring(0, trimmed.length() - suffix.length()));
                    changed = true;
                }
            }
        } while (changed);
        return trimmed;
    }

    private static String trimTrailingSlash(String value) {
        String trimmed = value == null ? "" : value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String normalizeProvider(String providerId) {
        if (providerId == null) {
            return "";
        }
        return switch (providerId) {
            case "vLLM" -> "vllm";
            case "lmStudio" -> "lm_studio";
            default -> providerId;
        };
    }

}
