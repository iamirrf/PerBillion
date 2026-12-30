package com.perbillion.orchestrator.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.LocalDate;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
/**
 * Fetches market data from Alpha Vantage for the forecast pipeline.
 *
 * <p>Weekly adjusted series are cached in memory for 24 hours, capped at
 * 100 tickers, so repeated forecasts for the same ticker reuse one fetch
 * instead of spending another Alpha Vantage call.</p>
 */
public class DataFetchService {

    /** API key for Alpha Vantage, supplied by configuration. */
    @Value("${alphavantage.api.key}")
    private String alphaVantageApiKey;

    /** Shared builder that every Alpha Vantage client is built from. */
    private final WebClient.Builder webClientBuilder;

    /** Base URL for every Alpha Vantage request. */
    private static final String ALPHA_VANTAGE_BASE_URL = "https://www.alphavantage.co";

    /** How long a fetched weekly series stays reusable: 24 hours. */
    private static final long SERIES_CACHE_SECONDS = 24 * 60 * 60;

    /**
     * Most tickers held in the series cache at once. When a new series
     * would pass the cap the whole cache is cleared instead of evicting
     * single entries, which keeps the cache simple and bounded.
     */
    private static final int SERIES_CACHE_MAX_TICKERS = 100;

    /**
     * One cached weekly series: the [date, price] points exactly as
     * parsed, plus the instant after which they must be fetched again.
     * Date range filtering happens on read, in withinRange, so one
     * cached series can serve any range.
     */
    private record CachedSeries(Instant expiresAt, List<List<Object>> points) {}

    /** Weekly series by uppercased ticker symbol. */
    private final Map<String, CachedSeries> weeklySeriesCache = new ConcurrentHashMap<>();

    /**
     * Builds the WebClient for Alpha Vantage calls.
     *
     * @return a fresh client built from the shared builder and the Alpha
     *         Vantage base URL, on every call
     */
    private WebClient alphaVantageClient() {
        return webClientBuilder.baseUrl(ALPHA_VANTAGE_BASE_URL).build();
    }

    /**
     * Fetch historical stock data from Alpha Vantage
     * Returns weekly adjusted stock prices
     * 
     * @param ticker Stock ticker symbol (e.g., AAPL, GOOGL)
     * @param startDate Start date for historical data
     * @param endDate End date for historical data
     * @return List of [date, price] pairs sorted by date ascending
     */
    public List<List<Object>> fetchHistoricalData(String ticker, LocalDate startDate, LocalDate endDate) {
        log.info("Fetching historical data for {} from {} to {}", ticker, startDate, endDate);
        String symbol = ticker.toUpperCase(Locale.ROOT);
        CachedSeries cached = weeklySeriesCache.get(symbol);
        if (cached != null && cached.expiresAt().isAfter(Instant.now())) {
            log.info("Using cached weekly series for {}", symbol);
            return withinRange(cached.points(), startDate, endDate);
        }

        try {
            WebClient webClient = alphaVantageClient();
            
            // Call Alpha Vantage API for weekly adjusted data
            Map<String, Object> response = webClient.get()
                .uri(uriBuilder -> uriBuilder
                    .path("/query")
                    .queryParam("function", "TIME_SERIES_WEEKLY_ADJUSTED")
                    .queryParam("symbol", symbol)
                    .queryParam("apikey", alphaVantageApiKey)
                    .build())
                .retrieve()
                .bodyToMono(Map.class)
                .block();

            if (response == null || !response.containsKey("Weekly Adjusted Time Series")) {
                log.warn("No data returned from Alpha Vantage for ticker: {}", ticker);
                return new ArrayList<>();
            }

            // Parse and transform the response
            Map<String, Map<String, String>> timeSeries = 
                (Map<String, Map<String, String>>) response.get("Weekly Adjusted Time Series");

            List<List<Object>> dataPoints = new ArrayList<>();
            DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd");

            for (Map.Entry<String, Map<String, String>> entry : timeSeries.entrySet()) {
                // Parse the full weekly series once, then apply each forecast's date range.
                // One row keyed by a malformed date is skipped with a warning, the
                // same treatment withinRange gives a bad date, instead of failing
                // the whole fetch through the outer catch.
                try {
                    LocalDate.parse(entry.getKey(), formatter);
                } catch (DateTimeParseException e) {
                    log.warn("Skipping weekly row for {}: unparseable date {}", ticker, entry.getKey());
                    continue;
                }
                String adjustedClose = entry.getValue().get("5. adjusted close");
                if (adjustedClose == null || adjustedClose.isBlank()) {
                    log.warn("Skipping weekly row {} for {}: no adjusted close", entry.getKey(), ticker);
                    continue;
                }
                double price;
                try {
                    price = Double.parseDouble(adjustedClose);
                } catch (NumberFormatException e) {
                    log.warn("Skipping weekly row {} for {}: adjusted close is not numeric", entry.getKey(), ticker);
                    continue;
                }
                dataPoints.add(Arrays.asList(entry.getKey(), price));
            }

            // Sort by date ascending (oldest first)
            dataPoints.sort(Comparator.comparing(list -> (String) list.get(0)));

            if (!dataPoints.isEmpty()) {
                if (weeklySeriesCache.size() >= SERIES_CACHE_MAX_TICKERS) weeklySeriesCache.clear();
                weeklySeriesCache.put(symbol, new CachedSeries(Instant.now().plusSeconds(SERIES_CACHE_SECONDS), dataPoints));
            }
            log.info("Successfully fetched {} data points for {}", dataPoints.size(), symbol);
            return withinRange(dataPoints, startDate, endDate);

        } catch (Exception e) {
            log.error("Error fetching data from Alpha Vantage for ticker {}: {}", ticker, e.getMessage());
            throw new RuntimeException("Failed to fetch historical data for " + ticker, e);
        }
    }

    /**
     * Filters data points to a date range.
     *
     * <p>Each point carries its ISO date as the first element. Both bounds
     * are inclusive, and a null start or end date leaves that side of the
     * range open. A point whose date cannot be parsed is skipped with a
     * warning, so one malformed upstream date cannot fail the whole
     * range.</p>
     *
     * @param points the [date, price] pairs to filter, in their existing order
     * @param startDate the first date to keep, or null for no lower bound
     * @param endDate the last date to keep, or null for no upper bound
     * @return the points whose dates fall inside the range
     */
    private List<List<Object>> withinRange(List<List<Object>> points, LocalDate startDate, LocalDate endDate) {
        return points.stream().filter(point -> {
            LocalDate date;
            try {
                date = LocalDate.parse((String) point.get(0));
            } catch (ClassCastException | DateTimeParseException e) {
                log.warn("Skipping data point with an unparseable date: {}", point.get(0));
                return false;
            }
            return (startDate == null || !date.isBefore(startDate)) &&
                   (endDate == null || !date.isAfter(endDate));
        }).collect(Collectors.toList());
    }

    /**
     * Checks that a ticker is well formed and that Alpha Vantage knows it.
     *
     * <p>The symbol is trimmed and uppercased before the shape check, the
     * same normalisation fetchHistoricalData applies, so lowercase input is
     * accepted and class shares with a dot or dash suffix (BRK.B, BF-A)
     * pass. Anything else is rejected locally, without an API call. A well
     * formed symbol is then confirmed with a quote lookup: a response with
     * a non-empty Global Quote section means the symbol exists.</p>
     *
     * @param ticker the ticker symbol to validate, in any letter case
     * @return true when the symbol is well formed and a quote comes back
     *         for it; false for a null or malformed symbol, an unknown
     *         symbol, or any failure talking to Alpha Vantage
     */
    public boolean validateTicker(String ticker) {
        if (ticker == null) {
            return false;
        }
        // Match the fetch path, which uppercases first: lowercase input is
        // valid, and class shares carry a dot or dash suffix (BRK.B, BF-A).
        String symbol = ticker.trim().toUpperCase(Locale.ROOT);
        if (!symbol.matches("^[A-Z]{1,5}([.-][A-Z]{1,2})?$")) {
            return false;
        }

        try {
            WebClient webClient = alphaVantageClient();
            
            Map<String, Object> response = webClient.get()
                .uri(uriBuilder -> uriBuilder
                    .path("/query")
                    .queryParam("function", "GLOBAL_QUOTE")
                    .queryParam("symbol", symbol)
                    .queryParam("apikey", alphaVantageApiKey)
                    .build())
                .retrieve()
                .bodyToMono(Map.class)
                .block();

            // Check if we got a valid response with quote data
            if (response != null && response.containsKey("Global Quote")) {
                Map<String, String> quote = (Map<String, String>) response.get("Global Quote");
                return quote != null && !quote.isEmpty();
            }

            return false;

        } catch (Exception e) {
            log.error("Error validating ticker {}: {}", ticker, e.getMessage());
            return false;
        }
    }

    /**
     * Searches Alpha Vantage for symbols matching a company name or a
     * partial ticker.
     *
     * <p>Each match is reduced to the four fields the forecast flow
     * displays: ticker, name, type, and region, read from the numbered
     * keys of the search response. A response with no matches, and any
     * failure talking to Alpha Vantage, both answer with an empty list
     * instead of an error, so callers can treat the two the same way.</p>
     *
     * @param keywords the company name or partial ticker to search for
     * @return the matching symbols with their names, types, and regions;
     *         an empty list when nothing matches or the lookup fails
     */
    public List<Map<String, String>> searchTickers(String keywords) {
        try {
            WebClient webClient = alphaVantageClient();
            
            Map<String, Object> response = webClient.get()
                .uri(uriBuilder -> uriBuilder
                    .path("/query")
                    .queryParam("function", "SYMBOL_SEARCH")
                    .queryParam("keywords", keywords)
                    .queryParam("apikey", alphaVantageApiKey)
                    .build())
                .retrieve()
                .bodyToMono(Map.class)
                .block();

            if (response != null && response.containsKey("bestMatches")) {
                List<Map<String, String>> matches = (List<Map<String, String>>) response.get("bestMatches");
                if (matches == null) {
                    return new ArrayList<>();
                }
                return matches.stream()
                    .filter(match -> match != null)
                    .map(match -> {
                        Map<String, String> result = new HashMap<>();
                        result.put("ticker", match.get("1. symbol"));
                        result.put("name", match.get("2. name"));
                        result.put("type", match.get("3. type"));
                        result.put("region", match.get("4. region"));
                        return result;
                    })
                    .collect(Collectors.toList());
            }

            return new ArrayList<>();

        } catch (Exception e) {
            log.error("Error searching for tickers with keywords '{}': {}", keywords, e.getMessage());
            return new ArrayList<>();
        }
    }
}
