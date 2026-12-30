package com.perbillion.orchestrator.service;

import com.perbillion.orchestrator.dto.ForecastRequest;
import com.perbillion.orchestrator.dto.ForecastResponse;
import com.perbillion.orchestrator.model.Forecast;
import com.perbillion.orchestrator.repository.ForecastRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for ForecastOrchestrationService.
 *
 * createForecast processes asynchronously on a 1-thread daemon executor, so
 * the async-path tests assert with Mockito's timeout() verification instead
 * of sleeping. The executor is shut down in @AfterEach.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ForecastOrchestrationServiceTest {

    @Mock
    private ForecastRepository repository;

    @Mock
    private WebClient mlEngineClient;

    @Mock
    private WebClient.RequestBodyUriSpec requestBodyUriSpec;

    @Mock
    private WebClient.RequestBodySpec requestBodySpec;

    @Mock
    private WebClient.ResponseSpec responseSpec;

    @Mock
    private DataFetchService dataFetchService;

    private ForecastOrchestrationService service;

    @BeforeEach
    void setUp() {
        service = new ForecastOrchestrationService(repository, mlEngineClient, dataFetchService);
        when(repository.save(any(Forecast.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @AfterEach
    void tearDown() {
        service.stopForecastWorkers();
    }

    private ForecastRequest requestWithData() {
        ForecastRequest request = new ForecastRequest();
        request.setUserId("user-1");
        request.setTicker("AAPL");
        request.setForecastHorizon(12);
        request.setModelType("ARIMA");
        request.setData(List.of(
                List.of("2024-01-05", 150.0),
                List.of("2024-01-12", 152.5)));
        return request;
    }

    private Map<String, Object> completedMlResponse() {
        Map<String, Object> response = new HashMap<>();
        response.put("status", "completed");
        response.put("model_type", "ARIMA");
        response.put("forecast_data", Map.of("predictions", List.of(155.0, 156.0)));
        response.put("metrics", Map.of("mae", 1.2));
        return response;
    }

    private void stubMlEngine(Map<String, Object> mlResponse) {
        when(mlEngineClient.post()).thenReturn(requestBodyUriSpec);
        when(requestBodyUriSpec.uri("/api/forecast")).thenReturn(requestBodySpec);
        when(requestBodySpec.bodyValue(any())).thenReturn(requestBodySpec);
        when(requestBodySpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.bodyToMono(Map.class)).thenReturn(Mono.<Map>just(mlResponse));
    }

    private void stubMlEngineEmpty() {
        when(mlEngineClient.post()).thenReturn(requestBodyUriSpec);
        when(requestBodyUriSpec.uri("/api/forecast")).thenReturn(requestBodySpec);
        when(requestBodySpec.bodyValue(any())).thenReturn(requestBodySpec);
        when(requestBodySpec.retrieve()).thenReturn(responseSpec);
        when(responseSpec.bodyToMono(Map.class)).thenReturn(Mono.empty());
    }

    private Forecast storedForecast() {
        Forecast forecast = new Forecast();
        forecast.setId("fc-1");
        forecast.setUserId("user-1");
        forecast.setTicker("AAPL");
        forecast.setStatus("pending");
        forecast.setModelType("ARIMA");
        forecast.setCreatedAt(Instant.now());
        return forecast;
    }

    // --- createForecast ---

    @Test
    void createForecast_returnsPendingResponseImmediately() {
        ForecastRequest request = requestWithData();
        when(repository.findById(anyString())).thenReturn(Optional.of(storedForecast()));
        stubMlEngine(completedMlResponse());

        ForecastResponse response = service.createForecast(request);

        assertEquals("pending", response.getStatus());
        assertEquals("AAPL", response.getTicker());
        assertEquals("user-1", response.getUserId());
        assertNotNull(response.getForecastId());
        assertEquals("ARIMA", response.getRequestMetadata().get("requestedModel"));
        assertEquals(12, response.getRequestMetadata().get("forecastHorizon"));
    }

    @Test
    void createForecast_asyncWorkerCompletesForecast() {
        ForecastRequest request = requestWithData();
        when(repository.findById(anyString())).thenReturn(Optional.of(storedForecast()));
        stubMlEngine(completedMlResponse());

        service.createForecast(request);

        verify(repository, timeout(3000).atLeastOnce())
                .save(argThat(f -> "completed".equals(f.getStatus())));
        verify(repository, timeout(3000).atLeastOnce())
                .save(argThat(f -> f.getForecastData() != null));
    }

    @Test
    void createForecast_nullMlResponseMarksForecastFailed() {
        // Documents current behavior: a null ML response NPEs inside
        // updateForecastWithResults, the async worker catches it and marks the
        // forecast failed. The real fix is a null check before sanitizing.
        ForecastRequest request = requestWithData();
        when(repository.findById(anyString())).thenReturn(Optional.of(storedForecast()));
        stubMlEngineEmpty();

        service.createForecast(request);

        verify(repository, timeout(3000).atLeastOnce())
                .save(argThat(f -> "failed".equals(f.getStatus())));
    }

    @Test
    void createForecast_noHistoricalDataMarksForecastFailed() {
        ForecastRequest request = new ForecastRequest();
        request.setUserId("user-1");
        request.setTicker("AAPL");
        request.setForecastHorizon(12);
        request.setModelType("auto");
        when(dataFetchService.fetchHistoricalData(eq("AAPL"), any(), any()))
                .thenReturn(List.of());
        when(repository.findById(anyString())).thenReturn(Optional.of(storedForecast()));

        service.createForecast(request);

        ArgumentCaptor<Forecast> captor = ArgumentCaptor.forClass(Forecast.class);
        verify(repository, timeout(3000).atLeastOnce()).save(captor.capture());
        Forecast failed = captor.getAllValues().stream()
                .filter(f -> "failed".equals(f.getStatus()))
                .findFirst()
                .orElseThrow();
        assertTrue(failed.getErrorMessage().contains("No historical data"));
    }

    // --- getForecast ---

    @Test
    void getForecast_returnsMappedResponse() {
        Forecast forecast = storedForecast();
        forecast.setStatus("completed");
        when(repository.findById("fc-1")).thenReturn(Optional.of(forecast));

        ForecastResponse response = service.getForecast("fc-1");

        assertEquals("fc-1", response.getForecastId());
        assertEquals("completed", response.getStatus());
    }

    @Test
    void getForecast_missingThrows() {
        when(repository.findById("nope")).thenReturn(Optional.empty());

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> service.getForecast("nope"));
        assertTrue(thrown.getMessage().contains("Forecast not found"));
    }

    // --- list queries ---

    @Test
    void getUserForecasts_withTickerUppercasesTicker() {
        UUID userId = UUID.randomUUID();
        when(repository.findByUserIdAndTickerOrderByCreatedAtDesc(anyString(), anyString(), any()))
                .thenReturn(new PageImpl<>(List.of()));

        service.getUserForecasts(userId, "aapl", 0, 20);

        verify(repository).findByUserIdAndTickerOrderByCreatedAtDesc(
                eq(userId.toString()), eq("AAPL"), eq(PageRequest.of(0, 20)));
    }

    @Test
    void getTickerForecasts_passesTickerThrough() {
        when(repository.findByTickerOrderByCreatedAtDesc(anyString(), any()))
                .thenReturn(new PageImpl<>(List.of()));

        Page<ForecastResponse> page = service.getTickerForecasts("AAPL", 0, 20);

        assertTrue(page.isEmpty());
        verify(repository).findByTickerOrderByCreatedAtDesc(eq("AAPL"), eq(PageRequest.of(0, 20)));
    }

    // --- delete ---

    @Test
    void deleteForecast_callsRepository() {
        service.deleteForecast("fc-1");

        verify(repository).deleteById("fc-1");
    }

    // --- recovery ---

    @Test
    void recoverInterruptedForecasts_marksStalePendingAsFailed() {
        Forecast stale = storedForecast();
        stale.setStatus("pending");
        stale.setCreatedAt(Instant.now().minusSeconds(3600));
        when(repository.findByStatusInAndCreatedAtBefore(any(), any()))
                .thenReturn(List.of(stale));

        service.recoverInterruptedForecasts();

        assertEquals("failed", stale.getStatus());
        assertNotNull(stale.getErrorMessage());
        assertNotNull(stale.getCompletedAt());
        verify(repository).saveAll(List.of(stale));
    }

    @Test
    void recoverInterruptedForecasts_emptyListDoesNothing() {
        when(repository.findByStatusInAndCreatedAtBefore(any(), any()))
                .thenReturn(List.of());

        service.recoverInterruptedForecasts();

        verify(repository, never()).saveAll(any());
    }
}
