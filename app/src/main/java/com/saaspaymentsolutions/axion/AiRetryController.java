package com.saaspaymentsolutions.axion;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import android.util.Log;

/**
 * Controlador centralizado de retry para operações de IA.
 * Implementa política única de retry com:
 * - Limite global de 4 tentativas
 * - Backoff exponencial com jitter
 * - Respeito ao cabeçalho Retry-After
 * - Classificação de erros retriáveis vs permanentes
 */
public class AiRetryController {
    
    private static final String TAG = "AiRetryController";
    
    /** Limite global de tentativas por operação para falhas transitórias. */
    public static final int MAX_ATTEMPTS = 4;

    /** Limite estendido de espera automática quando o provedor aplica throttling por minuto (HTTP 429). */
    public static final int MAX_RATE_LIMIT_ATTEMPTS = 8;

    /** Delays-base por falha: ~2,5s, 6s, 12s e 24s antes do jitter. */
    private static final long[] BASE_DELAYS_MS = {2_500L, 6_000L, 12_000L, 24_000L};

    /** Delays-base para 429 quando a API não informar retryDelay explícito. */
    private static final long[] RATE_LIMIT_FALLBACK_DELAYS_MS = {15_000L, 30_000L, 45_000L, 60_000L};

    /** Delay mínimo após aplicar jitter (250ms). */
    private static final long MIN_DELAY_MS = 250L;

    /** Delay máximo permitido para backoff exponencial comum (60 segundos). */
    private static final long MAX_DELAY_MS = 60_000L;

    /** Delay máximo honrado para janelas explícitas de reset RPM/TPM (120 segundos). */
    private static final long MAX_RATE_LIMIT_DELAY_MS = 120_000L;

    /** Porcentagem de jitter (20%). */
    private static final double JITTER_PERCENT = 0.20;

    private static final java.util.regex.Pattern GEMINI_RETRY_DELAY_JSON_PATTERN =
            java.util.regex.Pattern.compile("\"retryDelay\"\\s*:\\s*\"(\\d+(?:\\.\\d+)?)s\"");
    private static final java.util.regex.Pattern GEMINI_RETRY_IN_TEXT_PATTERN =
            java.util.regex.Pattern.compile("(?i)(?:please\\s+retry\\s+in|retry\\s+after)\\s+(\\d+(?:\\.\\d+)?)\\s*s");

    /**
     * Marcadores de erros determinísticos de request/schema. Repetir a mesma
     * chamada só repetiria a mesma rejeição, então nunca são retriáveis —
     * mesmo quando o status HTTP bruto seria retriável (ex.: um 5xx que na
     * verdade é um erro de validação de declaração de ferramenta).
     */
    private static final String[] DETERMINISTIC_ERROR_MARKERS = {
            "invalid_argument",
            "invalid tool declaration",
            "schema validation",
            "validation error",
            "malformed request",
            "unknown field",
            "unknown name",
            "cannot find field",
            "invalid_request_error",
            "unsupported field",
    };

    /**
     * Resultado da avaliação de retry.
     */
    public static class RetryDecision {
        private final boolean shouldRetry;
        private final long delayMillis;
        private final String reason;
        private final int maxAttempts;

        private RetryDecision(boolean shouldRetry, long delayMillis,
                              @NonNull String reason, int maxAttempts) {
            this.shouldRetry = shouldRetry;
            this.delayMillis = delayMillis;
            this.reason = reason;
            this.maxAttempts = maxAttempts;
        }

        public boolean shouldRetry() {
            return shouldRetry;
        }

        public long getDelayMillis() {
            return delayMillis;
        }

        @NonNull
        public String getReason() {
            return reason;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        @NonNull
        public static RetryDecision retry(long delayMillis, @NonNull String reason) {
            return retry(delayMillis, reason, MAX_ATTEMPTS);
        }

        @NonNull
        public static RetryDecision retry(long delayMillis, @NonNull String reason, int maxAttempts) {
            return new RetryDecision(true, delayMillis, reason, Math.max(1, maxAttempts));
        }

        @NonNull
        public static RetryDecision noRetry(@NonNull String reason) {
            return new RetryDecision(false, 0, reason, MAX_ATTEMPTS);
        }
    }

    /**
     * Determina se uma operação deve ser retriada com base no erro e tentativa atual.
     * 
     * @param attemptNumber tentativa atual (1-indexed, primeira tentativa = 1)
     * @param statusCode código HTTP de status, ou -1 para erros não-HTTP
     * @param errorBody corpo da resposta de erro
     * @param retryAfterSeconds valor do cabeçalho Retry-After ou retryDelay em segundos, ou -1 se ausente
     * @param isNetworkError true se for erro de rede (IOException)
     * @return decisão de retry com delay calculado
     */
    @NonNull
    public RetryDecision shouldRetry(int attemptNumber, int statusCode, 
                                     @Nullable String errorBody, long retryAfterSeconds,
                                     boolean isNetworkError) {
        // Validar número da tentativa
        if (attemptNumber < 1) {
            attemptNumber = 1;
        }

        if (statusCode == 429 && isPermanentQuotaError(errorBody)) {
            return RetryDecision.noRetry("Cota diária ou saldo do provedor esgotado");
        }

        int effectiveMaxAttempts = statusCode == 429 ? MAX_RATE_LIMIT_ATTEMPTS : MAX_ATTEMPTS;

        // Limite global de tentativas
        if (attemptNumber >= effectiveMaxAttempts) {
            return RetryDecision.noRetry("Limite global de tentativas atingido (" + effectiveMaxAttempts + ")");
        }

        // Erros determinísticos (400 / INVALID_ARGUMENT / schema inválido /
        // campo desconhecido / malformed request) não melhoram ao repetir.
        if (isDeterministicRequestError(statusCode, errorBody)) {
            return RetryDecision.noRetry("Erro determinístico de request/schema do provider");
        }

        // Classificar se o erro permite retry
        if (statusCode > 0) {
            // Erro HTTP
            if (!isRetriableHttpStatus(statusCode)) {
                return RetryDecision.noRetry("Erro HTTP não retriável: " + statusCode);
            }
        } else if (isNetworkError) {
            // Erro de rede é retriável
            Log.d(TAG, "Erro de rede detectado - permitindo retry");
        } else {
            // Erro desconhecido - não retrier
            return RetryDecision.noRetry("Tipo de erro desconhecido");
        }
        
        // Calcular delay
        long delayMs = calculateDelay(attemptNumber, statusCode, retryAfterSeconds);
        
        String reason = statusCode == 429 
                ? "Rate limit - aguardando " + ((delayMs + 999L) / 1000L) + "s"
                : "Erro temporário - tentativa " + (attemptNumber + 1) + " de " + effectiveMaxAttempts;
        
        Log.d(TAG, "Retry aprovado: tentativa " + attemptNumber + ", delay " + delayMs + "ms, razão: " + reason);
        
        return RetryDecision.retry(delayMs, reason, effectiveMaxAttempts);
    }

    /**
     * Verifica se um código HTTP é retriável.
     */
    private boolean isRetriableHttpStatus(int statusCode) {
        // 408: Request Timeout
        // 429: Too Many Requests  
        // 500: Internal Server Error
        // 502: Bad Gateway
        // 503: Service Unavailable
        // 504: Gateway Timeout
        return statusCode == 408
                || statusCode == 429
                || statusCode == 500
                || statusCode == 502
                || statusCode == 503
                || statusCode == 504;
    }

    /**
     * Erro determinístico de request/schema: 400 ou um corpo que declare
     * INVALID_ARGUMENT, declaração de ferramenta inválida, erro de validação
     * de schema, malformed request ou campo desconhecido. Repetir a mesma
     * chamada reproduziria exatamente a mesma rejeição.
     */
    private boolean isDeterministicRequestError(int statusCode, @Nullable String errorBody) {
        if (statusCode == 400) {
            return true;
        }
        if (errorBody == null || errorBody.trim().isEmpty()) {
            return false;
        }
        String lower = errorBody.toLowerCase(java.util.Locale.ROOT);
        for (String marker : DETERMINISTIC_ERROR_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    static boolean isPermanentQuotaError(@Nullable String errorBody) {
        if (errorBody == null || errorBody.trim().isEmpty()) {
            return false;
        }
        String lower = errorBody.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("limit: 0")
                || lower.contains("limit:0")
                || lower.contains("requests per day")
                || lower.contains("requestsperday")
                || lower.contains("per_day")
                || lower.contains("insufficient_quota")
                || lower.contains("credit balance")
                || lower.contains("billing is not enabled")
                || lower.contains("billing account")) {
            return true;
        }
        boolean hasMinuteOrDelayHint = lower.contains("per minute")
                || lower.contains("rpm")
                || lower.contains("tpm")
                || lower.contains("rate_limit")
                || lower.contains("retrydelay")
                || lower.contains("please retry in")
                || parseRetryDelayFromBody(errorBody) > 0;
        return !hasMinuteOrDelayHint && lower.contains("quota exceeded");
    }

    /**
     * Resolve o tempo de espera em segundos combinando o cabeçalho Retry-After
     * e os campos retryDelay / "Please retry in Xs" retornados no JSON do Gemini.
     */
    public static long resolveRetryAfterSeconds(@Nullable String retryAfterHeader,
                                                @Nullable String errorBody) {
        long fromHeader = parseRetryAfter(retryAfterHeader);
        if (fromHeader > 0) {
            return Math.min(fromHeader + 1L, MAX_RATE_LIMIT_DELAY_MS / 1000L);
        }
        return parseRetryDelayFromBody(errorBody);
    }

    static long parseRetryDelayFromBody(@Nullable String errorBody) {
        if (errorBody == null || errorBody.trim().isEmpty()) {
            return -1L;
        }
        java.util.regex.Matcher jsonMatcher = GEMINI_RETRY_DELAY_JSON_PATTERN.matcher(errorBody);
        if (jsonMatcher.find()) {
            long parsed = parseCeilSecondsWithBuffer(jsonMatcher.group(1));
            if (parsed > 0) {
                return parsed;
            }
        }
        java.util.regex.Matcher textMatcher = GEMINI_RETRY_IN_TEXT_PATTERN.matcher(errorBody);
        if (textMatcher.find()) {
            long parsed = parseCeilSecondsWithBuffer(textMatcher.group(1));
            if (parsed > 0) {
                return parsed;
            }
        }
        return -1L;
    }

    private static long parseCeilSecondsWithBuffer(@Nullable String rawSeconds) {
        if (rawSeconds == null || rawSeconds.trim().isEmpty()) {
            return -1L;
        }
        try {
            double seconds = Double.parseDouble(rawSeconds.trim());
            if (seconds <= 0) {
                return -1L;
            }
            long rounded = (long) Math.ceil(seconds) + 1L;
            return Math.min(rounded, MAX_RATE_LIMIT_DELAY_MS / 1000L);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    /**
     * Calcula o delay para a próxima tentativa usando backoff exponencial com jitter.
     *
     * @param attemptNumber tentativa atual (1-indexed)
     * @param statusCode código HTTP (ex.: 429) ou -1 para rede
     * @param retryAfterSeconds valor resolvido em segundos, ou -1 se ausente
     * @return delay em milissegundos
     */
    private long calculateDelay(int attemptNumber, int statusCode, long retryAfterSeconds) {
        long delayMs;

        // Se Retry-After ou retryDelay foi fornecido, usá-lo como prioridade
        if (retryAfterSeconds > 0) {
            long cap = statusCode == 429 ? MAX_RATE_LIMIT_DELAY_MS : MAX_DELAY_MS;
            delayMs = Math.min(retryAfterSeconds * 1000L, cap);
            Log.d(TAG, "Usando Retry-After/retryDelay: " + retryAfterSeconds + "s = " + delayMs + "ms");
            return delayMs;
        }

        long[] delays = statusCode == 429 ? RATE_LIMIT_FALLBACK_DELAYS_MS : BASE_DELAYS_MS;
        int index = Math.max(0, Math.min(attemptNumber - 1, delays.length - 1));
        long baseDelay = Math.min(delays[index], MAX_DELAY_MS);
        
        // Aplicar jitter (±20%)
        // Exemplo: se baseDelay = 4000ms, jitter varia de -800ms a +800ms
        double jitterRange = baseDelay * JITTER_PERCENT;
        double jitter = jitterRange * (Math.random() * 2.0 - 1.0);
        
        delayMs = (long) (baseDelay + jitter);
        
        // Garantir delay mínimo
        delayMs = Math.max(delayMs, MIN_DELAY_MS);
        
        Log.d(TAG, "Backoff calculado: tentativa " + attemptNumber 
                + ", base=" + baseDelay + "ms, jitter=" + (long)jitter + "ms, final=" + delayMs + "ms");
        
        return delayMs;
    }

    /**
     * Extrai o valor do cabeçalho Retry-After em segundos.
     * Suporta formato numérico (segundos) e formato HTTP-date.
     * 
     * @param retryAfterHeader valor do cabeçalho
     * @return segundos para aguardar, ou -1 se inválido/ausente
     */
    public static long parseRetryAfter(@Nullable String retryAfterHeader) {
        if (retryAfterHeader == null || retryAfterHeader.trim().isEmpty()) {
            return -1;
        }
        
        String value = retryAfterHeader.trim();
        
        try {
            // Tentar formato numérico (segundos)
            long seconds = Long.parseLong(value);
            return Math.min(seconds, MAX_RATE_LIMIT_DELAY_MS / 1000L);
        } catch (NumberFormatException notNumeric) {
            // Tentar formato HTTP-date
            try {
                java.util.Date date = new java.text.SimpleDateFormat(
                        "EEE, dd MMM yyyy HH:mm:ss zzz", 
                        java.util.Locale.US).parse(value);
                if (date != null) {
                    long deltaMs = date.getTime() - System.currentTimeMillis();
                    if (deltaMs > 0) {
                        long seconds = deltaMs / 1000L;
                        return Math.min(seconds, MAX_RATE_LIMIT_DELAY_MS / 1000L);
                    }
                }
            } catch (Exception parseError) {
                Log.w(TAG, "Não foi possível parsear Retry-After: " + value, parseError);
            }
        }
        
        return -1;
    }
}
