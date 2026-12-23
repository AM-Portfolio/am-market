package com.am.marketdata.service.util;

import com.am.common.investment.model.historical.HistoricalData;
import com.am.marketdata.common.model.TimeFrame;
import com.am.marketdata.service.MarketDataPersistenceService;
import com.marketdata.common.MarketDataProvider;
import com.am.marketdata.provider.common.MarketDataProviderFactory;
import lombok.extern.slf4j.Slf4j;

import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Concrete implementation of AbstractMarketDataRetriever for Historical data.
 * Handles retrieval of historical data from cache, database, and provider.
 */
@Slf4j
public class HistoricalDataRetriever extends AbstractMarketDataRetriever<String, HistoricalData> {

    private final Date fromDate;
    private final Date toDate;
    private final TimeFrame interval;
    private final boolean continuous;
    private final Map<String, Object> additionalParams;
    private final boolean isIndexSymbol;
    private final SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
    private final com.am.marketdata.service.kafka.producer.MarketDataProducer producer;

    // Single-Flight Deduplication Map: Tracks active background backfills to prevent duplicate Upstox API calls
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> activeBackfills = new java.util.concurrent.ConcurrentHashMap<>();

    // Shared Rate Limiter: Enforces global limit of 3 req/sec across all background provider backfills
    private static final java.util.concurrent.Semaphore upstoxRateLimiter = new java.util.concurrent.Semaphore(3);

    private HistoricalDataRetriever(
            MarketDataPersistenceService persistenceService,
            MarketDataProviderFactory providerFactory,
            List<DataSourceType> retrievalOrder,
            boolean cacheResults,
            Date fromDate,
            Date toDate,
            TimeFrame interval,
            boolean continuous,
            Map<String, Object> additionalParams,
            String targetProviderName,
            boolean isIndexSymbol,
            com.am.marketdata.service.kafka.producer.MarketDataProducer producer) {
        super(persistenceService, providerFactory, retrievalOrder, cacheResults, targetProviderName);
        this.fromDate = fromDate;
        this.toDate = toDate;
        this.interval = interval;
        this.continuous = continuous;
        this.additionalParams = additionalParams != null ? additionalParams : new HashMap<>();
        this.isIndexSymbol = isIndexSymbol;
        this.producer = producer;
    }

    /**
     * Retrieve historical data from cache
     *
     * @param allSymbols       All symbols being requested
     * @param remainingSymbols Set of symbols that still need to be retrieved (will
     *                         be modified)
     * @param timeFrame        The time frame for the data (ignored as we use the
     *                         interval from constructor)
     * @return Map of symbol to historical data
     */
    @Override
    protected Map<String, HistoricalData> retrieveFromCache(List<String> allSymbols, Set<String> remainingSymbols,
            TimeFrame timeFrame) {
        if (remainingSymbols.isEmpty()) {
            return Collections.emptyMap();
        }

        log.info("[CACHE] Attempting to fetch historical data from cache for {} symbols",
                remainingSymbols.size());

        String fromDateStr = dateFormat.format(fromDate);
        String toDateStr = dateFormat.format(toDate);

        // Use batch retrieval with isIndexSymbol parameter
        Map<String, HistoricalData> result = persistenceService.getMarketDataCacheService()
                .getHistoricalDataFromCacheBatch(new ArrayList<>(remainingSymbols), interval, fromDateStr, toDateStr,
                        isIndexSymbol);

        // VALIDATION: Strict Date Range Check
        // Filter out cached data that does not cover the full requested range
        // This prevents partial cache hits (e.g., finding only 1 month of data when 1
        // year is requested)
        long requiredStartMs = fromDate.getTime();
        long requiredEndMs = toDate.getTime();
        
        // [Intraday validation threshold fix]
        // Indices are stored as daily snapshots (only 2 scheduler points per day) in the database.
        // If the user requests 5m or 1H candles, a 7-day tolerance would allow daily snapshots to pass validation,
        // skipping Upstox fallback. We resolve this by using a strict 30-minute tolerance for intraday intervals
        // to force fallback fetching from the provider when 5m candles are missing.
        // Tolerance is only used for daily/weekly/monthly intervals.
        // For intraday (5m, 1H), we use date-based comparison instead (see below).
        long toleranceMs;
        String val = interval.getApiValue().toLowerCase();
        boolean isIntraday = val.contains("m") || val.contains("h");
        if (!isIntraday) {
            toleranceMs = 7L * 24 * 60 * 60 * 1000; // 7 days tolerance for daily/weekly/monthly charts
        } else {
            toleranceMs = 0; // Not used for intraday — date comparison is used instead
        }

        List<String> keysToRemove = new ArrayList<>();

        for (Map.Entry<String, HistoricalData> entry : result.entrySet()) {
            String symbol = entry.getKey();
            HistoricalData data = entry.getValue();

            if (data == null || data.getDataPoints() == null || data.getDataPoints().isEmpty()) {
                keysToRemove.add(symbol);
                continue;
            }

            List<com.am.common.investment.model.historical.OHLCVTPoint> points = data.getDataPoints();

            // Check start date (ascending order assumed)
            java.time.LocalDateTime firstPointTime = points.get(0).getTime();
            java.time.LocalDateTime lastPointTime = points.get(points.size() - 1).getTime();

            long dataStartMs = firstPointTime.atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();
            long dataEndMs = lastPointTime.atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();

            // Logic:
            // 1. Data Start must be <= Request Start + Tolerance (Data shouldn't start too
            // late)
            // 2. Data End must be >= Request End - Tolerance (Data shouldn't end too early)

            long validationStartMs = getFirstExpectedCandleTimeMs(requiredStartMs);
            long validationEndMs = getLastExpectedCandleTimeMs(requiredEndMs);
            
            // [Flexible Start Check - Intraday & Multi-Day]
            // We disable start-time checks for single-day intraday intervals to show whatever data exists,
            // preventing discards if the ingestion starts slightly late.
            // For multi-day intervals (e.g. 1W with 30m), we verify start date coverage.
            // For daily/weekly/monthly charts, we keep the original tolerance check.
            java.time.ZoneId kolkataZone = java.time.ZoneId.of("Asia/Kolkata");
            boolean isMultiDay = java.time.Instant.ofEpochMilli(fromDate.getTime()).atZone(kolkataZone).toLocalDate()
                    .isBefore(java.time.Instant.ofEpochMilli(toDate.getTime()).atZone(kolkataZone).toLocalDate());
            boolean missingEarlyData;
            if (isMultiDay) {
                java.time.LocalDate firstCandleDate = firstPointTime.toLocalDate();
                java.time.LocalDate expectedStartDate = java.time.Instant.ofEpochMilli(validationStartMs)
                        .atZone(kolkataZone).toLocalDate();
                missingEarlyData = isMissingDailyStart(firstCandleDate, expectedStartDate);
            } else if (isIntraday) {
                missingEarlyData = false;
            } else {
                missingEarlyData = dataStartMs > (validationStartMs + toleranceMs);
            }

            // [Intraday Recent-Data Check - Date Comparison & Session Completion]
            // During market hours, any candle from the target date is accepted.
            // But after market close (past 15:35 IST), an Indian market session must have
            // completed all candles up to the closing bell (~15:25 IST).
            // If the series ended prematurely (e.g. stream dropped at 14:55), mark as missing
            // so provider fallback fetches the full 75-candle finalized session from Upstox.
            boolean missingRecentData;
            if (isIntraday) {
                java.time.LocalDate lastCandleDate = lastPointTime.toLocalDate();
                java.time.LocalDate validationEndDate = java.time.Instant.ofEpochMilli(validationEndMs)
                        .atZone(kolkataZone).toLocalDate();
                if (lastCandleDate.isBefore(validationEndDate)) {
                    missingRecentData = true;
                } else {
                    java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(kolkataZone);
                    boolean sessionEnded = nowIst.toLocalDate().isAfter(validationEndDate)
                            || (nowIst.toLocalDate().isEqual(validationEndDate)
                                    && !nowIst.toLocalTime().isBefore(java.time.LocalTime.of(15, 35)));
                    if (sessionEnded && lastPointTime.toLocalTime().isBefore(java.time.LocalTime.of(15, 20))) {
                        missingRecentData = true;
                    } else {
                        missingRecentData = false;
                    }
                }
            } else {
                // For daily/weekly/monthly candles: use 7-day tolerance timestamp comparison
                missingRecentData = dataEndMs < (validationEndMs - toleranceMs);
            }

            if (missingEarlyData || missingRecentData) {
                log.info("[CACHE_VALIDATION] Partial cache hit detected for {}. Invalidating cache entry. " +
                        "Req: {} to {} (validation target: {} to {}), Found: {} to {}. MissingEarly: {}, MissingRecent: {}",
                        symbol, fromDateStr, toDateStr,
                        new java.sql.Timestamp(validationStartMs), new java.sql.Timestamp(validationEndMs),
                        firstPointTime.toLocalDate(), lastPointTime.toLocalDate(),
                        missingEarlyData, missingRecentData);
                keysToRemove.add(symbol);
            }
        }

        // Remove invalid entries
        for (String key : keysToRemove) {
            result.remove(key);
        }

        if (!result.isEmpty()) {
            remainingSymbols.removeAll(result.keySet());
            log.info("[CACHE] Found valid historical data for {}/{} symbols interval={}",
                    result.size(), allSymbols.size(), interval.getApiValue());
        }

        log.info("[CACHE] {} symbols remaining after cache lookup interval={}", remainingSymbols.size(), interval.getApiValue());

        return result;
    }

    /**
     * Historical data queries local MongoDB/InfluxDB in < 20ms.
     * Disable the <= 5 keyset bypass so local DB candles are always checked first.
     */
    @Override
    protected boolean shouldBypassDatabase(Set<String> remainingKeys, boolean hasGlobalIndex) {
        return false;
    }

    /**
     * Intraday provider calls must stay short; daily session bars need room for
     * instrument resolve + Upstox candle fetch (cold dig often exceeds 1.5s).
     */
    static long providerTimeoutMsForInterval(TimeFrame interval) {
        return providerTimeoutMsForInterval(interval, null, null);
    }

    static long providerTimeoutMsForInterval(TimeFrame interval, Date fromDate, Date toDate) {
        if (interval == null) {
            return 15_000L;
        }
        boolean isMultiDay = false;
        if (fromDate != null && toDate != null) {
            java.time.ZoneId zone = java.time.ZoneId.of("Asia/Kolkata");
            isMultiDay = java.time.Instant.ofEpochMilli(fromDate.getTime()).atZone(zone).toLocalDate()
                    .isBefore(java.time.Instant.ofEpochMilli(toDate.getTime()).atZone(zone).toLocalDate());
        }
        String val = interval.getApiValue() != null ? interval.getApiValue().toLowerCase() : "";
        boolean intraday = (val.contains("m") || val.contains("h")) && !isMultiDay;
        return intraday ? 3_000L : 15_000L;
    }

    /**
     * Retrieve historical data from database
     *
     * @param remainingSymbols Set of symbols that still need to be retrieved (will
     *                         be modified)
     * @param timeFrame        The time frame for the data (ignored as we use the
     *                         interval from constructor)
     * @return Map of symbol to historical data
     */
    @Override
    protected Map<String, HistoricalData> retrieveFromDatabase(Set<String> remainingSymbols, TimeFrame timeFrame) {
        if (remainingSymbols.isEmpty()) {
            return Collections.emptyMap();
        }

        log.info("[DATABASE] Attempting to fetch historical data from database for {} symbols",
                remainingSymbols.size());

        Map<String, HistoricalData> result = new HashMap<>();
        String fromDateStr = dateFormat.format(fromDate);
        String toDateStr = dateFormat.format(toDate);

        List<String> requested = new ArrayList<>(remainingSymbols);
        Map<String, HistoricalData> batchData = databaseBudgetMs > 0
                ? queryWithinBudget(requested, fromDateStr, toDateStr)
                : persistenceService.getHistoricalDataBatch(requested, interval, fromDateStr, toDateStr, isIndexSymbol);
        if (batchData == null || batchData.isEmpty()) {
            log.info("[DATABASE] No historical rows returned for requested batch");
            return result;
        }

        for (Map.Entry<String, HistoricalData> entry : batchData.entrySet()) {
            String symbol = entry.getKey();
            HistoricalData data = entry.getValue();
            try {
                if (data == null || data.getDataPoints() == null || data.getDataPoints().isEmpty()) continue;
                List<com.am.common.investment.model.historical.OHLCVTPoint> points = data.getDataPoints().stream()
                        .filter(point -> point != null && point.getTime() != null)
                        .sorted(Comparator.comparing(com.am.common.investment.model.historical.OHLCVTPoint::getTime))
                        .collect(java.util.stream.Collectors.toList());
                if (points.isEmpty()) continue;
                java.time.LocalDateTime firstPointTime = points.get(0).getTime();
                java.time.LocalDateTime lastPointTime = points.get(points.size() - 1).getTime();
                if (firstPointTime == null || lastPointTime == null) continue;

                long requiredStartMs = fromDate.getTime();
                long requiredEndMs = toDate.getTime();
                String val = interval.getApiValue().toLowerCase();
                boolean isIntraday = val.contains("m") || val.contains("h");
                long toleranceMs = isIntraday ? 0 : 7L * 24 * 60 * 60 * 1000;
                long dataStartMs = firstPointTime.atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();
                long dataEndMs = lastPointTime.atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();
                long validationStartMs = getFirstExpectedCandleTimeMs(requiredStartMs);
                long validationEndMs = getLastExpectedCandleTimeMs(requiredEndMs);

                java.time.ZoneId kolkataZone = java.time.ZoneId.of("Asia/Kolkata");
                boolean isMultiDay = java.time.Instant.ofEpochMilli(fromDate.getTime()).atZone(kolkataZone).toLocalDate()
                        .isBefore(java.time.Instant.ofEpochMilli(toDate.getTime()).atZone(kolkataZone).toLocalDate());
                boolean missingEarlyData;
                if (isMultiDay) {
                    java.time.LocalDate firstCandleDate = firstPointTime.toLocalDate();
                    java.time.LocalDate expectedStartDate = java.time.Instant.ofEpochMilli(validationStartMs)
                            .atZone(kolkataZone).toLocalDate();
                    missingEarlyData = isMissingDailyStart(firstCandleDate, expectedStartDate);
                } else if (isIntraday) {
                    missingEarlyData = false;
                } else {
                    missingEarlyData = dataStartMs > validationStartMs + toleranceMs;
                }

                boolean missingRecentData;
                if (isIntraday) {
                    java.time.LocalDate validationEndDate = java.time.Instant.ofEpochMilli(validationEndMs)
                            .atZone(kolkataZone).toLocalDate();
                    if (lastPointTime.toLocalDate().isBefore(validationEndDate)) {
                        missingRecentData = true;
                    } else {
                        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(kolkataZone);
                        boolean sessionEnded = nowIst.toLocalDate().isAfter(validationEndDate)
                                || (nowIst.toLocalDate().isEqual(validationEndDate)
                                        && !nowIst.toLocalTime().isBefore(java.time.LocalTime.of(15, 35)));
                        missingRecentData = sessionEnded && lastPointTime.toLocalTime().isBefore(java.time.LocalTime.of(15, 20));
                    }
                } else {
                    missingRecentData = dataEndMs < validationEndMs - toleranceMs;
                }

                if (missingEarlyData || missingRecentData) {
                    if (retrievalOrder.contains(DataSourceType.PROVIDER)) {
                        log.info("[DATABASE_PARTIAL_HIT] Incomplete history for {} ({} points, earlyMissing={}, recentMissing={}); falling back to provider",
                                symbol, points.size(), missingEarlyData, missingRecentData);
                        // Do not put in result or remove from remainingSymbols so provider fetches complete series
                    } else {
                        log.debug("[DATABASE_PARTIAL_HIT] Returning stored partial data for {} without provider backfill",
                                symbol);
                        result.put(symbol, data);
                        remainingSymbols.remove(symbol);
                    }
                } else {
                    result.put(symbol, data);
                    remainingSymbols.remove(symbol);
                }
            } catch (Exception e) {
                log.warn("[DATABASE] Error validating batch history for {}: {}", symbol, e.getMessage());
            }
        }

        log.info("[DATABASE] Found historical data for {} symbols in database interval={}", result.size(), interval.getApiValue());
        log.info("[DATABASE] {} symbols remaining after database lookup interval={}", remainingSymbols.size(), interval.getApiValue());

        return result;
    }

    /**
     * Retrieve historical data from provider
     *
     * @param provider The market data provider
     * @param symbols  List of symbols to retrieve
     * @return Map of symbol to historical data
     */
    @Override
    protected Map<String, HistoricalData> retrieveFromProvider(MarketDataProvider provider, List<String> symbols) {
        if (symbols.isEmpty()) {
            return Collections.emptyMap();
        }

        log.info("[PROVIDER] Fetching historical data from provider for {} symbols", symbols.size());

        Map<String, HistoricalData> result = new HashMap<>();
        // Mapper not needed anymore as provider returns the correct model

        int callCount = 0;
        for (String symbol : symbols) {
            try {
                if ("upstox".equalsIgnoreCase(provider.getProviderName())) {
                    if (callCount > 0) {
                        try {
                            Thread.sleep(300); // Respect Upstox rate limits (3 requests/sec to be safe)
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            log.warn("[PROVIDER] Interrupted during historical data fetch sleep");
                            break;
                        }
                    }
                    callCount++;
                }

                // Daily/weekly/monthly candles often need a cold Upstox round-trip + key resolve.
                // Keep a short budget for intraday; allow a longer budget for session bars or multi-day ranges.
                long providerBudgetMs = providerTimeoutMsForInterval(interval, fromDate, toDate);
                java.util.concurrent.CompletableFuture<HistoricalData> fetchFuture = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                        provider.getHistoricalData(symbol, fromDate, toDate, interval, continuous, additionalParams)
                ).orTimeout(providerBudgetMs, java.util.concurrent.TimeUnit.MILLISECONDS);

                HistoricalData historicalData = null;
                try {
                    historicalData = fetchFuture.get();
                } catch (java.util.concurrent.ExecutionException ee) {
                    log.error("[PROVIDER] Error fetching historical data for symbol {}: {}", symbol, ee.getCause() != null ? ee.getCause().getMessage() : ee.getMessage());
                } catch (Exception te) {
                    log.warn("[PROVIDER_TIMEOUT] Provider fetch exceeded {}ms budget for symbol: {}. Falling back to background async backfill.",
                            providerBudgetMs, symbol);
                    triggerSingleFlightBackfill(symbol, dateFormat.format(fromDate), dateFormat.format(toDate));
                }

                if (historicalData != null && historicalData.getDataPoints() != null
                        && !historicalData.getDataPoints().isEmpty()) {
                    // Ensure trading symbol is set
                    if (historicalData.getTradingSymbol() == null || historicalData.getTradingSymbol().isEmpty()) {
                        historicalData.setTradingSymbol(symbol);
                    }
                    result.put(symbol, historicalData);
                    log.debug("[PROVIDER] Successfully fetched historical data for symbol: {}", symbol);
                } else {
                    log.warn("[PROVIDER] No historical data returned for symbol: {}", symbol);
                }
            } catch (Exception e) {
                log.error("[PROVIDER] Error fetching historical data for symbol {}: {}", symbol, e.getMessage(), e);
            }
        }

        log.info("[PROVIDER] Successfully fetched historical data for {}/{} symbols interval={} provider={}",
                result.size(), symbols.size(), interval.getApiValue(), provider.getProviderName());
        return result;
    }

    /**
     * Save historical data to persistence asynchronously (both database and cache)
     *
     * @param data The data to save
     */
    @Override
    protected void saveDataAsync(Map<String, HistoricalData> data) {
        if (data == null || data.isEmpty()) {
            return;
        }

        try {
            log.info("[PROVIDER_ASYNC] Sending {} historical data records to KAFKA for ingestion",
                    data.size());

            if (producer != null) {
                // Use producer to send to Kafka (Fire and Forget)
                producer.sendHistoricalData(data, this.interval, targetProviderName);
                log.info("[PROVIDER_ASYNC] Successfully sent ingestion event to Kafka");
            } else {
                log.warn("[PROVIDER_ASYNC] Kafka producer null/disabled; persisting directly to InfluxDB and Redis");
                data.forEach((symbol, histData) -> {
                    try {
                        persistenceService.saveHistoricalData(symbol, this.interval, histData);
                    } catch (Exception ex) {
                        log.error("[PROVIDER_ASYNC] Error in direct persistence for symbol {}: {}", symbol, ex.getMessage(), ex);
                    }
                });
            }
        } catch (Exception e) {
            log.error("[PROVIDER_ASYNC] FAILED to send historical data to KAFKA: " + e.getMessage(), e);
        }
    }

    /**
     * Update only the cache with the provided historical data, without saving to
     * database
     *
     * @param data The data to update in the cache
     */
    @Override
    protected void updateCacheOnly(Map<String, HistoricalData> data) {
        if (data == null || data.isEmpty()) {
            return;
        }

        try {
            // Submit this already-fetched response as one multi-symbol pipeline;
            // this remains cache-only and never writes to the primary database.
            persistenceService.getMarketDataCacheService().cacheHistoricalDataBatch(data, interval);
            log.debug("Submitted historical cache batch for {} symbols at interval {}", data.size(), interval);
        } catch (Exception e) {
            log.error("Error updating cache with historical data: {}", e.getMessage(), e);
        }
    }

    /**
     * Builder for HistoricalDataRetriever
     */
    // No queue: if timed-out Influx calls are still unwinding, subsequent requests
    // go straight to the existing provider fallback instead of piling up DB work.
    private static final java.util.concurrent.ExecutorService BUDGETED_DATABASE =
            new java.util.concurrent.ThreadPoolExecutor(2, 2, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
                    new java.util.concurrent.SynchronousQueue<>(), task -> {
                        Thread thread = new Thread(task, "historical-budgeted-database");
                        thread.setDaemon(true);
                        return thread;
                    });
    private long databaseBudgetMs;

    private Map<String, HistoricalData> queryWithinBudget(List<String> symbols, String from, String to) {
        java.util.concurrent.Future<Map<String, HistoricalData>> query;
        try {
            query = BUDGETED_DATABASE.submit(() ->
                    persistenceService.getHistoricalDataBatch(symbols, interval, from, to, isIndexSymbol));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("[DATABASE] Budgeted historical workers busy; using fallback");
            return Collections.emptyMap();
        }
        try {
            return query.get(databaseBudgetMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            query.cancel(true);
            log.warn("[DATABASE] Historical lookup exceeded {}ms; using fallback", databaseBudgetMs);
            return Collections.emptyMap();
        } catch (InterruptedException e) {
            query.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Historical request interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            log.warn("[DATABASE] Budgeted historical lookup failed; using fallback", e.getCause());
            return Collections.emptyMap();
        }
    }

    public static class Builder extends AbstractBuilder<String, HistoricalData, Builder, HistoricalDataRetriever> {
        private Date fromDate;
        private Date toDate;
        private TimeFrame interval;
        private boolean continuous;
        private Map<String, Object> additionalParams;
        private boolean isIndexSymbol;
        private long databaseBudgetMs;

        public Builder databaseBudgetMs(long databaseBudgetMs) {
            this.databaseBudgetMs = databaseBudgetMs;
            return this;
        }
        private com.am.marketdata.service.kafka.producer.MarketDataProducer producer;

        public Builder producer(com.am.marketdata.service.kafka.producer.MarketDataProducer producer) {
            this.producer = producer;
            return this;
        }

        public Builder fromDate(Date fromDate) {
            this.fromDate = fromDate;
            return this;
        }

        public Builder toDate(Date toDate) {
            this.toDate = toDate;
            return this;
        }

        public Builder interval(TimeFrame interval) {
            this.interval = interval;
            return this;
        }

        public Builder continuous(boolean continuous) {
            this.continuous = continuous;
            return this;
        }

        public Builder additionalParams(Map<String, Object> additionalParams) {
            this.additionalParams = additionalParams;
            return this;
        }

        public Builder isIndexSymbol(boolean isIndexSymbol) {
            this.isIndexSymbol = isIndexSymbol;
            return this;
        }

        @Override
        public HistoricalDataRetriever build() {
            if (persistenceService == null) {
                throw new IllegalStateException("PersistenceService must be provided");
            }
            if (providerFactory == null) {
                throw new IllegalStateException("ProviderFactory must be provided");
            }
            if (fromDate == null) {
                throw new IllegalStateException("FromDate must be provided");
            }
            if (toDate == null) {
                throw new IllegalStateException("ToDate must be provided");
            }
            if (interval == null) {
                throw new IllegalStateException("Interval must be provided");
            }

            // Producer is optional now
            // if (producer == null) {
            // throw new IllegalStateException("MarketDataProducer must be provided");
            // }

            HistoricalDataRetriever retriever = new HistoricalDataRetriever(
                    persistenceService,
                    providerFactory,
                    retrievalOrder,
                    cacheResults != null ? cacheResults : true,
                    fromDate,
                    toDate,
                    interval,
                    continuous,
                    additionalParams,
                    targetProviderName,
                    isIndexSymbol,
                    producer);
            retriever.databaseBudgetMs = databaseBudgetMs;
            return retriever;
        }
    }

    private long getFirstExpectedCandleTimeMs(long requestedFromDateMs) {
        java.time.ZonedDateTime requestDateTime = java.time.Instant.ofEpochMilli(requestedFromDateMs)
                .atZone(java.time.ZoneId.of("Asia/Kolkata"));
        java.time.LocalDate requestDate = requestDateTime.toLocalDate();
        
        // Roll forward to Monday if start date is on weekend
        java.time.LocalDate targetDate = requestDate;
        if (requestDate.getDayOfWeek() == java.time.DayOfWeek.SATURDAY) {
            targetDate = requestDate.plusDays(2);
        } else if (requestDate.getDayOfWeek() == java.time.DayOfWeek.SUNDAY) {
            targetDate = requestDate.plusDays(1);
        }
        
        java.time.LocalDateTime startDateTime = java.time.LocalDateTime.of(targetDate, java.time.LocalTime.of(9, 15));
        return startDateTime.atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();
    }

    /**
     * Daily history is validated against trading sessions, not calendar days.
     * The first stored candle may therefore be after a weekend/holiday boundary;
     * only a gap larger than the existing seven-day tolerance is incomplete.
     */
    static boolean isMissingDailyStart(java.time.LocalDate firstCandleDate,
            java.time.LocalDate expectedStartDate) {
        return firstCandleDate == null || expectedStartDate == null
                || firstCandleDate.isAfter(expectedStartDate.plusDays(7));
    }

    private long getLastExpectedCandleTimeMs(long requestedToDateMs) {
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata"));
        java.time.LocalDate requestedDate = java.time.Instant.ofEpochMilli(requestedToDateMs)
                .atZone(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate();
        java.time.LocalDate today = now.toLocalDate();
        
        // If the requested date is strictly in the past (before today), expect full data for it
        if (requestedDate.isBefore(today)) {
            return requestedToDateMs;
        }
        
        // Otherwise, cap expected end time based on the active trading session
        java.time.LocalTime time = now.toLocalTime();
        
        // Determine the target date for the latest candles
        java.time.LocalDate targetDate = today;
        
        // If it's weekend, roll back to Friday
        if (today.getDayOfWeek() == java.time.DayOfWeek.SATURDAY) {
            targetDate = today.minusDays(1);
        } else if (today.getDayOfWeek() == java.time.DayOfWeek.SUNDAY) {
            targetDate = today.minusDays(2);
        } else if (today.getDayOfWeek() == java.time.DayOfWeek.MONDAY && time.isBefore(java.time.LocalTime.of(9, 15))) {
            targetDate = today.minusDays(3);
        } else if (time.isBefore(java.time.LocalTime.of(9, 15))) {
            targetDate = today.minusDays(1);
            if (targetDate.getDayOfWeek() == java.time.DayOfWeek.SUNDAY) {
                targetDate = targetDate.minusDays(2);
            } else if (targetDate.getDayOfWeek() == java.time.DayOfWeek.MONDAY) {
                targetDate = targetDate.minusDays(3);
            }
        }
        
        // Determine the target time
        java.time.LocalDateTime targetDateTime;
        if (today.equals(targetDate) && time.isAfter(java.time.LocalTime.of(9, 15)) && time.isBefore(java.time.LocalTime.of(15, 30))) {
            targetDateTime = java.time.LocalDateTime.of(targetDate, time);
        } else {
            targetDateTime = java.time.LocalDateTime.of(targetDate, java.time.LocalTime.of(15, 30));
        }
        
        return targetDateTime.atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();
    }

    /**
     * Triggers a Single-Flight background backfill for a missing historical data gap.
     * Prevents duplicate HTTP requests to Upstox when multiple requests arrive concurrently for the same range.
     */
    private void triggerSingleFlightBackfill(String symbol, String fromDateStr, String toDateStr) {
        if (!retrievalOrder.contains(DataSourceType.PROVIDER)) {
            log.debug("[SINGLE_FLIGHT_SKIP] Provider backfill disabled for this historical read symbol={}", symbol);
            return;
        }
        String backfillKey = symbol + ":" + interval.getApiValue() + ":" + fromDateStr + ":" + toDateStr;

        // Try putting key into activeBackfills map. If non-null, another thread is already backfilling this gap!
        if (activeBackfills.putIfAbsent(backfillKey, Boolean.TRUE) != null) {
            log.info("[SINGLE_FLIGHT_SKIP] Single-Flight backfill already in progress for key: {}. Skipping duplicate provider fetch.", backfillKey);
            return;
        }

        log.info("[SINGLE_FLIGHT_TRIGGER] Initiating async Single-Flight backfill for key: {}", backfillKey);
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            boolean permitAcquired = false;
            try {
                // Acquire permit from shared RateLimiter (max 3 req/sec to Upstox)
                permitAcquired = upstoxRateLimiter.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS);
                if (!permitAcquired) {
                    log.warn("[SINGLE_FLIGHT_RATE_LIMIT] Timed out waiting for Upstox rate limiter permit for key: {}", backfillKey);
                    return;
                }

                MarketDataProvider provider = providerFactory.getProvider(targetProviderName != null ? targetProviderName : "upstox");
                if (provider != null) {
                    log.info("[SINGLE_FLIGHT_EXEC] Fetching gap data from provider for symbol: {} interval: {}", symbol, interval.getApiValue());
                    HistoricalData historicalData = provider.getHistoricalData(symbol, fromDate, toDate, interval, continuous, additionalParams);

                    if (historicalData != null && historicalData.getDataPoints() != null && !historicalData.getDataPoints().isEmpty()) {
                        log.info("[SINGLE_FLIGHT_SUCCESS] Backfilled {} data points for symbol: {}. Saving asynchronously.",
                                historicalData.getDataPointCount(), symbol);
                        saveDataAsync(Collections.singletonMap(symbol, historicalData));
                    }
                }
            } catch (Exception e) {
                log.error("[SINGLE_FLIGHT_ERROR] Failed async gap backfill for key: " + backfillKey, e);
            } finally {
                if (permitAcquired) {
                    // Release rate limiter permit after short delay to maintain steady 3 req/sec throttle
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ignored) {}
                    upstoxRateLimiter.release();
                }
                // ALWAYS remove key from activeBackfills map in finally block to prevent permanent locks on exceptions
                activeBackfills.remove(backfillKey);
                log.debug("[SINGLE_FLIGHT_CLEANUP] Released Single-Flight lock for key: {}", backfillKey);
            }
        });
    }

    /**
     * Create a new builder for HistoricalDataRetriever
     *
     * @return A new builder instance
     */
    public static Builder builder() {
        return new Builder();
    }
}
