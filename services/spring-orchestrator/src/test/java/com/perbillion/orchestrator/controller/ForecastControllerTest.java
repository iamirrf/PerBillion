package com.perbillion.orchestrator.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.perbillion.orchestrator.dto.ForecastRequest;
import com.perbillion.orchestrator.dto.ForecastResponse;
import com.perbillion.orchestrator.service.DataFetchService;
import com.perbillion.orchestrator.service.ForecastOrchestrationService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Tests for ForecastController with MockMvc. Services are mocked; the tests
 * prove routing, status codes, validation, and the /generate field aliases.
 */
@WebMvcTest(ForecastController.class)
class ForecastControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private ForecastOrchestrationService orchestrationService;

    @MockBean
    private DataFetchService dataFetchService;

    private ForecastResponse sampleResponse() {
        return ForecastResponse.builder()
                .forecastId("fc-1")
                .userId("user-1")
                .ticker("AAPL")
                .status("pending")
                .modelType("ARIMA")
                .createdAt(Instant.now())
                .build();
    }

    // --- POST /api/v1/forecasts ---

    @Test
    void createForecast_validRequestReturns202() throws Exception {
        when(orchestrationService.createForecast(any(ForecastRequest.class)))
                .thenReturn(sampleResponse());

        mockMvc.perform(post("/api/v1/forecasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":"user-1","ticker":"AAPL",
                                 "forecastHorizon":12,"modelType":"ARIMA"}"""))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.forecastId").value("fc-1"))
                .andExpect(jsonPath("$.ticker").value("AAPL"))
                .andExpect(jsonPath("$.status").value("pending"));
    }

    @Test
    void createForecast_lowercaseTickerReturns400() throws Exception {
        mockMvc.perform(post("/api/v1/forecasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":"user-1","ticker":"aapl",
                                 "forecastHorizon":12,"modelType":"auto"}"""))
                .andExpect(status().isBadRequest());

        verify(orchestrationService, never()).createForecast(any());
    }

    @Test
    void createForecast_missingUserIdReturns400() throws Exception {
        mockMvc.perform(post("/api/v1/forecasts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ticker":"AAPL",
                                 "forecastHorizon":12,"modelType":"auto"}"""))
                .andExpect(status().isBadRequest());

        verify(orchestrationService, never()).createForecast(any());
    }

    // --- GET ---

    @Test
    void getForecast_returns200() throws Exception {
        when(orchestrationService.getForecast("fc-1")).thenReturn(sampleResponse());

        mockMvc.perform(get("/api/v1/forecasts/fc-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.forecastId").value("fc-1"));
    }

    @Test
    void getUserForecasts_withoutTickerUsesPlainOverload() throws Exception {
        UUID userId = UUID.randomUUID();
        when(orchestrationService.getUserForecasts(eq(userId), eq(0), eq(20)))
                .thenReturn(new PageImpl<>(List.of(sampleResponse())));

        mockMvc.perform(get("/api/v1/forecasts/user/" + userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].ticker").value("AAPL"));
    }

    @Test
    void getUserForecasts_withTickerUsesTickerOverload() throws Exception {
        UUID userId = UUID.randomUUID();
        when(orchestrationService.getUserForecasts(eq(userId), eq("AAPL"), eq(0), eq(20)))
                .thenReturn(new PageImpl<>(List.of(sampleResponse())));

        mockMvc.perform(get("/api/v1/forecasts/user/" + userId)
                        .param("ticker", "AAPL"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].ticker").value("AAPL"));

        verify(orchestrationService).getUserForecasts(userId, "AAPL", 0, 20);
    }

    @Test
    void getTickerForecasts_returns200() throws Exception {
        when(orchestrationService.getTickerForecasts(eq("AAPL"), eq(0), eq(20)))
                .thenReturn(new PageImpl<>(List.of(sampleResponse())));

        mockMvc.perform(get("/api/v1/forecasts/ticker/AAPL"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].ticker").value("AAPL"));
    }

    // --- DELETE ---

    @Test
    void deleteForecast_returns204() throws Exception {
        mockMvc.perform(delete("/api/v1/forecasts/fc-1"))
                .andExpect(status().isNoContent());

        verify(orchestrationService).deleteForecast("fc-1");
    }

    // --- POST /generate ---

    @Test
    void generateForecast_happyPathReturns202() throws Exception {
        when(dataFetchService.fetchHistoricalData(anyString(), any(), any()))
                .thenReturn(List.of(List.of("2024-01-05", 150.0)));
        when(orchestrationService.createForecast(any(ForecastRequest.class)))
                .thenReturn(sampleResponse());

        mockMvc.perform(post("/api/v1/forecasts/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ticker":"aapl","userId":"user-1",
                                 "forecastHorizon":12,"modelType":"auto"}"""))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.forecastId").value("fc-1"));

        ArgumentCaptor<ForecastRequest> captor = ArgumentCaptor.forClass(ForecastRequest.class);
        verify(orchestrationService).createForecast(captor.capture());
        assertEquals("AAPL", captor.getValue().getTicker());
    }

    @Test
    void generateForecast_periodsAliasSetsHorizonAndDefaults() throws Exception {
        when(dataFetchService.fetchHistoricalData(anyString(), any(), any()))
                .thenReturn(List.of(List.of("2024-01-05", 150.0)));
        when(orchestrationService.createForecast(any(ForecastRequest.class)))
                .thenReturn(sampleResponse());

        mockMvc.perform(post("/api/v1/forecasts/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ticker":"MSFT","periods":6}"""))
                .andExpect(status().isAccepted());

        ArgumentCaptor<ForecastRequest> captor = ArgumentCaptor.forClass(ForecastRequest.class);
        verify(orchestrationService).createForecast(captor.capture());
        assertEquals(6, captor.getValue().getForecastHorizon());
        assertEquals("anonymous", captor.getValue().getUserId());
        assertEquals("auto", captor.getValue().getModelType());
    }

    @Test
    void generateForecast_noDataThrows() {
        when(dataFetchService.fetchHistoricalData(anyString(), any(), any()))
                .thenReturn(List.of());

        ForecastController controller = new ForecastController(orchestrationService, dataFetchService);

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> controller.generateForecast(Map.of("ticker", "AAPL")));
        assertTrue(thrown.getMessage().contains("No historical data"));
    }
}
