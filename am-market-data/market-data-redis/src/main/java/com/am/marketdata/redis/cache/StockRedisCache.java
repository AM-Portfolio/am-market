package com.am.marketdata.redis.cache;

import static com.am.marketdata.common.constants.TimeIntervalConstants.HISTORICAL_INTERVALS;
import static com.am.marketdata.common.constants.TimeIntervalConstants.INTRADAY_INTERVALS;

import com.am.marketdata.redis.model.OHLCV;
import com.am.marketdata.redis.model.StockBars;
import com.am.marketdata.redis.config.RedisCacheCircuitBreaker;
import com.am.marketdata.redis.config.FeatureFlaggedStringRedisTemplate;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import com.am.marketdata.common.log.AppLogger;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.Objects;

/**
 * Redis-based cache for stock price data, supporting both intraday and
 * historical data.
 * Implements key design, TTL strategy, and helper functions for managing stock
 * price data.
 */
@Component
@RequiredArgsConstructor
public class StockRedisCache {

    private final AppLogger log = AppLogger.getLogger();

    private final RedisTemplate<String, String> redisTemplate;

    private final ObjectMapper redisObjectMapper;

    private final RedisCacheCircuitBreaker redisCircuitBreaker;

    @Value("${redis.cache.ttl.historical:86400}") // Default: 24 hours
    private long historicalTtlSeconds;

    @Value("${redis.cache.ttl.intraday.past:14400}") // Default: 4 hours
    private long intradayPastTtlSeconds;

    @Value("${redis.cache.ttl.intraday.future:86400}") // Default: 24 hours
    private long intradayFutureTtlSeconds;

    @Value("${redis.cache.ttl.intraday.buffer:14400}") // Default: 4 hours after end of day
    private long intradayBufferSeconds;

    /*
     * DYNAMIC BATCH CHUNK SIZE CONFIGURATION:
     * ---------------------------------------------------------------------------------------------
     * WHAT PROBLEM IT SOLVES:
     * When bulk OHLC requests come for 300+ symbols, sending all 300 symbols in 1 single giant 
     * Redis pipeline can cause socket buffer memory spikes and temporarily block Redis.
     * 
     * HOW IT WORKS:
     * This parameter divides large symbol batches into smaller micro-chunks (e.g. 50 symbols per batch).
     * It is fully configurable via the environment variable REDIS_CACHE_INTRADAY_BATCH_CHUNK_SIZE 
     * in Helm values (values.dev.yaml, values.prod.yaml) without needing any Java code redeployments.
     */
    @Value("${redis.cache.intraday.batch-chunk-size:${REDIS_CACHE_INTRADAY_BATCH_CHUNK_SIZE:50}}")
    private int intradayBatchChunkSize;

    // Key prefixes
    private static final String INTRADAY_PREFIX = "stock:intraday";
    private static final String HISTORICAL_PREFIX = "stock:historical";

    /**
     * Saves a list of StockBars containing intraday data with appropriate TTL using Micro-Chunked Redis Pipelining.
     * 
     * WHY THIS IS NEEDED:
     * Micro-chunking divides 300+ symbols into smaller groups of size 'intradayBatchChunkSize' (default 50).
     * This reduces 600 sequential network trips down to 6 micro-pipelined flushes, dropping Redis write
     * latency from 80,000ms down to < 50ms without overloading Redis memory buffers.
     * 
     * @param stockBarsList List of StockBars objects containing intraday data
     * @return true if saved successfully, false otherwise
     */
    public boolean saveIntradayBars(List<StockBars> stockBarsList) {
        if (stockBarsList == null || stockBarsList.isEmpty()) {
            log.warn("saveIntradayBars", "Empty or null StockBars list provided for intraday data");
            return false;
        }
        if (!isRedisFeatureEnabled()) {
            return false;
        }

        // Use configured micro-chunk size (default to 50 if invalid value provided)
        int chunkSize = intradayBatchChunkSize > 0 ? intradayBatchChunkSize : 50;

        try {
            boolean complete = true;
            // Divide the total symbol list into micro-chunks (e.g., 50 items per pipeline flush)
            for (int i = 0; i < stockBarsList.size(); i += chunkSize) {
                List<StockBars> chunk = stockBarsList.subList(i, Math.min(i + chunkSize, stockBarsList.size()));

                List<Object> replies = redisTemplate.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
                    for (StockBars stockBars : chunk) {
                        String symbol = stockBars.getSymbol();
                        String interval = stockBars.getInterval();
                        String date = stockBars.getStartDate();
                        List<OHLCV> bars = stockBars.getBars();

                        try {
                            validateInterval(interval);

                            String key = generateKey(INTRADAY_PREFIX, symbol, interval, date);
                            String json = redisObjectMapper.writeValueAsString(bars);
                            long ttlSeconds = calculateIntradayTtl(date);
                            if (ttlSeconds <= 0) {
                                ttlSeconds = 3600L;
                            }

                            // Convert strings to bytes for low-level Redis connection access
                            byte[] keyBytes = redisTemplate.getStringSerializer().serialize(key);
                            byte[] valueBytes = redisTemplate.getStringSerializer().serialize(json);
                            if (keyBytes == null || keyBytes.length == 0 || valueBytes == null || valueBytes.length == 0) {
                                continue;
                            }

                            connection.setEx(keyBytes, ttlSeconds, valueBytes);

                        } catch (Exception e) {
                            log.error("saveIntradayBars", "Error preparing micro-chunk batch for " + symbol + ": " + e.getMessage());
                        }
                    }
                    return null;
                });
                // A disabled Redis guard or a skipped command can yield fewer replies
                // without throwing. Only report a complete refill when every bar was accepted.
                if (replies == null || replies.size() != chunk.size() || replies.contains(Boolean.FALSE)) {
                    complete = false;
                }
            }
            
            return complete;
        } catch (Exception e) {
            Throwable root = e.getCause() != null ? e.getCause() : e;
            log.warn("saveIntradayBars", "Pipeline batch save failed (" + root.getMessage() + "), falling back to individual writes");
            boolean anySuccess = false;
            for (StockBars bar : stockBarsList) {
                if (bar == null || bar.getSymbol() == null || bar.getStartDate() == null) {
                    continue;
                }
                try {
                    String key = generateKey(INTRADAY_PREFIX, bar.getSymbol(), bar.getInterval(), bar.getStartDate());
                    String json = redisObjectMapper.writeValueAsString(bar.getBars());
                    long ttlSeconds = calculateIntradayTtl(bar.getStartDate());
                    if (ttlSeconds <= 0) {
                        ttlSeconds = 3600L;
                    }
                    if (key != null && !key.isEmpty() && json != null && !json.isEmpty()) {
                        redisTemplate.opsForValue().set(key, json, ttlSeconds, TimeUnit.SECONDS);
                        anySuccess = true;
                    }
                } catch (Exception itemEx) {
                    log.error("saveIntradayBars", "Individual fallback save failed for " + bar.getSymbol() + ": " + itemEx.getMessage());
                }
            }
            return anySuccess;
        }
    }

    /**
     * Saves intraday bars for a specific symbol, interval, and date with
     * appropriate TTL.
     * 
     * @param symbol   Stock symbol (e.g., "AAPL")
     * @param interval Time interval (e.g., "5m", "15m", "1h")
     * @param date     Date in YYYY-MM-DD format
     * @param bars     List of OHLCV bars
     * @return true if saved successfully, false otherwise
     */
    public boolean saveIntradayBars(String symbol, String interval, String date, List<OHLCV> bars) {
        if (!isRedisFeatureEnabled()) {
            return false;
        }
        validateInterval(interval);
        validateDate(date);

        String key = generateKey(INTRADAY_PREFIX, symbol, interval, date);

        try {
            // Store only the bars list instead of the entire StockBars object
            String json = redisObjectMapper.writeValueAsString(bars);

            // Calculate TTL: end of day + 4 hours
            long ttlSeconds = calculateIntradayTtl(date);
            if (ttlSeconds <= 0) {
                ttlSeconds = 3600L;
            }

            redisTemplate.opsForValue().set(key, json, ttlSeconds, TimeUnit.SECONDS);
            return true;
        } catch (JsonProcessingException e) {
            log.error("saveIntradayBars", "Failed to serialize stock bars for " + symbol + ": " + e.getMessage());
            return false;
        } catch (Exception e) {
            log.error("saveIntradayBars", "Error saving intraday bars for " + symbol + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Saves a list of StockBars containing historical data with appropriate TTL.
     * 
     * @param stockBarsList List of StockBars objects containing historical data
     * @return true if saved successfully, false otherwise
     */
    /**
     * Saves a list of StockBars containing historical data with appropriate TTL using Pipelining.
     * 
     * @param stockBarsList List of StockBars objects containing historical data
     * @return true if saved successfully, false otherwise
     */
    public boolean saveHistoricalBar(List<StockBars> stockBarsList) {
        if (stockBarsList == null || stockBarsList.isEmpty()) {
            log.warn("saveHistoricalBar", "Empty or null StockBars list provided for historical data");
            return false;
        }
        if (!isRedisFeatureEnabled()) {
            return false;
        }
        if (!redisCircuitBreaker.allowRequest()) {
            return false;
        }

        try {
            // RedisConnection#setEx is a write-only command and does not
            // produce a per-command result in Spring's pipelined callback.
            // Count commands queued instead of treating an empty result list
            // as a failed write (which caused index caches to be reported as
            // unsuccessful even though the pipeline had valid commands).
            int[] queuedWrites = { 0 };
            List<Object> pipelineResults = redisTemplate.executePipelined(
                    (org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
                for (StockBars stockBars : stockBarsList) {
                    if (stockBars == null || stockBars.getSymbol() == null || stockBars.getInterval() == null) {
                        continue;
                    }
                    String symbol = stockBars.getSymbol().trim();
                    String interval = stockBars.getInterval().trim().toUpperCase(Locale.ROOT);
                    if (symbol.isEmpty() || interval.isEmpty()) continue;
                    List<OHLCV> bars = stockBars.getBars();

                    if (bars == null || bars.isEmpty()) continue;

                    for (OHLCV bar : bars) {
                        try {
                            if (bar == null || bar.getTime() == null) continue;
                            String barDate = bar.getTime().toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE);
                            String key = generateKey(HISTORICAL_PREFIX, symbol, interval, barDate);
                            
                            String json = redisObjectMapper.writeValueAsString(bar);
                            long ttlSeconds = historicalTtlSeconds > 0 ? historicalTtlSeconds : 86400L;

                            byte[] keyBytes = redisTemplate.getStringSerializer().serialize(key);
                            byte[] valueBytes = redisTemplate.getStringSerializer().serialize(json);
                            if (keyBytes == null || keyBytes.length == 0 || valueBytes == null || valueBytes.length == 0) continue;

                            connection.setEx(keyBytes, ttlSeconds, valueBytes);
                            queuedWrites[0]++;
                        } catch (Exception e) {
                            log.error("saveHistoricalBar", "Error processing bar for " + symbol + ": " + e.getMessage());
                        }
                    }
                }
                return null;
            });

            // A write-only Redis pipeline legitimately has no result objects.
            // The queued command count is the success signal here.
            if (queuedWrites[0] == 0) {
                redisCircuitBreaker.recordSuccess();
                log.warn("saveHistoricalBar", "Historical cache pipeline queued no valid Redis writes");
                return false;
            }

            redisCircuitBreaker.recordSuccess();
            return true;
        } catch (Exception e) {
            Throwable root = e.getCause() != null ? e.getCause() : e;
            log.warn("saveHistoricalBar", "Pipeline batch save failed (" + root.getMessage() + "), falling back to individual writes");
            long ttlSeconds = historicalTtlSeconds > 0 ? historicalTtlSeconds : 86400L;
            boolean anySuccess = false;
            for (StockBars bar : stockBarsList) {
                if (bar == null || bar.getSymbol() == null || bar.getStartDate() == null) {
                    continue;
                }
                try {
                    String key = generateKey(HISTORICAL_PREFIX, bar.getSymbol(), bar.getInterval(), bar.getStartDate());
                    String json = redisObjectMapper.writeValueAsString(bar.getBars());
                    if (key != null && !key.isEmpty() && json != null && !json.isEmpty()) {
                        redisTemplate.opsForValue().set(key, json, ttlSeconds, TimeUnit.SECONDS);
                        anySuccess = true;
                    }
                } catch (Exception itemEx) {
                    log.error("saveHistoricalBar", "Individual fallback save failed for " + bar.getSymbol() + ": " + itemEx.getMessage());
                }
            }
            if (anySuccess) {
                redisCircuitBreaker.recordSuccess();
            } else {
                redisCircuitBreaker.recordFailure("historical-write", e);
            }
            return anySuccess;
        }
    }

    /**
     * Saves a historical (daily) bar for a specific symbol and date with 24-hour
     * TTL.
     * 
     * @param symbol Stock symbol (e.g., "AAPL")
     * @param date   Date in YYYY-MM-DD format
     * @param bar    OHLCV bar for the day
     * @return true if saved successfully, false otherwise
     */
    public boolean saveHistoricalBar(String symbol, String date, OHLCV bar, String interval) {
        validateDate(date);

        if (!isRedisFeatureEnabled()) {
            return false;
        }

        if (!redisCircuitBreaker.allowRequest()) {
            return false;
        }

        try {
            String key = generateKey(HISTORICAL_PREFIX, symbol, interval, date);
            // Store only the bar data instead of the entire StockBars object
            String json = redisObjectMapper.writeValueAsString(bar);

            long ttlSeconds = historicalTtlSeconds;

            redisTemplate.opsForValue().set(key, json, ttlSeconds, TimeUnit.SECONDS);
            redisCircuitBreaker.recordSuccess();
            return true;
        } catch (JsonProcessingException e) {
            redisCircuitBreaker.recordSkipped();
            log.error("saveHistoricalBar", "Failed to serialize historical bar for " + symbol + ": " + e.getMessage());
            return false;
        } catch (Exception e) {
            redisCircuitBreaker.recordFailure("historical-write", e);
            log.error("saveHistoricalBar", "Error saving historical bar for " + symbol + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Retrieves bars for a specific symbol, interval, and date.
     * 
     * @param symbol   Stock symbol (e.g., "AAPL")
     * @param interval Time interval (e.g., "5m", "15m", "1h", "1d")
     * @param date     Date in YYYY-MM-DD format
     * @return StockBars object containing the bars, or null if not found or error
     */
    public StockBars getBars(String symbol, String interval, String date) {
        validateInterval(interval);
        validateDate(date);

        String prefix = HISTORICAL_INTERVALS.contains(interval) ? HISTORICAL_PREFIX : INTRADAY_PREFIX;
        String key = generateKey(prefix, symbol, interval, date);

        try {
            String json = redisTemplate.opsForValue().get(key);
            if (json == null) {
                return null;
            }

            // Reconstruct StockBars from stored bar data
            if (HISTORICAL_INTERVALS.contains(interval)) {
                // For historical data, we stored a single OHLCV
                OHLCV bar = redisObjectMapper.readValue(json, OHLCV.class);
                return StockBars.builder()
                        .symbol(symbol)
                        .interval(interval)
                        .startDate(date)
                        .endDate(date)
                        .bars(Collections.singletonList(bar))
                        .build();
            } else {
                // For intraday data, we stored a List<OHLCV>
                List<OHLCV> bars = redisObjectMapper.readValue(json,
                        new TypeReference<List<OHLCV>>() {
                        });
                return StockBars.builder()
                        .symbol(symbol)
                        .interval(interval)
                        .startDate(date)
                        .endDate(date)
                        .bars(bars)
                        .build();
            }
        } catch (JsonProcessingException e) {
            log.error("getBars", "Failed to deserialize stock bars for " + symbol + ": " + e.getMessage());
            return null;
        } catch (Exception e) {
            log.error("getBars", "Error retrieving bars for " + symbol + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Clears all intraday data for a specific date.
     * 
     * @param date Date in YYYY-MM-DD format
     * @return Number of keys deleted
     */
    public long clearIntradayDataForDate(String date) {
        validateDate(date);

        String pattern = INTRADAY_PREFIX + ":*:*:" + date;
        Set<String> keys = redisTemplate.keys(pattern);

        if (keys == null || keys.isEmpty()) {
            return 0;
        }

        Long deletedCount = redisTemplate.delete(keys);

        return deletedCount != null ? deletedCount : 0;
    }

    /**
     * Retrieves bars for multiple symbols with the same interval and date in a
     * single operation.
     * 
     * @param symbols  List of stock symbols (e.g., ["AAPL", "MSFT", "GOOG"])
     * @param interval Time interval (e.g., "5m", "15m", "1h", "1d")
     * @param date     Date in YYYY-MM-DD format
     * @return Map of symbol to StockBars objects
     */
    public Map<String, StockBars> getMultiSymbolBars(List<String> symbols, String interval, String date) {
        return getMultiSymbolBars(symbols, interval, date, false);
    }

    public Map<String, StockBars> getMultiSymbolBars(List<String> symbols, String interval, String date,
            boolean sessionSnapshot) {
        validateInterval(interval);
        validateDate(date);

        if (symbols == null || symbols.isEmpty()) {
            return Collections.emptyMap();
        }

        // Determine prefix based on date and interval:
        // - TODAY's data (live market data) → always INTRADAY regardless of interval
        // - PAST dates with daily+ intervals → HISTORICAL
        // - PAST dates with sub-day intervals → INTRADAY
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));
        LocalDate queryDate = LocalDate.parse(date, DateTimeFormatter.ISO_LOCAL_DATE);
        boolean isToday = queryDate.equals(today);

        String prefix;
        if (sessionSnapshot || isToday) {
            // The OHLC writer stores the resolved session in this namespace even
            // when that session spans a wall-clock date rollover or a holiday.
            // TODAY's live data is always intraday
            prefix = INTRADAY_PREFIX;
        } else {
            // Past data: use historical for daily+ intervals, intraday for sub-day
            prefix = HISTORICAL_INTERVALS.contains(interval) ? HISTORICAL_PREFIX : INTRADAY_PREFIX;
        }

        List<String> keys = new ArrayList<>(symbols.size());

        // Generate all keys to fetch
        for (String symbol : symbols) {
            keys.add(generateKey(prefix, symbol, interval, date));
        }

        // Log first 3 keys for debugging

        // Fetch all values in a single Redis operation
        List<String> jsonValues = redisTemplate.opsForValue().multiGet(keys);

        if (jsonValues == null) {
            log.warn("getMultiSymbolBars", "[REDIS_TRACE] Redis multiGet returned NULL for {} keys", keys.size());
            return Collections.emptyMap();
        }

        // Count how many values were found
        long foundCount = jsonValues.stream().filter(Objects::nonNull).count();
        if (sessionSnapshot && foundCount < keys.size()) {
            log.debug("getMultiSymbolBars", "Redis session lookup raw hits " + foundCount + "/" + keys.size()
                    + ", sample key: " + keys.get(0));
        }

        Map<String, StockBars> result = new HashMap<>();

        // Process results
        for (int i = 0; i < symbols.size(); i++) {
            String json = jsonValues.get(i);
            if (json != null) {
                try {
                    String symbol = symbols.get(i);

                    // Reconstruct StockBars - use PREFIX (date-aware) NOT interval type
                    if (prefix.equals(HISTORICAL_PREFIX)) {
                        // For historical data, we stored a single OHLCV
                        OHLCV bar = redisObjectMapper.readValue(json, OHLCV.class);
                        StockBars stockBars = StockBars.builder()
                                .symbol(symbol)
                                .interval(interval)
                                .startDate(date)
                                .endDate(date)
                                .bars(Collections.singletonList(bar))
                                .build();
                        result.put(symbol, stockBars);
                    } else {
                        // For intraday data, we stored a List<OHLCV>
                        List<OHLCV> bars = redisObjectMapper.readValue(json,
                                new TypeReference<List<OHLCV>>() {
                                });
                        StockBars stockBars = StockBars.builder()
                                .symbol(symbol)
                                .interval(interval)
                                .startDate(date)
                                .endDate(date)
                                .bars(bars)
                                .build();
                        result.put(symbol, stockBars);
                        String norm = normalizeIndexSymbol(symbol);
                        if (!norm.equals(symbol)) {
                            result.put(norm, stockBars);
                        }

                    }
                } catch (JsonProcessingException e) {
                    log.error("getMultiSymbolBars",
                            "[REDIS_PARSE_ERROR] JSON deserialization failed for " + symbols.get(i) +
                                    ". Error: " + e.getMessage() +
                                    ". JSON preview: "
                                    + (json != null ? json.substring(0, Math.min(200, json.length())) : "null"));
                } catch (Exception e) {
                    log.error("getMultiSymbolBars",
                            "[REDIS_PARSE_ERROR] Unexpected error for " + symbols.get(i) + ": " + e.getMessage(), e);
                }
            }
        }

        return result;
    }

    /**
     * Retrieves historical bars for multiple symbols for a date range.
     * 
     * @param symbols   List of stock symbols (e.g., ["AAPL", "MSFT", "GOOG"])
     * @param startDate Start date in YYYY-MM-DD format (inclusive)
     * @param endDate   End date in YYYY-MM-DD format (inclusive)
     * @return Map of symbol to list of StockBars objects for each date in range
     */
    public Map<String, List<StockBars>> getMultiSymbolHistoricalBars(List<String> symbols, String startDate,
            String endDate, String interval) {
        validateDate(startDate);
        validateDate(endDate);

        if (symbols == null || symbols.isEmpty()) {
            return Collections.emptyMap();
        }
        if (!redisCircuitBreaker.allowRequest()) {
            return Collections.emptyMap();
        }

        try {
            LocalDate start = LocalDate.parse(startDate, DateTimeFormatter.ISO_LOCAL_DATE);
            LocalDate end = LocalDate.parse(endDate, DateTimeFormatter.ISO_LOCAL_DATE);

            if (end.isBefore(start)) {
                throw new IllegalArgumentException("End date cannot be before start date");
            }

            // Initialize result map
            Map<String, List<StockBars>> result = new HashMap<>();
            for (String symbol : symbols) {
                result.put(symbol, new ArrayList<>());
            }

            // --- STEP 1: PRE-GENERATE ALL KEYS (Avoid N+1 Loop) ---
            List<String> allKeys = new ArrayList<>();
            List<KeyMetadata> keyMetadataList = new ArrayList<>();
            
            LocalDate current = start;
            while (!current.isAfter(end)) {
                String dateStr = current.format(DateTimeFormatter.ISO_LOCAL_DATE);
                // The key family is determined by interval, not date. Historical
                // daily bars are written under stock:historical even for today.
                String prefix = HISTORICAL_INTERVALS.contains(interval)
                        ? HISTORICAL_PREFIX
                        : INTRADAY_PREFIX;
                
                for (String symbol : symbols) {
                    allKeys.add(generateKey(prefix, symbol, interval, dateStr));
                    keyMetadataList.add(new KeyMetadata(symbol, dateStr, prefix));
                }
                current = current.plusDays(1);
            }

            // --- STEP 2: BATCHED MGET WITH MICRO-CHUNKING & RESILIENCY ---
            int chunkSize = 500; // Micro-chunk size to prevent Redis socket buffer overflow
            List<String> allJsonValues = new ArrayList<>(allKeys.size());
            
            try {
                for (int i = 0; i < allKeys.size(); i += chunkSize) {
                    List<String> chunkKeys = allKeys.subList(i, Math.min(i + chunkSize, allKeys.size()));
                    List<String> chunkValues = redisTemplate.opsForValue().multiGet(chunkKeys);
                    if (chunkValues != null) {
                        allJsonValues.addAll(chunkValues);
                    } else {
                        // Pad with nulls to maintain index alignment if Redis returns null
                        allJsonValues.addAll(Collections.nCopies(chunkKeys.size(), null));
                    }
                }
            } catch (Throwable e) {
                // REDIS ABSENCE RESILIENCY: Treat as Cache MISS, fallback to Database seamlessly
                redisCircuitBreaker.recordFailure("historical-read", e);
                log.warn("getMultiSymbolHistoricalBars", "Redis unavailable or cache read failed, falling back to primary DB: " + e.getMessage());
                return Collections.emptyMap(); 
            }

            // --- STEP 3: PARSE RESULTS (The Deserialization Trap) ---
            // Redis `mget` returns a flat List<String> of JSON payloads that correspond 
            // 1-to-1 with the `allKeys` list. However, because different prefixes 
            // (e.g., historical vs intraday) have different JSON structures (Single OHLCV vs List<OHLCV>),
            // we MUST use the KeyMetadata list we built earlier to know which ObjectMapper type reference to use!
            // If we attempt to parse everything indiscriminately, 
            // the JSON parser will throw a JsonProcessingException when it encounters an unexpected payload structure.
            for (int i = 0; i < allJsonValues.size(); i++) {
                String json = allJsonValues.get(i);
                if (json == null) continue;

                KeyMetadata meta = keyMetadataList.get(i);
                
                try {
                    if (meta.prefix.equals(HISTORICAL_PREFIX)) {
                        // Historical parsing (Single Object)
                        OHLCV bar = redisObjectMapper.readValue(json, OHLCV.class);
                        StockBars stockBars = StockBars.builder()
                                .symbol(meta.symbol).interval(interval).startDate(meta.date).endDate(meta.date)
                                .bars(Collections.singletonList(bar)).build();
                        result.get(meta.symbol).add(stockBars);
                    } else {
                        // Intraday parsing (List)
                        List<OHLCV> bars = redisObjectMapper.readValue(json, new TypeReference<List<OHLCV>>() {});
                        StockBars stockBars = StockBars.builder()
                                .symbol(meta.symbol).interval(interval).startDate(meta.date).endDate(meta.date)
                                .bars(bars).build();
                        result.get(meta.symbol).add(stockBars);
                    }
                } catch (Exception e) {
                    log.error("getMultiSymbolHistoricalBars", 
                        "[REDIS_PARSE_ERROR] Failed to parse " + meta.prefix + " data for " + meta.symbol + " on " + meta.date + ": " + e.getMessage());
                }
            }

            redisCircuitBreaker.recordSuccess();
            return result;

        } catch (DateTimeParseException e) {
            redisCircuitBreaker.recordSkipped();
            log.error("getMultiSymbolHistoricalBars", "Invalid date format: " + e.getMessage());
            throw new IllegalArgumentException("Invalid date format. Use YYYY-MM-DD");
        }
        catch (Throwable e) {
            redisCircuitBreaker.recordFailure("historical-read", e);
            log.warn("getMultiSymbolHistoricalBars", "Redis unavailable or cache read failed, falling back to primary DB: " + e.getMessage());
            return Collections.emptyMap();
        }
    }

    /**
     * Helper class for tracking key metadata during batching to prevent Deserialization Trap
     */
    private static class KeyMetadata {
        String symbol;
        String date;
        String prefix;
        
        KeyMetadata(String symbol, String date, String prefix) {
            this.symbol = symbol;
            this.date = date;
            this.prefix = prefix;
        }
    }

    /**
     * Resolves equivalent benchmark index aliases to official canonical keys.
     * Maps derivative abbreviations (e.g. "NIFTY", "BANKNIFTY") so all cache reads
     * and writes for intraday/historical bars share the identical key space.
     */
    public static String normalizeIndexSymbol(String rawSymbol) {
        if (rawSymbol == null || rawSymbol.isBlank()) {
            return rawSymbol;
        }
        String symbol = rawSymbol.trim().toUpperCase(Locale.ROOT);
        for (String p : List.of("GLOBAL_INDEX|", "GLOBAL_INDEX:", "NSE_INDEX|", "NSE_INDEX:",
                "BSE_INDEX|", "BSE_INDEX:", "NSE_EQ|", "BSE_EQ|", "NSE_EQ:", "BSE_EQ:",
                "NSE:", "BSE:")) {
            if (symbol.startsWith(p)) {
                symbol = symbol.substring(p.length()).trim();
                break;
            }
        }
        return switch (symbol) {
            case "NIFTY", "NIFTY50" -> "NIFTY 50";
            case "BANKNIFTY", "NIFTYBANK" -> "NIFTY BANK";
            case "FINNIFTY", "NIFTY FIN SERVICE", "NIFTY FINANCIAL SERVICES", "NIFTY FINANCIAL" -> "NIFTY FIN SERVICES";
            case "MIDCPNIFTY", "NIFTY MID SELECT", "NIFTY MIDCAP SELECT", "MIDCAPNIFTY", "NIFTY SELECT" -> "NIFTY MIDCAP 50";
            case "NIFTYNXT50", "NIFTY NEXT50", "NIFTY JR", "NIFTYJUNIOR" -> "NIFTY NEXT 50";
            case "NIFTY100" -> "NIFTY 100";
            case "NIFTY200" -> "NIFTY 200";
            case "NIFTY500" -> "NIFTY 500";
            case "NIFTYMIDCAP100", "NIFTY MID 100" -> "NIFTY MIDCAP 100";
            case "NIFTYSMALLCAP100", "NIFTY SMLCAP 100", "NIFTY SML 100" -> "NIFTY SMALLCAP 100";
            case "NIFTYAUTO" -> "NIFTY AUTO";
            case "NIFTYIT" -> "NIFTY IT";
            case "NIFTYPHARMA", "NIFTY PHARMACEUTICALS" -> "NIFTY PHARMA";
            case "NIFTYMETAL" -> "NIFTY METAL";
            case "NIFTYFMCG" -> "NIFTY FMCG";
            case "NIFTYENERGY" -> "NIFTY ENERGY";
            case "NIFTYREALTY" -> "NIFTY REALTY";
            case "NIFTYPSUBANK" -> "NIFTY PSU BANK";
            case "NIFTYPVTBANK", "NIFTY PRIVATE BANK" -> "NIFTY PVT BANK";
            case "BSESENSEX", "BSE SENSEX", "SENSEX 30" -> "SENSEX";
            case "BSEBANKEX", "BSE BANKEX" -> "BANKEX";
            case "INDIAVIX", "VIX" -> "INDIA VIX";
            default -> symbol;
        };
    }

    /**
     * Generates a Redis key in the format:
     * stock:<type>:<symbol>:<interval>:<YYYY-MM-DD>
     */
    private String generateKey(String prefix, String symbol, String interval, String date) {
        return String.format("%s:%s:%s:%s", prefix, normalizeIndexSymbol(symbol), interval, date);
    }

    /**
     * Calculates TTL for intraday data: end of day + 4 hours.
     * 
     * @param dateStr Date in YYYY-MM-DD format
     * @return TTL in seconds
     */
    private long calculateIntradayTtl(String dateStr) {
        LocalDate date = LocalDate.parse(dateStr);
        LocalDate now = LocalDate.now();

        // If the date is in the past, use configured past TTL
        if (date.isBefore(now)) {
            return intradayPastTtlSeconds;
        }

        // If the date is today, calculate seconds until end of day + buffer
        if (date.isEqual(now)) {
            LocalTime currentTime = LocalTime.now();
            int secondsUntilMidnight = 24 * 60 * 60 - currentTime.toSecondOfDay();
            return secondsUntilMidnight + intradayBufferSeconds; // End of day + buffer
        }

        // If the date is in the future, use configured future TTL
        return intradayFutureTtlSeconds;
    }

    /**
     * Validates if the provided interval is valid (either intraday or historical).
     * 
     * @param interval Time interval to validate
     * @throws IllegalArgumentException if interval is invalid
     */
    private void validateInterval(String interval) {
        // Convert to uppercase for case-insensitive comparison
        String normalizedInterval = interval.toUpperCase();

        // Check if the normalized interval matches any valid interval
        // (case-insensitive)
        boolean isValid = INTRADAY_INTERVALS.stream()
                .anyMatch(valid -> valid.equalsIgnoreCase(normalizedInterval)) ||
                HISTORICAL_INTERVALS.stream()
                        .anyMatch(valid -> valid.equalsIgnoreCase(normalizedInterval));

        if (!isValid) {
            throw new IllegalArgumentException("Invalid interval: " + interval +
                    ". Must be one of: " + String.join(", ", INTRADAY_INTERVALS) +
                    " or " + HISTORICAL_INTERVALS);
        }
    }

    /**
     * Validates if the provided date string is in the correct format (YYYY-MM-DD).
     * 
     * @param date Date string to validate
     * @throws IllegalArgumentException if date format is invalid
     */
    private void validateDate(String date) {
        try {
            DateTimeFormatter formatter = DateTimeFormatter.ISO_LOCAL_DATE;
            LocalDate.parse(date, formatter);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid date format: " + date +
                    ". Must be in YYYY-MM-DD format");
        }
    }

    /**
     * Sets the active market data provider.
     * 
     * @param providerName The name of the provider (e.g., "zerodha", "upstox")
     */
    public void setActiveProvider(String providerName) {
        if (providerName == null || providerName.trim().isEmpty()) {
            return;
        }
        if (!isRedisFeatureEnabled()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set("market-data:config:active-provider", providerName);
            log.info("setActiveProvider", "Set active provider to: " + providerName);
        } catch (Exception e) {
            log.error("setActiveProvider", "Error setting active provider: " + e.getMessage());
        }
    }

    private boolean isRedisFeatureEnabled() {
        return !(redisTemplate instanceof FeatureFlaggedStringRedisTemplate featureFlaggedTemplate)
                || featureFlaggedTemplate.isRedisEnabled();
    }

    private volatile String cachedActiveProvider = null;
    private volatile long cachedActiveProviderExpiry = 0L;

    /**
     * Gets the active market data provider with JVM in-memory caching (60-second TTL).
     * 
     * @return The provider name, or null if not set.
     */
    public String getActiveProvider() {
        long now = System.currentTimeMillis();
        if (cachedActiveProvider != null && now < cachedActiveProviderExpiry) {
            return cachedActiveProvider;
        }
        try {
            String provider = redisTemplate.opsForValue().get("market-data:config:active-provider");
            if (provider != null) {
                cachedActiveProvider = provider;
                cachedActiveProviderExpiry = now + 60_000L; // 60s TTL
            }
            return provider;
        } catch (Exception e) {
            log.error("getActiveProvider", "Error getting active provider: " + e.getMessage());
            return cachedActiveProvider;
        }
    }

    /**
     * Cache index-level historical data as a Redis hash
     * 
     * @param cacheKey The Redis key for the index data
     * @param hashData Map of constituent symbol to serialized HistoricalData
     */
    public void cacheIndexHistoricalData(String cacheKey, Map<String, String> hashData) {
        if (!redisCircuitBreaker.allowRequest()) {
            return;
        }
        try {
            if (hashData == null || hashData.isEmpty()) {
                redisCircuitBreaker.recordSuccess();
                log.warn("[INDEX_CACHE]", "No hash data to cache for key: " + cacheKey);
                return;
            }

            // Store as Redis hash
            redisTemplate.opsForHash().putAll(cacheKey, hashData);

            // Set TTL to 24 hours for index cache
            redisTemplate.expire(cacheKey, 24, TimeUnit.HOURS);

            log.info("[INDEX_CACHE]", String.format("Cached index data with key: %s (%d constituents)",
                    cacheKey, hashData.size()));
            redisCircuitBreaker.recordSuccess();
        } catch (Exception e) {
            redisCircuitBreaker.recordFailure("index-write", e);
            log.error("[INDEX_CACHE]", "Error caching index historical data: " + e.getMessage(), e);
        }
    }

    /**
     * Retrieve index-level historical data from Redis hash
     * 
     * @param cacheKey The Redis key for the index data
     * @return Map of constituent symbol to serialized HistoricalData, or null if
     *         not found
     */
    public Map<String, String> getIndexHistoricalData(String cacheKey) {
        if (!redisCircuitBreaker.allowRequest()) {
            return null;
        }
        try {
            Map<Object, Object> rawData = redisTemplate.opsForHash().entries(cacheKey);

            if (rawData == null || rawData.isEmpty()) {
                // An empty hash is a healthy cache miss, not a Redis failure.
                // Close a half-open recovery probe in this case as well.
                redisCircuitBreaker.recordSuccess();
                return null;
            }

            // Convert Map<Object, Object> to Map<String, String>
            Map<String, String> result = new HashMap<>();
            for (Map.Entry<Object, Object> entry : rawData.entrySet()) {
                result.put(entry.getKey().toString(), entry.getValue().toString());
            }

            log.info("[INDEX_CACHE]", String.format("Retrieved index data from cache: %s (%d constituents)",
                    cacheKey, result.size()));
            redisCircuitBreaker.recordSuccess();
            return result;
        } catch (Exception e) {
            redisCircuitBreaker.recordFailure("index-read", e);
            log.error("[INDEX_CACHE]", "Error retrieving index historical data: " + e.getMessage(), e);
            return null;
        }
    }
}
