package com.perbillion.orchestrator.service;

import com.perbillion.orchestrator.dto.ForecastRequest;
import com.perbillion.orchestrator.dto.ForecastResponse;
import com.perbillion.orchestrator.model.Forecast;
import com.perbillion.orchestrator.repository.ForecastRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.PostConstruct;

/**
 * Runs the full life of a forecast, from the first saved record to the finished result.
 *
 * <p>The flow is deliberately split in two. {@link #createForecast} saves a pending
 * forecast and returns right away, while the heavy work happens later in
 * {@link #processForecast}: load the weekly series, save a snapshot of exactly what
 * was used, call the ML engine, then store its answer. Callers poll
 * {@link #getForecast} to watch the status move from pending to running to the
 * final state the ML engine reports, or to failed when any step breaks.
 *
 * <p>Capacity is small on purpose. One bounded worker thread and a short queue
 * (both tunable by environment, see below) keep a burst of requests from
 * overwhelming the ML engine, and a full queue fails the new forecast fast with
 * a clear retry message instead of letting it wait forever.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ForecastOrchestrationService {

    private final ForecastRepository forecastRepository;
    private final WebClient mlEngineClient;
    private final DataFetchService dataFetchService;
    // Bounded on purpose: AbortPolicy makes a full queue throw, and
    // processForecastAsync turns that throw into a failed forecast with a
    // retry message, rather than queueing work with no end in sight.
    // FORECAST_WORKERS sets both the core and maximum size, so the pool
    // never grows past the configured count, and FORECAST_QUEUE_SIZE
    // (default 8) caps how many forecasts may wait their turn.
    private final ExecutorService forecastExecutor = new ThreadPoolExecutor(
        envInt("FORECAST_WORKERS", 1),
        envInt("FORECAST_WORKERS", 1),
        0L,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(envInt("FORECAST_QUEUE_SIZE", 8)),
        runnable -> {
            Thread worker = new Thread(runnable, "forecast-worker");
            worker.setDaemon(true);
            return worker;
        },
        new ThreadPoolExecutor.AbortPolicy()
    );

    /**
     * Reads a positive integer setting from the environment.
     *
     * <p>A missing, unparsable, or non positive value quietly falls back to
     * {@code fallback} (values are clamped to at least 1), so a typo in
     * configuration can never size a pool or a timeout to zero.
     */
    private static int envInt(String name, int fallback) {
        try {
            return Math.max(1, Integer.parseInt(System.getenv().getOrDefault(name, String.valueOf(fallback))));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /**
     * Marks forecasts that were left pending or running by a previous run as failed.
     *
     * <p>Only forecasts older than the stale cutoff count (180 seconds by
     * default, set by FORECAST_STALE_AFTER_SECONDS). A younger forecast may
     * still belong to a live worker in another instance, so it is left alone.
     * Recovered forecasts point the user at the saved snapshot for a retry.
     */
    @PostConstruct
    void recoverInterruptedForecasts() {
        Instant cutoff = Instant.now().minusSeconds(envInt("FORECAST_STALE_AFTER_SECONDS", 180));
        List<Forecast> interrupted = forecastRepository.findByStatusInAndCreatedAtBefore(List.of("pending", "running"), cutoff);
        for (Forecast forecast : interrupted) {
            forecast.setStatus("failed");
            forecast.setErrorMessage("Forecast processing was interrupted. Retry from the saved snapshot when available.");
            forecast.setCompletedAt(Instant.now());
        }
        if (!interrupted.isEmpty()) {
            forecastRepository.saveAll(interrupted);
            log.warn("Marked {} interrupted forecasts as failed during recovery", interrupted.size());
        }
    }

    /**
     * Saves a new pending forecast and kicks off its processing.
     *
     * <p>The request metadata records what was actually asked for, including
     * whether the caller supplied its own data, because the saved record is
     * the only place that context survives once processing goes async.
     * Normally this returns the pending response at once. When
     * FORECAST_SYNCHRONOUS is true it processes inline and returns the
     * finished forecast instead, because request based Cloud Run only
     * allocates CPU while a request is active, so background work there
     * could be starved before it ever finishes.
     */
    public ForecastResponse createForecast(ForecastRequest request) {
        // Create forecast document
        Forecast forecast = new Forecast();
        forecast.setId(UUID.randomUUID().toString());
        forecast.setUserId(request.getUserId());
        forecast.setTicker(request.getTicker());
        forecast.setStatus("pending");
        forecast.setModelType(request.getModelType());
        forecast.setCreatedAt(Instant.now());
        Map<String, Object> requestMetadata = new LinkedHashMap<>();
        requestMetadata.put("requestedModel", request.getModelType());
        requestMetadata.put("forecastHorizon", request.getForecastHorizon());
        requestMetadata.put("sourceProvided", request.getData() != null && !request.getData().isEmpty());
        requestMetadata.put("frequency", "weekly");
        forecast.setRequestMetadata(requestMetadata);
        
        // Save initial forecast
        forecast = forecastRepository.save(forecast);
        
        final String forecastId = forecast.getId();
        if (Boolean.parseBoolean(System.getenv().getOrDefault("FORECAST_SYNCHRONOUS", "false"))) {
            // Request-based Cloud Run allocates CPU only while the request is active.
            processForecast(forecastId, request);
            return getForecast(forecastId);
        }
        processForecastAsync(forecastId, request);

        return mapToResponse(forecast);
    }

    // The one place queue pressure becomes visible: rejection here is not
    // a crash, it is the capacity limit doing its job, so the forecast is
    // closed out as failed with a message the user can act on.
    private void processForecastAsync(String forecastId, ForecastRequest request) {
        try {
            forecastExecutor.execute(() -> processForecast(forecastId, request));
        } catch (RejectedExecutionException error) {
            log.warn("Forecast queue is full; rejecting {}", forecastId);
            updateForecastStatus(forecastId, "failed", "Forecast capacity is temporarily full. Please retry later.");
        }
    }

    @PreDestroy
    void stopForecastWorkers() {
        forecastExecutor.shutdownNow();
    }

    /**
     * Does the real work for one forecast, in a fixed order.
     *
     * <p>First the status moves to running. Then the series is settled:
     * caller supplied data wins, otherwise the last two years of weekly
     * data are fetched. The exact series is saved as a snapshot before the
     * ML call, fingerprinted by {@link #snapshotId}, so a finished forecast
     * can always be traced back to the data that produced it. Finally the
     * ML engine answer is stored by {@link #updateForecastWithResults}.
     * Any failure along the way lands in the catch block, which marks the
     * forecast failed with the underlying message.
     */
    private void processForecast(String forecastId, ForecastRequest request) {
            try {
                // Update status
                updateForecastStatus(forecastId, "running");
                
                // Fetch historical data if not provided
                List<List<Object>> data = request.getData();
                if (data == null || data.isEmpty()) {
                    log.info("Fetching historical data for ticker: {}", request.getTicker());
                    // Fetch last 2 years of weekly data
                    java.time.LocalDate endDate = java.time.LocalDate.now();
                    java.time.LocalDate startDate = endDate.minusYears(2);
                    data = dataFetchService.fetchHistoricalData(request.getTicker(), startDate, endDate);
                    
                    if (data == null || data.isEmpty()) {
                        throw new RuntimeException("No historical data available for ticker: " + request.getTicker());
                    }
                }

                Forecast sourceForecast = forecastRepository.findById(forecastId)
                    .orElseThrow(() -> new RuntimeException("Forecast not found: " + forecastId));
                Map<String, Object> snapshot = new LinkedHashMap<>();
                snapshot.put("series", data);
                snapshot.put("frequency", "weekly");
                snapshot.put("observationCount", data.size());
                snapshot.put("sourceSnapshotId", snapshotId(data));
                if (!data.isEmpty() && !data.get(data.size() - 1).isEmpty()) {
                    snapshot.put("sourceCutoff", String.valueOf(data.get(data.size() - 1).get(0)));
                }
                sourceForecast.setHistoricalData(snapshot);
                forecastRepository.save(sourceForecast);
                
                // Call ML engine
                Map<String, Object> mlRequest = buildMlRequest(request, data);
                
                Map<String, Object> mlResponse = mlEngineClient
                    .post()
                    .uri("/api/forecast")
                    .bodyValue(mlRequest)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
                
                // Update forecast with results
                updateForecastWithResults(forecastId, mlResponse);
                
            } catch (Exception e) {
                log.error("Forecast processing failed: {}", e.getMessage(), e);
                updateForecastStatus(forecastId, "failed", e.getMessage());
            }
    }

    // Translates the public request into the ML engine wire format. The
    // snake case keys are the engine contract, not a style choice, and the
    // two optional sections are sent only when the caller provided them,
    // so the engine can tell an absent section from an empty one.
    private Map<String, Object> buildMlRequest(ForecastRequest request, List<List<Object>> data) {
        Map<String, Object> mlRequest = new HashMap<>();
        mlRequest.put("ticker", request.getTicker());
        mlRequest.put("data", data);
        mlRequest.put("forecast_horizon", request.getForecastHorizon());
        mlRequest.put("model_type", request.getModelType());
        
        if (request.getExogenousData() != null) {
            mlRequest.put("exogenous_data", request.getExogenousData());
        }
        
        if (request.getAdvancedConfig() != null) {
            mlRequest.put("advanced_config", request.getAdvancedConfig());
        }
        
        return mlRequest;
    }

    private void updateForecastStatus(String forecastId, String status) {
        updateForecastStatus(forecastId, status, null);
    }

    private void updateForecastStatus(String forecastId, String status, String errorMessage) {
        Forecast forecast = forecastRepository.findById(forecastId)
            .orElseThrow(() -> new RuntimeException("Forecast not found: " + forecastId));
        
        forecast.setStatus(status);
        if (errorMessage != null) {
            forecast.setErrorMessage(errorMessage);
        }
        
        if ("completed".equals(status) || "failed".equals(status)) {
            forecast.setCompletedAt(Instant.now());
        }
        
        forecastRepository.save(forecast);
    }

    /**
     * Stores the ML engine answer on the forecast record.
     *
     * <p>A null response is a normal failure, not an exception: the
     * forecast is marked failed with a clear message. A real response is
     * sanitized for Mongo first (see {@link #sanitizeForMongo}), then read
     * field by field, with each section copied only when it arrived in the
     * expected shape. The final status comes from the engine itself, and
     * anything it does not report stays as failed.
     */
    @SuppressWarnings("unchecked")
    private void updateForecastWithResults(String forecastId, Map<String, Object> mlResponse) {
        Forecast forecast = forecastRepository.findById(forecastId)
            .orElseThrow(() -> new RuntimeException("Forecast not found: " + forecastId));

        if (mlResponse == null) {
            forecast.setStatus("failed");
            forecast.setErrorMessage("ML engine returned no response. Please try again.");
            forecast.setCompletedAt(Instant.now());
            forecastRepository.save(forecast);
            return;
        }

        Map<String, Object> sanitizedResponse = sanitizeForMongo(mlResponse);

        Object statusObj = sanitizedResponse.get("status");
        String status = statusObj != null ? statusObj.toString() : "failed";
        forecast.setStatus(status);

        Object modelTypeObj = sanitizedResponse.get("model_type");
        if (modelTypeObj != null) {
            forecast.setModelType(modelTypeObj.toString());
        }

        Object paramsObj = sanitizedResponse.get("parameters");
        if (paramsObj instanceof Map) {
            forecast.setParameters((Map<String, Object>) paramsObj);
        }

        Object forecastDataObj = sanitizedResponse.get("forecast_data");
        if (forecastDataObj instanceof Map) {
            forecast.setForecastData((Map<String, Object>) forecastDataObj);
        }

        Object metricsObj = sanitizedResponse.get("metrics");
        if (metricsObj instanceof Map) {
            forecast.setMetrics((Map<String, Object>) metricsObj);
        }

        Object diagnosticsObj = sanitizedResponse.get("diagnostics");
        if (diagnosticsObj instanceof Map) {
            forecast.setDiagnostics((Map<String, Object>) diagnosticsObj);
        }

        Object interpretationObj = sanitizedResponse.get("interpretation");
        if (interpretationObj != null) {
            forecast.setInterpretation(interpretationObj.toString());
        }

        Object tuningSummaryObj = sanitizedResponse.get("tuning_summary");
        if (tuningSummaryObj instanceof Map) {
            forecast.setTuningSummary((Map<String, Object>) tuningSummaryObj);
        }

        Object errorMessageObj = sanitizedResponse.get("error_message");
        if (errorMessageObj != null) {
            forecast.setErrorMessage(errorMessageObj.toString());
        }

        forecast.setCompletedAt(Instant.now());
        
        forecastRepository.save(forecast);
    }

    /**
     * Rewrites an ML response so Mongo will accept it as a document.
     *
     * <p>The rewrite walks maps and lists recursively and fixes keys only:
     * dots become underscores and leading dollar signs are stripped, in
     * line with the rule explained on {@link #sanitizeMongoKey}. Values
     * pass through untouched apart from that same key treatment on any
     * maps nested inside them.
     */
    private Map<String, Object> sanitizeForMongo(Map<String, Object> input) {
        if (input == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : input.entrySet()) {
            putSanitized(out, entry.getKey(), sanitizeForMongoValue(entry.getValue()));
        }
        return out;
    }

    private Object sanitizeForMongoValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> mapVal) {
            Map<String, Object> converted = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : mapVal.entrySet()) {
                putSanitized(converted, String.valueOf(e.getKey()), sanitizeForMongoValue(e.getValue()));
            }
            return converted;
        }
        if (value instanceof List<?> listVal) {
            List<Object> converted = new ArrayList<>(listVal.size());
            for (Object item : listVal) {
                converted.add(sanitizeForMongoValue(item));
            }
            return converted;
        }
        return value;
    }

    /**
     * Puts one sanitized entry into {@code out}. Two different engine keys
     * can sanitize to the same Mongo key (for example "a.b" and "a_b"); the
     * first one keeps the plain key and each later one takes the next free
     * numeric suffix, with a warning naming both keys, so no field is
     * silently dropped the way a plain put would drop it.
     */
    private void putSanitized(Map<String, Object> out, String originalKey, Object value) {
        String key = sanitizeMongoKey(originalKey);
        if (!out.containsKey(key)) {
            out.put(key, value);
            return;
        }
        int suffix = 2;
        String candidate = key + "_" + suffix;
        while (out.containsKey(candidate)) {
            suffix++;
            candidate = key + "_" + suffix;
        }
        log.warn("Mongo key collision: '{}' sanitizes to '{}', which is already present; storing it as '{}'",
                originalKey, key, candidate);
        out.put(candidate, value);
    }

    private String sanitizeMongoKey(String key) {
        if (key == null) {
            return "";
        }
        // MongoDB does not allow dots in field names and generally discourages '$'.
        // Replace dots with underscores and strip leading '$' to prevent persistence failures.
        String sanitized = key.replace(".", "_");
        while (sanitized.startsWith("$")) {
            sanitized = sanitized.substring(1);
        }
        return sanitized;
    }

    // Fingerprints the exact series saved in the snapshot. The hash runs
    // over the string form of the data, so it identifies this snapshot for
    // tracing and comparison; it is not a canonical encoding of the rows.
    private String snapshotId(List<List<Object>> data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(data.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception error) {
            throw new IllegalStateException("Unable to fingerprint forecast source data", error);
        }
    }

    /**
     * Returns one forecast by id, mapped to the public response shape.
     *
     * @throws RuntimeException when no forecast exists with that id
     */
    public ForecastResponse getForecast(String forecastId) {
        Forecast forecast = forecastRepository.findById(forecastId)
            .orElseThrow(() -> new RuntimeException("Forecast not found: " + forecastId));
        
        return mapToResponse(forecast);
    }

    /**
     * Returns one page of a user's forecasts, newest first.
     */
    public Page<ForecastResponse> getUserForecasts(UUID userId, int page, int size) {
        Page<Forecast> forecasts = forecastRepository.findByUserIdOrderByCreatedAtDesc(
            userId.toString(), PageRequest.of(page, size)
        );
        
        return forecasts.map(this::mapToResponse);
    }

    /**
     * Returns one page of a user's forecasts for one ticker, newest first.
     *
     * <p>The ticker is uppercased before the query, matching the normalised
     * form tickers are stored in, so a lowercase ticker finds the same page.
     */
    public Page<ForecastResponse> getUserForecasts(UUID userId, String ticker, int page, int size) {
        Page<Forecast> forecasts = forecastRepository.findByUserIdAndTickerOrderByCreatedAtDesc(
            userId.toString(), ticker.toUpperCase(), PageRequest.of(page, size)
        );
        return forecasts.map(this::mapToResponse);
    }

    /**
     * Returns one page of forecasts for one ticker across all users, newest
     * first. The ticker is uppercased before the query, for the same reason
     * as the per user lookup above.
     */
    public Page<ForecastResponse> getTickerForecasts(String ticker, int page, int size) {
        Page<Forecast> forecasts = forecastRepository.findByTickerOrderByCreatedAtDesc(
            ticker.toUpperCase(), PageRequest.of(page, size)
        );
        
        return forecasts.map(this::mapToResponse);
    }

    /**
     * Deletes one forecast by id, through the repository.
     */
    public void deleteForecast(String forecastId) {
        forecastRepository.deleteById(forecastId);
    }

    private ForecastResponse mapToResponse(Forecast forecast) {
        return ForecastResponse.builder()
            .forecastId(forecast.getId())
            .userId(forecast.getUserId())
            .ticker(forecast.getTicker())
            .status(forecast.getStatus())
            .modelType(forecast.getModelType())
            .parameters(forecast.getParameters())
            .requestMetadata(forecast.getRequestMetadata())
            .historicalData(forecast.getHistoricalData())
            .forecastData(forecast.getForecastData())
            .metrics(forecast.getMetrics())
            .diagnostics(forecast.getDiagnostics())
            .interpretation(forecast.getInterpretation())
            .errorMessage(forecast.getErrorMessage())
            .createdAt(forecast.getCreatedAt())
            .completedAt(forecast.getCompletedAt())
            .tuningSummary(forecast.getTuningSummary())
            .build();
    }
}
