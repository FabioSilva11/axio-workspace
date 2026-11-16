package com.saaspaymentsolutions.axion.port;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import com.saaspaymentsolutions.axion.BuildConfig;

/** Built-in Gemini configuration with Gradle-provided credentials and curated model rules. */
public final class BuiltInGeminiConfig {

    public static final String PROVIDER_ID = "gemini";
    public static final String PROVIDER_LABEL = "Gemini";
    public static final String BASE_URL = "https://generativelanguage.googleapis.com/v1beta";

    /** Available Gemini API keys for automatic failover, supplied via local Gradle config. */
    public static final List<String> API_KEYS = parseApiKeys(BuildConfig.GEMINI_API_KEYS);

    /** Primary developer API key kept for backwards compatibility. */
    public static final String API_KEY = API_KEYS.isEmpty() ? "" : API_KEYS.get(0);
    public static final String DEFAULT_MODEL = "gemini-4-hydrogen";

    private static final Object POOL_LOCK = new Object();
    private static int currentKeyIndex = 0;
    private static final long[] keyCooldownUntilMs = new long[API_KEYS.size()];
    private static final int[] keyConsecutiveFailures = new int[API_KEYS.size()];

    public static final List<String> FALLBACK_MODELS = Collections.unmodifiableList(Arrays.asList(
            "gemini-4-hydrogen",
            "gemini-4-carbon",
            "gemini-4-argon",
            "gemini-3.8-flash",
            "gemini-3.7-flash",
            "gemini-3.6-flash",
            "gemini-3.5-flash",
            "gemini-3-flash-preview",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite",
            "gemini-3.1-pro-preview",
            "gemini-2.5-flash"
    ));

    private static final List<String> PRIORITY_ORDER = Arrays.asList(
            "gemini-4-hydrogen",
            "gemini-4-carbon",
            "gemini-4-argon",
            "gemini-3.8-flash",
            "gemini-3.7-flash",
            "gemini-3.6-flash",
            "gemini-3.5-flash",
            "gemini-3-flash-preview",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite",
            "gemini-3.1-pro-preview",
            "gemini-2.5-flash"
    );

    private BuiltInGeminiConfig() {
    }

    /** Number of built-in Gemini API keys in the failover pool. */
    public static int getKeyCount() {
        return API_KEYS.size();
    }

    /** Returns the 0-based index of the currently active Gemini API key. */
    public static int getActiveKeyIndex() {
        synchronized (POOL_LOCK) {
            return currentKeyIndex;
        }
    }

    /**
     * Returns the currently active healthy Gemini API key from the pool.
     * If the current key is under cooldown (e.g. hit 429 quota limit),
     * advances to the next available healthy key.
     */
    public static String getActiveApiKey() {
        synchronized (POOL_LOCK) {
            if (API_KEYS.isEmpty()) {
                return "";
            }
            long now = System.currentTimeMillis();
            if (now >= keyCooldownUntilMs[currentKeyIndex]) {
                return API_KEYS.get(currentKeyIndex);
            }
            int size = API_KEYS.size();
            for (int i = 1; i < size; i++) {
                int candidateIdx = (currentKeyIndex + i) % size;
                if (now >= keyCooldownUntilMs[candidateIdx]) {
                    currentKeyIndex = candidateIdx;
                    return API_KEYS.get(currentKeyIndex);
                }
            }
            // All keys are under cooldown; pick the one with earliest expiration
            int earliestIdx = 0;
            long earliestTime = Long.MAX_VALUE;
            for (int i = 0; i < size; i++) {
                if (keyCooldownUntilMs[i] < earliestTime) {
                    earliestTime = keyCooldownUntilMs[i];
                    earliestIdx = i;
                }
            }
            currentKeyIndex = earliestIdx;
            return API_KEYS.get(currentKeyIndex);
        }
    }

    private static List<String> parseApiKeys(String rawKeys) {
        List<String> keys = new ArrayList<>();
        if (rawKeys != null) {
            for (String key : rawKeys.split(",")) {
                String trimmed = key.trim();
                if (!trimmed.isEmpty() && !keys.contains(trimmed)) {
                    keys.add(trimmed);
                }
            }
        }
        return Collections.unmodifiableList(keys);
    }

    /**
     * Returns the next candidate key from the pool that has not yet been attempted
     * in the current request flow.
     */
    public static String getNextAlternativeKey(String currentKey, Set<String> alreadyTriedKeys) {
        synchronized (POOL_LOCK) {
            long now = System.currentTimeMillis();
            int size = API_KEYS.size();
            String bestKeyInCooldown = null;
            long earliestCooldown = Long.MAX_VALUE;

            int startIdx = API_KEYS.indexOf(currentKey);
            if (startIdx < 0) startIdx = currentKeyIndex;
            for (int i = 1; i < size; i++) {
                int candidateIdx = (startIdx + i) % size;
                String candidate = API_KEYS.get(candidateIdx);
                if (candidate.equals(currentKey)) {
                    continue;
                }
                if (alreadyTriedKeys != null && alreadyTriedKeys.contains(candidate)) {
                    continue;
                }
                if (now >= keyCooldownUntilMs[candidateIdx]) {
                    return candidate;
                }
                if (keyCooldownUntilMs[candidateIdx] < earliestCooldown) {
                    earliestCooldown = keyCooldownUntilMs[candidateIdx];
                    bestKeyInCooldown = candidate;
                }
            }
            return bestKeyInCooldown;
        }
    }

    /**
     * Reports a failure on a specific Gemini API key, putting it in cooldown
     * and advancing the active key index.
     */
    public static void reportKeyFailure(String apiKey, int statusCode, String errorBody, long retryAfterSeconds) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return;
        }
        synchronized (POOL_LOCK) {
            int idx = API_KEYS.indexOf(apiKey.trim());
            if (idx < 0) {
                return;
            }
            long cooldownMs;
            if (statusCode == 429) {
                // Rate limit or quota exhaustion: minimum 60 seconds
                cooldownMs = retryAfterSeconds > 0 ? Math.max(retryAfterSeconds * 1000L, 60_000L) : 60_000L;
            } else if (statusCode == 401 || statusCode == 403) {
                // Authentication or project permission failure: 5 minutes
                cooldownMs = 300_000L;
            } else {
                // Network or transient server error: 15 seconds
                cooldownMs = 15_000L;
            }
            keyConsecutiveFailures[idx]++;
            keyCooldownUntilMs[idx] = System.currentTimeMillis() + cooldownMs;

            // Automatically advance to the next healthy key
            long now = System.currentTimeMillis();
            int size = API_KEYS.size();
            for (int i = 1; i < size; i++) {
                int nextCandidate = (idx + i) % size;
                if (now >= keyCooldownUntilMs[nextCandidate]) {
                    currentKeyIndex = nextCandidate;
                    return;
                }
            }
            currentKeyIndex = (idx + 1) % size;
        }
    }

    /**
     * Marks an API key as successful, clearing its cooldown and failure count,
     * and locking onto it as the active key.
     */
    public static void markKeySuccess(String apiKey) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return;
        }
        synchronized (POOL_LOCK) {
            int idx = API_KEYS.indexOf(apiKey.trim());
            if (idx >= 0) {
                keyCooldownUntilMs[idx] = 0L;
                keyConsecutiveFailures[idx] = 0;
                currentKeyIndex = idx;
            }
        }
    }

    /**
     * Determines whether an HTTP error status or response body indicates an API key
     * or quota failure that should trigger automatic failover to another key.
     */
    public static boolean isKeyFailure(int statusCode, String errorBody) {
        if (statusCode == 429 || statusCode == 401 || statusCode == 403) {
            return true;
        }
        if (statusCode == 400 && errorBody != null) {
            String lower = errorBody.toLowerCase(Locale.ROOT);
            return lower.contains("api_key") || lower.contains("apikey")
                    || lower.contains("quota") || lower.contains("resource_exhausted");
        }
        return false;
    }

    /** Redacts an API key for safe debug logging without exposing the raw secret. */
    public static String redactApiKey(String apiKey) {
        if (apiKey == null || apiKey.isEmpty()) {
            return "[REDACTED_EMPTY]";
        }
        int idx = API_KEYS.indexOf(apiKey);
        String label = idx >= 0 ? " (Key #" + (idx + 1) + ")" : "";
        if (apiKey.length() <= 10) {
            return "[REDACTED]" + label;
        }
        return apiKey.substring(0, 6) + "..." + apiKey.substring(apiKey.length() - 4) + label;
    }

    /** Resets the key pool for tests. */
    public static void resetPoolForTesting() {
        synchronized (POOL_LOCK) {
            currentKeyIndex = 0;
            Arrays.fill(keyCooldownUntilMs, 0L);
            Arrays.fill(keyConsecutiveFailures, 0);
        }
    }

    public static String normalizeModelId(String rawName) {
        String value = rawName == null ? "" : rawName.trim();
        if (value.startsWith("models/")) {
            value = value.substring("models/".length()).trim();
        }
        return value;
    }

    public static boolean isSupportedChatModel(String rawModelId) {
        String modelId = normalizeModelId(rawModelId);
        if (modelId.isEmpty()) {
            return false;
        }
        String lower = modelId.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("gemini-")) {
            return false;
        }
        // Exclude deprecated, free-tier-blocked, or non-chat specialized Gemini models
        if (lower.startsWith("gemini-2.0-")
                || lower.startsWith("gemini-1.")
                || lower.equals("gemini-2.5-pro")
                || lower.equals("gemini-2.5-flash-lite")
                || lower.equals("gemini-flash-latest")
                || lower.equals("gemini-pro-latest")
                || lower.startsWith("gemini-omni-")
                || lower.contains("-tts")
                || lower.contains("-image")
                || lower.contains("nano-banana")
                || lower.contains("lyria")
                || lower.contains("transcribe")
                || lower.contains("robotics")
                || lower.contains("computer-use")
                || lower.contains("deep-research")
                || lower.contains("embedding")
                || lower.contains("aqa")
                || lower.contains("imagen")
                || lower.contains("veo")) {
            return false;
        }
        return true;
    }

    public static List<String> mergeAndSortModels(List<String> fetchedModels) {
        Set<String> valid = new LinkedHashSet<>();
        if (fetchedModels != null) {
            for (String raw : fetchedModels) {
                String normalized = normalizeModelId(raw);
                if (isSupportedChatModel(normalized)) {
                    valid.add(normalized);
                }
            }
        }
        if (valid.isEmpty()) {
            valid.addAll(FALLBACK_MODELS);
        }
        List<String> ordered = new ArrayList<>();
        for (String preferred : PRIORITY_ORDER) {
            if (valid.remove(preferred)) {
                ordered.add(preferred);
            }
        }
        List<String> rest = new ArrayList<>(valid);
        Collections.sort(rest);
        ordered.addAll(rest);
        return Collections.unmodifiableList(ordered);
    }
}
