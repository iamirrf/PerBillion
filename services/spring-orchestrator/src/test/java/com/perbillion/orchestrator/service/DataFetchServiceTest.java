package com.perbillion.orchestrator.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for DataFetchService. All HTTP is mocked at the WebClient chain, so
 * these run with no network and no Alpha Vantage key.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DataFetchServiceTest {

    @Mock
    private WebClient.Builder webClientBuilder;

    @Mock
    private WebClient webClient;

    @Mock
    private WebClient.RequestHeadersUriSpec<?> uriSpec;

    @Mock
    private WebClient.RequestHeadersSpec<?> headersSpec;

    @Mock
    private WebClient.ResponseSpec responseSpec;

    private DataFetchService service;

    @BeforeEach
    void setUp() {
        service = new DataFetchService(webClientBuilder);
        ReflectionTestUtils.setField(service, "alphaVantageApiKey", "test-key");
        when(webClientBuilder.baseUrl(anyString())).thenReturn(webClientBuilder);
        when(webClientBuilder.build()).thenReturn(webClient);
        when(webClient.get()).thenReturn(uriSpec);
        when(uriSpec.uri(any(Function.class))).thenReturn(headersSpec);
        when(headersSpec.retrieve()).thenReturn(responseSpec);
    }

    // --- validateTicker: pure regex gate, no HTTP at all ---

    @Test
    void validateTicker_nullReturnsFalse() {
        assertFalse(service.validateTicker(null));
    }

    @Test
    void validateTicker_lowercaseReturnsFalse() {
        assertFalse(service.validateTicker("aapl"));
    }

    @Test
    void validateTicker_tooLongReturnsFalse() {
        assertFalse(service.validateTicker("TOOLONG"));
    }

    @Test
    void validateTicker_digitsReturnsFalse() {
        assertFalse(service.validateTicker("AAPL1"));
    }

    @Test
    void validateTicker_emptyReturnsFalse() {
        assertFalse(service.validateTicker(""));
    }

    // --- validateTicker: real format, mocked quote lookup ---

    @Test
    void validateTicker_validTickerWithQuoteReturnsTrue() {
        when(responseSpec.bodyToMono(Map.class))
                .thenReturn(Mono.<Map>just(Map.of("Global Quote", Map.of("01. symbol", "AAPL"))));

        assertTrue(service.validateTicker("AAPL"));
    }

    @Test
    void validateTicker_validTickerWithoutQuoteReturnsFalse() {
        when(responseSpec.bodyToMono(Map.class))
                .thenReturn(Mono.<Map>just(Map.of("Note", "rate limited")));

        assertFalse(service.validateTicker("AAPL"));
    }

    @Test
    void validateTicker_apiErrorReturnsFalse() {
        when(responseSpec.bodyToMono(Map.class))
                .thenThrow(new RuntimeException("connection reset"));

        assertFalse(service.validateTicker("AAPL"));
    }

    // --- fetchHistoricalData ---

    private Map<String, Object> weeklySeriesResponse() {
        Map<String, String> week1 = Map.of("5. adjusted close", "150.00");
        Map<String, String> week2 = Map.of("5. adjusted close", "152.50");
        Map<String, Map<String, String>> series = new HashMap<>();
        series.put("2024-01-05", week1);
        series.put("2024-01-12", week2);
        Map<String, Object> response = new HashMap<>();
        response.put("Weekly Adjusted Time Series", series);
        return response;
    }

    @Test
    void fetchHistoricalData_parsesAndSortsAscending() {
        when(responseSpec.bodyToMono(Map.class))
                .thenReturn(Mono.<Map>just(weeklySeriesResponse()));

        List<List<Object>> result = service.fetchHistoricalData(
                "AAPL", LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31));

        assertEquals(2, result.size());
        assertEquals("2024-01-05", result.get(0).get(0));
        assertEquals(150.0, result.get(0).get(1));
        assertEquals("2024-01-12", result.get(1).get(0));
        assertEquals(152.5, result.get(1).get(1));
    }

    @Test
    void fetchHistoricalData_filtersByDateRange() {
        when(responseSpec.bodyToMono(Map.class))
                .thenReturn(Mono.<Map>just(weeklySeriesResponse()));

        List<List<Object>> result = service.fetchHistoricalData(
                "AAPL", LocalDate.of(2024, 1, 8), LocalDate.of(2024, 1, 31));

        assertEquals(1, result.size());
        assertEquals("2024-01-12", result.get(0).get(0));
    }

    @Test
    void fetchHistoricalData_missingSeriesKeyReturnsEmpty() {
        when(responseSpec.bodyToMono(Map.class))
                .thenReturn(Mono.<Map>just(Map.of("Note", "no data")));

        List<List<Object>> result = service.fetchHistoricalData(
                "AAPL", LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31));

        assertTrue(result.isEmpty());
    }

    @Test
    void fetchHistoricalData_secondCallUsesCache() {
        when(responseSpec.bodyToMono(Map.class))
                .thenReturn(Mono.<Map>just(weeklySeriesResponse()));

        service.fetchHistoricalData("AAPL", LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31));
        List<List<Object>> cached = service.fetchHistoricalData(
                "aapl", LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31));

        assertEquals(2, cached.size());
        verify(webClientBuilder, times(1)).build();
    }

    @Test
    void fetchHistoricalData_apiErrorThrows() {
        when(responseSpec.bodyToMono(Map.class))
                .thenThrow(new RuntimeException("timeout"));

        RuntimeException thrown = assertThrows(RuntimeException.class, () ->
                service.fetchHistoricalData("AAPL", LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31)));
        assertTrue(thrown.getMessage().contains("Failed to fetch historical data"));
    }

    // --- searchTickers ---

    @Test
    void searchTickers_mapsBestMatches() {
        Map<String, Object> match = new HashMap<>();
        match.put("1. symbol", "AAPL");
        match.put("2. name", "Apple Inc.");
        match.put("3. type", "Equity");
        match.put("4. region", "United States");
        when(responseSpec.bodyToMono(Map.class))
                .thenReturn(Mono.<Map>just(Map.of("bestMatches", List.of(match))));

        List<Map<String, String>> result = service.searchTickers("Apple");

        assertEquals(1, result.size());
        assertEquals("AAPL", result.get(0).get("ticker"));
        assertEquals("Apple Inc.", result.get(0).get("name"));
        assertEquals("Equity", result.get(0).get("type"));
        assertEquals("United States", result.get(0).get("region"));
    }

    @Test
    void searchTickers_missingKeyReturnsEmpty() {
        when(responseSpec.bodyToMono(Map.class))
                .thenReturn(Mono.<Map>just(Map.of("Note", "no matches")));

        assertTrue(service.searchTickers("zzz").isEmpty());
    }
}
