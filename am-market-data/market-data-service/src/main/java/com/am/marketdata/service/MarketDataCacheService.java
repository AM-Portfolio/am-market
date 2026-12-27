package com.am.marketdata.service;

import com.am.common.investment.model.historical.HistoricalData;
import com.am.common.investment.model.historical.OHLCVTPoint;
import com.am.marketdata.common.model.OHLCQuote;
import com.am.marketdata.common.model.TimeFrame;
import com.marketdata.common.MarketDataProvider;
import com.am.marketdata.common.util.ApplicationContextProvider;
import com.am.marketdata.common.util.MarketDepthFreshness;
import com.am.marketdata.redis.model.OHLCV;
import com.am.marketdata.redis.model.StockBars;
import com.am.marketdata.redis.service.StockCacheService;
import com.am.marketdata.service.util.OfficialClosePolicy;
import com.am.marketdata.redis.util.CacheLoggingUtil;

import com.am.marketdata.common.log.AppLogger;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.am.marketdata.service.model.PreviousCloseDocument;
import com.am.marketdata.service.repo.PreviousCloseRepository;
import com.am.marketdata.service.calendar.MarketCalendarService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.connection.ReturnType;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executor;
import java.util.concurrent.CompletableFuture;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

import java.util.Set;
import java.util.HashSet;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.nio.charset.StandardCharsets;

/**
 * Implementation of MarketDataCacheService for caching market data in Redis
 */
@Service("serviceModuleMarketDataCacheService")
public class MarketDataCacheService {

    private final AppLogger log = AppLogger.getLogger();
    private static final String DEFAULT_INTERVAL = "5m";
    private static final int HISTORICAL_REDIS_PIPELINE_SYMBOL_BATCH_SIZE = 50;
    private static final String WRITE_NEWER_LATEST_PRICE =
            "local old=redis.call('get', KEYS[2]); " +
            "if old and tonumber(old) and tonumber(old) >= tonumber(ARGV[1]) then return 0 end; " +
            "redis.call('setex', KEYS[1], ARGV[2], ARGV[3]); " +
            "redis.call('setex', KEYS[2], ARGV[2], ARGV[1]); return 1";

    private final StockCacheService stockCacheService;
    private final ObjectMapper objectMapper;
    private final RedisTemplate<String, String> redisTemplate;
    private final PreviousCloseRepository previousCloseRepository;
    private final MarketHoursService marketHoursService;
    private final MarketCalendarService marketCalendarService;
    private record SessionClose(LocalDate sessionDate, double price) {}
    private static final long MISSING_CLOSE_RETRY_MILLIS = TimeUnit.SECONDS.toMillis(5);
    private final Map<String, SessionClose> hotPreviousCloses = new ConcurrentHashMap<>();
    private final Map<String, Long> missingCloseRetryAt = new ConcurrentHashMap<>();
    /**
     * Cold-start provider lookups are single-flight per exchange/symbol. This
     * prevents a burst of websocket ticks (or several UI surfaces) from
     * issuing the same provider request repeatedly while the baseline is being
     * repaired.
     */
    private final Map<String, CompletableFuture<Double>> previousCloseProviderLoads = new ConcurrentHashMap<>();

    @Autowired(required = false)
    @org.springframework.beans.factory.annotation.Qualifier("upstoxMarketDataProvider")
    private MarketDataProvider upstoxMarketDataProvider;

    @Autowired(required = false)
    private com.am.common.investment.service.StockIndicesMarketDataService stockIndicesMarketDataService;

    @Autowired(required = false)
    private IndexSymbolRegistry indexSymbolRegistry;

    /**
     * Dedicated executor for on-demand provider baseline lookups.
     * Decoupled from cacheBackfillExecutor so that discarded/queued background cache writes
     * never block or cancel required baseline resolutions.
     */
    private final java.util.concurrent.ExecutorService baselineLookupExecutor = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
        Thread thread = new Thread(r, "market-baseline-lookup");
        thread.setDaemon(true);
        return thread;
    });

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        try {
            baselineLookupExecutor.shutdownNow();
        } catch (Exception ignored) {
        }
    }

    @Value("${market.data.depth.max.age.seconds:60}")
    private long marketDepthMaxAgeSeconds = 60;

    @Value("${market.data.max.age.minutes:15}")
    private long marketQuoteMaxAgeMinutes = 15;

    // Dedicated thread pool for non-blocking background cache backfilling
    @Autowired(required = false)
    @org.springframework.beans.factory.annotation.Qualifier("cacheBackfillExecutor")
    private Executor cacheBackfillExecutor;

    // Configurable toggle: set MARKET_CACHE_ASYNC_ENABLED=false to revert to synchronous backfill if needed
    @Value("${market.cache.async-backfill.enabled:true}")
    private boolean asyncBackfillEnabled = true;

    @Autowired
    public MarketDataCacheService(StockCacheService stockCacheService,
                                  ObjectMapper objectMapper,
                                  RedisTemplate<String, String> redisTemplate,
                                  @Autowired(required = false) PreviousCloseRepository previousCloseRepository,
                                  @Autowired(required = false) MarketHoursService marketHoursService,
                                  @Autowired(required = false) MarketCalendarService marketCalendarService) {
        this.stockCacheService = stockCacheService;
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplate;
        this.previousCloseRepository = previousCloseRepository;
        this.marketHoursService = marketHoursService;
        this.marketCalendarService = marketCalendarService;
    }

    public MarketDataCacheService(StockCacheService stockCacheService,
                                  ObjectMapper objectMapper,
                                  RedisTemplate<String, String> redisTemplate,
                                  PreviousCloseRepository previousCloseRepository,
                                  MarketHoursService marketHoursService) {
        this(stockCacheService, objectMapper, redisTemplate, previousCloseRepository, marketHoursService, null);
    }


    /**
     * Helper method to normalize raw symbol inputs before constructing Redis keys.
     * Ensures keys are normalized (e.g. NSE_INDEX|Nifty 50 -> NIFTY 50) so that
     * scheduler writes and websocket reads resolve to the exact same cache keys.
     */
    private String normalizeSymbol(String rawSymbol) {
        if (rawSymbol == null) {
            return null;
        }
        String symbol = rawSymbol;
        if (symbol.contains("|")) {
            symbol = symbol.substring(symbol.indexOf("|") + 1);
        }
        if (symbol.contains(":")) {
            symbol = symbol.substring(symbol.indexOf(":") + 1);
        }
        return symbol.toUpperCase().trim();
    }

    private static String canonicalExchange(String symbol) {
        String prefix = symbol.contains(":") ? symbol.substring(0, symbol.indexOf(':'))
                : (symbol.contains("|") ? symbol.substring(0, symbol.indexOf('|')) : "NSE");
        String normalized = prefix.toUpperCase().trim();
        if (normalized.startsWith("NSE")) return "NSE";
        if (normalized.startsWith("BSE")) return "BSE";
        return normalized;
    }

    private String canonicalInstrumentKey(String rawSymbol) {
        String normalized = normalizeSymbol(rawSymbol);
        if (normalized == null || normalized.isEmpty()) {
            return null;
        }
        return canonicalExchange(rawSymbol) + ":" + normalized;
    }

    private static boolean isIsin(String normalizedSymbol) {
        return normalizedSymbol != null && normalizedSymbol.matches("^IN[A-Z0-9]{10}$");
    }

    public Double getPreviousClose(String symbol) {
        return resolvePreviousClose(symbol, null, null, null);
    }

    public Map<String, Double> getPreviousCloses(List<String> symbols) {
        Map<String, LocalDate> sessionDates = new HashMap<>();
        Map<String, Double> result = new HashMap<>();
        List<String> pending = new ArrayList<>();
        Set<String> normalizedSymbols = new java.util.LinkedHashSet<>();
        for (String symbol : symbols) {
            String normalized = normalizeSymbol(symbol);
            if (normalized == null) {
                continue;
            }
            String exchange = canonicalExchange(symbol);
            LocalDate session = sessionDates.computeIfAbsent(exchange, key -> previousCloseSessionDate(key, symbol));
            String hotKey = exchange + ":" + normalized;
            SessionClose hot = hotPreviousCloses.get(hotKey);
            Long retryAt = missingCloseRetryAt.get(hotKey);
            if (hot != null && session.equals(hot.sessionDate())) {
                result.put(symbol, hot.price());
            } else if (retryAt == null || System.currentTimeMillis() >= retryAt) {
                pending.add(symbol);
                normalizedSymbols.add(normalized);
            }
        }
        List<String> normalized = new ArrayList<>(normalizedSymbols);
        Map<String, String> redisValues = new HashMap<>();
        Map<String, java.util.function.Supplier<Map<String, PreviousCloseDocument>>> documentBatches = new HashMap<>();
        for (int offset = 0; offset < normalized.size(); offset += 100) {
            List<String> chunk = normalized.subList(offset, Math.min(offset + 100, normalized.size()));
            List<String> keys = new ArrayList<>(chunk.size() * 3);
            for (String symbol : chunk) {
                keys.add("market:prev-close:NSE:" + symbol);
                keys.add("market:prev-close-date:NSE:" + symbol);
                keys.add("market:latest-price:NSE:" + symbol);
                keys.add("market:prev-close:BSE:" + symbol);
                keys.add("market:prev-close-date:BSE:" + symbol);
                keys.add("market:latest-price:BSE:" + symbol);
                keys.add("market:prev-close:" + symbol);
                keys.add("market:prev-close-date:" + symbol);
                keys.add("market:latest-price:" + symbol);
            }
            try {
                List<String> values = redisTemplate.opsForValue().multiGet(keys);
                if (values != null && values.size() == keys.size()) {
                    for (int i = 0; i < keys.size(); i++) {
                        redisValues.put(keys.get(i), values.get(i));
                    }
                }
            } catch (Exception e) {
                log.warn("getPreviousCloses", "Batch Redis lookup failed for {} symbols", chunk.size(), e);
            }
            if (previousCloseRepository != null) {
                var batch = org.springframework.util.function.SingletonSupplier.of(() -> loadPreviousCloseDocuments(chunk));
                chunk.forEach(symbol -> documentBatches.put(symbol, batch));
            }
        }
        for (String symbol : pending) {
            Double close = resolvePreviousClose(symbol, sessionDates.get(canonicalExchange(symbol)),
                    redisValues, documentBatches.get(normalizeSymbol(symbol)));
            if (close != null) {
                result.put(symbol, close);
            }
        }
        return result;
    }

    private Map<String, PreviousCloseDocument> loadPreviousCloseDocuments(List<String> symbols) {
        Map<String, PreviousCloseDocument> documents = new HashMap<>();
        try {
            for (PreviousCloseDocument doc : previousCloseRepository.findAllById(symbols)) {
                documents.put(doc.getSymbol(), doc);
            }
        } catch (Exception e) {
            log.warn("getPreviousCloses", "Batch Mongo lookup failed for {} symbols", symbols.size(), e);
        }
        return documents;
    }

    private LocalDate previousCloseSessionDate(String exchange, String symbol) {
        LocalDate expectedQuoteDate = expectedQuoteSessionDate(exchange);
        // A transient calendar failure must not disable the entire enrichment
        // path. During an active NSE session, today's Kolkata date is the safe
        // session key; Redis/Mongo/provider validation still rejects invalid or
        // stale baselines below.
        if (expectedQuoteDate == null) {
            expectedQuoteDate = LocalDate.now(ZoneId.of("Asia/Kolkata"));
            log.warn("getPreviousClose", "Calendar returned no session for {}; using current Kolkata date for lookup", symbol);
        }
        return expectedQuoteDate;
    }

    private Double resolvePreviousClose(String symbol, LocalDate sessionDate, Map<String, String> redisValues,
            java.util.function.Supplier<Map<String, PreviousCloseDocument>> documents) {
        String normalizedSymbol = normalizeSymbol(symbol);
        if (normalizedSymbol == null) {
            return null;
        }
        String exchange = canonicalExchange(symbol);
        LocalDate expectedQuoteDate = sessionDate == null ? previousCloseSessionDate(exchange, symbol) : sessionDate;
        String hotKey = exchange + ":" + normalizedSymbol;
        SessionClose hot = hotPreviousCloses.get(hotKey);
        if (hot != null && expectedQuoteDate.equals(hot.sessionDate())) return hot.price();
        Long retryAt = missingCloseRetryAt.get(hotKey);
        if (retryAt != null && System.currentTimeMillis() < retryAt) return null;
        try {
            String canonicalKey = exchange + ":" + normalizedSymbol;
            String closeKey = "market:prev-close:" + canonicalKey;
            String dateKey = "market:prev-close-date:" + canonicalKey;
            List<String> closeMetadata = redisValues == null
                    ? redisTemplate.opsForValue().multiGet(List.of(closeKey, dateKey))
                    : java.util.Arrays.asList(redisValues.get(closeKey), redisValues.get(dateKey));
            String closeValue = closeMetadata != null && !closeMetadata.isEmpty() ? closeMetadata.get(0) : null;
            String closeDateValue = closeMetadata != null && closeMetadata.size() > 1 ? closeMetadata.get(1) : null;
            if ((closeValue == null || closeDateValue == null) && "NSE".equals(exchange)) {
                String legacyCloseKey = "market:prev-close:" + normalizedSymbol;
                String legacyDateKey = "market:prev-close-date:" + normalizedSymbol;
                List<String> legacyMetadata = redisValues == null
                        ? redisTemplate.opsForValue().multiGet(List.of(legacyCloseKey, legacyDateKey))
                        : java.util.Arrays.asList(redisValues.get(legacyCloseKey), redisValues.get(legacyDateKey));
                if (closeValue == null && legacyMetadata != null && !legacyMetadata.isEmpty()) {
                    closeValue = legacyMetadata.get(0);
                }
                if (closeDateValue == null && legacyMetadata != null && legacyMetadata.size() > 1) {
                    closeDateValue = legacyMetadata.get(1);
                }
            }
            if (closeValue != null && expectedQuoteDate != null && expectedQuoteDate.toString().equals(closeDateValue)) {
                double parsed = Double.parseDouble(closeValue);
                if (Double.isFinite(parsed) && parsed > 0.0) {
                    hotPreviousCloses.put(hotKey, new SessionClose(expectedQuoteDate, parsed));
                    missingCloseRetryAt.remove(hotKey);
                    return parsed;
                }
            }

            // Fall back to the dated quote snapshot when scalar metadata is absent.
            String snapshotKey = "market:latest-price:" + canonicalKey;
            String snapshot = redisValues == null
                    ? redisTemplate.opsForValue().get(snapshotKey)
                    : redisValues.get(snapshotKey);
            if (snapshot == null && "NSE".equals(exchange)) {
                String legacySnapshotKey = "market:latest-price:" + normalizedSymbol;
                snapshot = redisValues == null
                        ? redisTemplate.opsForValue().get(legacySnapshotKey)
                        : redisValues.get(legacySnapshotKey);
            }
            if (snapshot != null) {
                Map<?, ?> values = objectMapper.readValue(snapshot, Map.class);
                Double previousClose = readPositiveNumber(values.get("previousClose"));
                LocalDate quoteDate = readDate(values.get("quoteTradeDate"));
                long updatedAt = readLong(values.get("updatedAt"));
                boolean sessionMatches = quoteDate != null && expectedQuoteDate != null && quoteDate.equals(expectedQuoteDate);
                if (previousClose != null && sessionMatches) {
                    hotPreviousCloses.put(hotKey, new SessionClose(expectedQuoteDate, previousClose));
                    missingCloseRetryAt.remove(hotKey);
                    return previousClose;
                }
            }
        } catch (Exception e) {
            log.warn("getPreviousClose", "Could not read a dated Redis quote snapshot for symbol: " + symbol, e);
        }

        // 2. Fallback to MongoDB persistence
        if (previousCloseRepository != null) {
            try {
                Optional<PreviousCloseDocument> docOpt = documents == null
                        ? previousCloseRepository.findById(normalizedSymbol)
                        : Optional.ofNullable(documents.get().get(normalizedSymbol));
                if (docOpt.isPresent() && docOpt.get().getPreviousClose() != null
                        && Double.isFinite(docOpt.get().getPreviousClose())
                        && docOpt.get().getPreviousClose() > 0
                        && expectedQuoteDate.toString().equals(docOpt.get().getTradeDate())) {
                    double close = docOpt.get().getPreviousClose();
                    hotPreviousCloses.put(hotKey, new SessionClose(expectedQuoteDate, close));
                    missingCloseRetryAt.remove(hotKey);
                    return close;
                }
            } catch (Exception mongoEx) {
                log.warn("getPreviousClose", "Failed to get previous close from MongoDB for symbol: " + symbol, mongoEx);
            }
        }

        // 2b. Fallback to MongoDB Index collection (stock_indices_market_data) for index symbols.
        // Solves the index previousClose=0.0 defect where previousCloseRepository (stocks only) has no index documents.
        if (stockIndicesMarketDataService != null) {
            try {
                String indexSym = normalizedSymbol;
                if (indexSymbolRegistry != null) {
                    indexSym = indexSymbolRegistry.normalizeSymbol(normalizedSymbol);
                }
                List<com.am.common.investment.model.stockindice.StockIndicesMarketData> indexDocs =
                        stockIndicesMarketDataService.findByIndexSymbols(java.util.Collections.singleton(indexSym));
                if (indexDocs != null && !indexDocs.isEmpty()) {
                    for (com.am.common.investment.model.stockindice.StockIndicesMarketData doc : indexDocs) {
                        if (doc != null && doc.getMetadata() != null && doc.getMetadata().getPreviousClose() != null) {
                            double close = doc.getMetadata().getPreviousClose();
                            if (Double.isFinite(close) && close > 0) {
                                hotPreviousCloses.put(hotKey, new SessionClose(expectedQuoteDate, close));
                                missingCloseRetryAt.remove(hotKey);
                                log.info("getPreviousClose", "Using MongoDB stock_indices_market_data previousClose for {}: {}", symbol, close);
                                return close;
                            }
                        }
                    }
                }
            } catch (Exception indexEx) {
                log.warn("getPreviousClose", "Failed to get index previous close from MongoDB for symbol: " + symbol, indexEx);
            }
        }

        // The persisted baseline is missing or stale. Resolve it once from
        // the configured provider before allowing the tick to be published.
        // getOHLC is the existing provider path and preserves its instrument
        // aliases and naming conventions; the result is written through the
        // same setPreviousClose method used by the scheduler.
        if (upstoxMarketDataProvider != null) {
            CompletableFuture<Double> load = previousCloseProviderLoads.computeIfAbsent(hotKey,
                    ignored -> CompletableFuture.supplyAsync(() -> {
                        try {
                            Map<String, OHLCQuote> providerQuotes = upstoxMarketDataProvider
                                    .getOHLC(List.of(symbol), TimeFrame.DAY);
                            if (providerQuotes != null) {
                                for (OHLCQuote providerQuote : providerQuotes.values()) {
                                    if (providerQuote == null) continue;
                                    double candidate = providerQuote.getPreviousClose();
                                    if (!(Double.isFinite(candidate) && candidate > 0.0)
                                            && providerQuote.getChange() != null
                                            && Double.isFinite(providerQuote.getChange())
                                            && Double.isFinite(providerQuote.getLastPrice())
                                            && providerQuote.getLastPrice() > 0.0) {
                                        candidate = providerQuote.getLastPrice() - providerQuote.getChange();
                                    }
                                    if (Double.isFinite(candidate) && candidate > 0.0) {
                                        setPreviousClose(symbol, candidate);
                                        return candidate;
                                    }
                                }
                            }
                        } catch (Exception providerEx) {
                            log.warn("getPreviousClose", "Provider baseline lookup failed for symbol: " + symbol,
                                    providerEx);
                        }
                        return null;
                    }, baselineLookupExecutor)
                            .whenComplete((value, error) -> previousCloseProviderLoads.remove(hotKey)));
            try {
                Double providerClose = load.get(1500, TimeUnit.MILLISECONDS);
                if (providerClose != null && Double.isFinite(providerClose) && providerClose > 0.0) {
                    missingCloseRetryAt.remove(hotKey);
                    return providerClose;
                }
            } catch (Exception providerWaitEx) {
                log.warn("getPreviousClose", "Provider baseline lookup timed out for symbol: " + symbol);
            }
        }
        missingCloseRetryAt.put(hotKey, System.currentTimeMillis() + MISSING_CLOSE_RETRY_MILLIS);
        return null;
    }

    private LocalDate expectedQuoteSessionDate(String exchange) {
        ZoneId zone = ZoneId.of("Asia/Kolkata");
        LocalDate today = LocalDate.now(zone);
        if (marketCalendarService == null) {
            LocalDate d = today;
            if (LocalTime.now(zone).isBefore(LocalTime.of(9, 15))) {
                d = d.minusDays(1);
            }
            while (d.getDayOfWeek() == java.time.DayOfWeek.SATURDAY || d.getDayOfWeek() == java.time.DayOfWeek.SUNDAY) {
                d = d.minusDays(1);
            }
            return d;
        }
        try {
            // Walk calendar sessions, not weekdays: holidays and special closures matter.
            for (int daysBack = 0; daysBack <= 10; daysBack++) {
                LocalDate candidate = today.minusDays(daysBack);
                MarketCalendarService.SessionTiming timing = marketCalendarService.getTimings(exchange, candidate);
                if (timing != null && timing.open()) {
                    if (daysBack == 0 && timing.sessionStart() != null
                            && ZonedDateTime.now(zone).toLocalTime().isBefore(timing.sessionStart())) {
                        continue;
                    }
                    return candidate;
                }
            }
        } catch (Exception calendarException) {
            log.warn("expectedQuoteSessionDate", "Calendar lookup failed exchange={} date={}; rejecting dated close lookup", exchange, today);
            return null;
        }
        log.warn("expectedQuoteSessionDate", "No open session found exchange={} around date={}", exchange, today);
        return null;
    }

    private LocalDate previousCloseWriteSessionDate(String exchange) {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        if (marketCalendarService != null) {
            try {
                MarketCalendarService.SessionTiming timing = marketCalendarService.getTimings(exchange, today);
                if (timing != null && timing.open()) return today;
            } catch (Exception calendarException) {
                log.warn("previousCloseWriteSessionDate", "Calendar lookup failed exchange={} date={}", exchange, today);
                return null;
            }
        }
        return expectedQuoteSessionDate(exchange);
    }

    private static Double readPositiveNumber(Object value) {
        if (value instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue() > 0.0) {
            return number.doubleValue();
        }
        return null;
    }

    private static LocalDate readDate(Object value) {
        try {
            return value instanceof String text && !text.isBlank() ? LocalDate.parse(text) : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static long readLong(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private long readSnapshotTimestamp(Map<String, Object> map) {
        if (map == null) return 0L;
        Object quoteTs = map.get("quoteTimestamp");
        if (quoteTs instanceof String str && !str.isBlank()) {
            try {
                return Instant.parse(str).toEpochMilli();
            } catch (Exception ignored) {
            }
        }
        long updatedAt = readLong(map.get("updatedAt"));
        if (updatedAt > 0) return updatedAt;
        LocalDate tradeDate = readDate(map.get("quoteTradeDate"));
        if (tradeDate != null) {
            return tradeDate.atStartOfDay(ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli();
        }
        return 0L;
    }

    /**
     * FRESHNESS CONTROL FIX (Rule 1 & Rule 2): Resolves between primary key ("market:latest-price:EXCHANGE:SYMBOL")
     * and fallback key ("market:latest-price:SYMBOL").
     * If one snapshot is stale or belongs to a previous session (e.g. frozen test ghost key)
     * and the other belongs to today's active session, the session-valid snapshot is selected.
     * If both are valid, the snapshot with the newer epoch timestamp is chosen.
     */
    private String selectFreshestSnapshotJson(String primaryJson, String fallbackJson, String exchange) {
        if (primaryJson == null) return fallbackJson;
        if (fallbackJson == null) return primaryJson;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> primaryMap = objectMapper.readValue(primaryJson, Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> fallbackMap = objectMapper.readValue(fallbackJson, Map.class);

            boolean primaryUsable = isUsableLiveSnapshot(primaryMap, exchange);
            boolean fallbackUsable = isUsableLiveSnapshot(fallbackMap, exchange);

            if (fallbackUsable && !primaryUsable) {
                return fallbackJson;
            }
            if (primaryUsable && !fallbackUsable) {
                return primaryJson;
            }

            long primaryTs = readSnapshotTimestamp(primaryMap);
            long fallbackTs = readSnapshotTimestamp(fallbackMap);
            return (fallbackTs > primaryTs) ? fallbackJson : primaryJson;
        } catch (Exception ex) {
            return primaryJson;
        }
    }

    /**
     * A latest-price snapshot is a live quote only when it belongs to the
     * currently expected exchange session and is recent enough to represent
     * that session. Historical OHLC data must not be promoted to a current
     * price merely because it is present in Redis.
     */
    private boolean isUsableLiveSnapshot(Map<String, Object> latestData, String exchange) {
        Double lastPrice = readPositiveNumber(latestData.get("lastPrice"));
        if (lastPrice == null) {
            return false;
        }

        LocalDate expectedDate = expectedQuoteSessionDate(exchange);
        LocalDate quoteDate = readDate(latestData.get("quoteTradeDate"));
        Object timestampValue = latestData.get("quoteTimestamp");
        Instant quoteTimestamp = null;
        if (timestampValue instanceof String timestamp && !timestamp.isBlank()) {
            try {
                quoteTimestamp = Instant.parse(timestamp);
            } catch (RuntimeException ignored) {
                return false;
            }
        }
        if (quoteTimestamp == null) {
            long updatedAt = readLong(latestData.get("updatedAt"));
            if (updatedAt > 0) {
                quoteTimestamp = Instant.ofEpochMilli(updatedAt);
            }
        }

        // Freshness Gate (Rule 3 & Rule 7): Even after market hours, a snapshot is only valid
        // if it belongs to the expected session date (e.g. today's close or the last trading day's close).
        // It must NEVER accept a ghost key from 2+ sessions ago as a valid quote.
        if (expectedDate != null) {
            java.time.ZonedDateTime istTime = quoteTimestamp != null
                    ? quoteTimestamp.atZone(ZoneId.of("Asia/Kolkata"))
                    : null;

            boolean dateMatches = false;
            if (quoteDate != null) {
                dateMatches = expectedDate.equals(quoteDate);
                // On weekends (Saturday/Sunday), expectedQuoteSessionDate is Friday.
                // An EOD or batch sync running over the weekend may stamp Saturday/Sunday date.
                // Allow weekend-dated snapshots if within 3 days of Friday's session.
                if (!dateMatches && istTime != null) {
                    java.time.DayOfWeek dow = istTime.getDayOfWeek();
                    if (dow == java.time.DayOfWeek.SATURDAY || dow == java.time.DayOfWeek.SUNDAY) {
                        dateMatches = !istTime.toLocalDate().isBefore(expectedDate)
                                && java.time.temporal.ChronoUnit.DAYS.between(expectedDate, istTime.toLocalDate()) <= 3;
                    }
                }
            } else if (istTime != null) {
                LocalDate tsDate = istTime.toLocalDate();
                dateMatches = expectedDate.equals(tsDate);
                if (!dateMatches) {
                    java.time.DayOfWeek dow = istTime.getDayOfWeek();
                    if (dow == java.time.DayOfWeek.SATURDAY || dow == java.time.DayOfWeek.SUNDAY) {
                        dateMatches = !tsDate.isBefore(expectedDate)
                                && java.time.temporal.ChronoUnit.DAYS.between(expectedDate, tsDate) <= 3;
                    }
                }
            }

            if (!dateMatches) {
                return false;
            }
        }

        boolean marketOpen = isLiveTickOverlayAllowed();
        if (!marketOpen) {
            // After the session, the last verified session close is valid until
            // the next exchange session starts (as long as it matches expectedDate verified above).
            return true;
        }

        if (expectedDate == null) {
            return false;
        }

        if (quoteTimestamp != null) {
            return isRecentMillis(quoteTimestamp.toEpochMilli(),
                    TimeUnit.MINUTES.toMillis(marketQuoteMaxAgeMinutes));
        }

        // Backward-compatible support for cache entries created before
        // quoteTimestamp was persisted, but only while their write timestamp is
        // demonstrably recent.
        long updatedAt = readLong(latestData.get("updatedAt"));
        return quoteDate != null && expectedDate.equals(quoteDate)
                && isRecent(updatedAt, marketQuoteMaxAgeMinutes);
    }

    private static boolean isRecent(long updatedAtMillis, long maxAgeMinutes) {
        if (updatedAtMillis <= 0 || maxAgeMinutes <= 0) return false;
        return isRecentMillis(updatedAtMillis, TimeUnit.MINUTES.toMillis(maxAgeMinutes));
    }

    private static boolean isRecentMillis(long timestampMillis, long maxAgeMillis) {
        if (timestampMillis <= 0 || maxAgeMillis <= 0) return false;
        long ageMillis = System.currentTimeMillis() - timestampMillis;
        return ageMillis >= 0 && ageMillis <= maxAgeMillis;
    }

    public void setPreviousClose(String symbol, double previousClose) {
        if (!Double.isFinite(previousClose) || previousClose <= 0) {
            return;
        }
        String normalizedSymbol = normalizeSymbol(symbol);
        if (normalizedSymbol == null) {
            return;
        }
        String exchange = canonicalExchange(symbol);
        LocalDate quoteSessionDate = previousCloseWriteSessionDate(exchange);
        if (quoteSessionDate == null) {
            log.warn("setPreviousClose", "Skipping previous-close cache write without a verified session date symbol={} exchange={}",
                    symbol, exchange);
            return;
        }
        String hotKey = exchange + ":" + normalizedSymbol;
        hotPreviousCloses.put(hotKey, new SessionClose(quoteSessionDate, previousClose));
        missingCloseRetryAt.remove(hotKey);
        // 1. Cache to Redis
        try {
            if (!isIsin(normalizedSymbol)) {
                String redisKey = "market:prev-close:" + hotKey;
                redisTemplate.opsForValue().set(redisKey, String.valueOf(previousClose), 26, TimeUnit.HOURS);
                redisTemplate.opsForValue().set("market:prev-close-date:" + hotKey,
                        quoteSessionDate.toString(), 26, TimeUnit.HOURS);
            }
        } catch (Exception e) {
            log.warn("setPreviousClose", "Failed to set previous close in Redis for symbol: " + symbol, e);
        }

        // 2. Upsert to MongoDB (single record per symbol)
        if (previousCloseRepository != null) {
            try {
                PreviousCloseDocument doc = PreviousCloseDocument.builder()
                        .symbol(normalizedSymbol)
                        .previousClose(previousClose)
                        .tradeDate(quoteSessionDate.toString())
                        .updatedAt(Instant.now())
                        .build();
                previousCloseRepository.save(doc);
            } catch (Exception mongoEx) {
                log.warn("setPreviousClose", "Failed to upsert previous close in MongoDB for symbol: " + symbol, mongoEx);
            }
        }
    }

    /**
     * Cache OHLC data to Redis and MongoDB.
     * 
     * PERFORMANCE FIX:
     * When asyncBackfillEnabled is true, cache writing is offloaded to the dedicated
     * 'cacheBackfillExecutor' thread pool. This allows the HTTP response thread to return
     * the fresh provider response to the client immediately (<400ms) without waiting for
     * Redis write operations to complete.
     */
    public void cacheOHLCData(Map<String, OHLCQuote> ohlcData, TimeFrame timeFrame) {
        if (ohlcData == null || ohlcData.isEmpty()) {
            return;
        }
        if (asyncBackfillEnabled && cacheBackfillExecutor != null) {
            CompletableFuture.runAsync(() -> doCacheOHLCDataInternal(ohlcData, timeFrame), cacheBackfillExecutor)
                    .exceptionally(ex -> {
                        log.warn("cacheOHLCData", "Background async cache backfill encountered an exception: {}", ex.getMessage());
                        return null;
                    });
        } else {
            doCacheOHLCDataInternal(ohlcData, timeFrame);
        }
    }

    private void doCacheOHLCDataInternal(Map<String, OHLCQuote> ohlcData, TimeFrame timeFrame) {
        try {
            String interval = timeFrame != null ? timeFrame.getApiValue() : "1D";
            // Cache OHLC under the exchange session date, not calendar/UTC date.
            // On weekends and NSE holidays this resolves to the last valid session,
            // so read and write paths address the same Redis key and do not fall
            // through to the provider on every request.
            LocalDate resolvedSessionDate = expectedQuoteSessionDate("NSE");
            String today = (resolvedSessionDate != null ? resolvedSessionDate
                    : LocalDate.now(ZoneId.of("Asia/Kolkata")))
                    .format(DateTimeFormatter.ISO_LOCAL_DATE);

            log.info("[INTERVAL_TRACE]", String.format(
                    "MarketDataCacheService.cacheOHLCData: Caching %d symbols with timeFrame: %s (enum: %s, apiValue: %s) for date: %s",
                    ohlcData.size(), timeFrame, timeFrame != null ? timeFrame.name() : "null", interval, today));

            /*
             * PERFORMANCE OPTIMIZATION: BATCH SYMBOL COLLECTION
             * ---------------------------------------------------------------------------------------------
             * WHAT PROBLEM IT SOLVES:
             * Previously, stockCacheService.cacheIntradayBars(...) was called inside this loop per symbol.
             * For 300 symbols, that triggered 300-600 individual TCP network calls, taking 1.3 minutes (80s).
             * 
             * HOW IT WORKS:
             * We accumulate all symbols into 'batchStockBars' first, then execute 1 bulk micro-pipelined
             * flush via stockCacheService.cacheIntradayBars(batchStockBars).
             */
            List<String> cachedKeys = new ArrayList<>();
            List<com.am.marketdata.redis.model.StockBars> batchStockBars = new ArrayList<>();

            for (Map.Entry<String, OHLCQuote> entry : ohlcData.entrySet()) {
                String fullSymbol = entry.getKey();
                // Strip both '|' (e.g. NSE_FO|58884) and ':' prefixes so cache writes match getOHLCFromCache reads.
                String symbol = normalizeSymbol(fullSymbol);
                if (symbol == null || symbol.isEmpty()) {
                    continue;
                }
                OHLCQuote quote = entry.getValue();

                if (quote == null || quote.getOhlc() == null) {
                    log.warn("cacheOHLCData", "Skipping symbol {} due to missing OHLC data", symbol);
                    continue;
                }

                // Create OHLCV from OHLCQuote
                OHLCV ohlcv = StockCacheService.createPricePoint(
                        quote.getBarTime() == null ? LocalDateTime.now() : quote.getBarTime(),
                        quote.getOhlc().getOpen(),
                        quote.getOhlc().getHigh(),
                        quote.getOhlc().getLow(),
                        quote.getOhlc().getClose(),
                        quote.getVolume() == null ? 0L : quote.getVolume(),
                        quote.getLastPrice());

                List<OHLCV> bars = new ArrayList<>();
                bars.add(ohlcv);

                com.am.marketdata.redis.model.StockBars stockBars = com.am.marketdata.redis.model.StockBars.builder()
                        .symbol(symbol)
                        .interval(interval)
                        .startDate(today)
                        .bars(bars)
                        .build();

                batchStockBars.add(stockBars);

                // Collect Redis key for logging
                String redisKey = String.format("stock:intraday:%s:%s:%s", symbol.toUpperCase(), interval, today);
                cachedKeys.add(symbol + " -> " + redisKey);
            }

            // Execute 1 bulk micro-pipelined batch write instead of 300 individual calls
            if (!batchStockBars.isEmpty()) {
                // The planned keys only describe the batch. A failed or bypassed pipeline
                // must not be reported as a successful refill.
                if (!stockCacheService.cacheIntradayBars(batchStockBars)) {
                    log.warn("cacheOHLCData", "OHLC cache batch failed for {} symbols, timeframe {}, session {}",
                            batchStockBars.size(), interval, today);
                    return;
                }
            }

            // Smart logging: if keys are huge (>1000), show only count in INFO
            if (cachedKeys.size() > 1000) {
                log.info("cacheOHLCData", "Cached {} symbols with timeframe: {} for date: {} ({} key-value pairs)",
                        ohlcData.size(), interval, today, cachedKeys.size());
            } else {
                List<String> sampleKeys = cachedKeys.subList(0, Math.min(3, cachedKeys.size()));
                log.info("cacheOHLCData", "Cached {} symbols with timeframe: {} for date: {}. Sample keys: {}",
                        ohlcData.size(), interval, today, sampleKeys);
            }

            // Also persist lastPrice + previousClose to market:latest-price:*
            try {
                cacheLatestPrices(ohlcData);
            } catch (Exception latestEx) {
                log.warn("cacheOHLCData", "Failed to cache latest prices alongside OHLC data: {}", latestEx.getMessage());
            }
        } catch (Exception e) {
            CacheLoggingUtil.logCacheException(log, "CACHE_OHLC", null, "Error caching OHLC data", e);
        }
    }


    public void cacheHistoricalData(String symbol, TimeFrame timeFrame, HistoricalData historicalData) {
        try {
            if (historicalData == null || historicalData.getDataPoints() == null
                    || historicalData.getDataPoints().isEmpty()) {
                log.warn("cacheHistoricalData", "No historical data to cache for symbol: " + symbol);
                return;
            }

            // Get the data points directly as OHLCVTPoint objects
            List<OHLCVTPoint> points = historicalData.getDataPoints();
            List<OHLCV> ohlcvs = points
                    .stream().map(point -> StockCacheService.createPricePoint(point.getTime(), point.getOpen(),
                            point.getHigh(), point.getLow(), point.getClose(), point.getVolume(), null))
                    .collect(Collectors.toList());

            // Cache the historical data
            if (!points.isEmpty()) {
                // Use the specialized logging utility
                CacheLoggingUtil.logHistoricalDataCaching(log, symbol, timeFrame.getApiValue(), points);

                // For daily data, use the historical bar caching
                if (timeFrame == TimeFrame.DAY || timeFrame == TimeFrame.WEEK ||
                        timeFrame == TimeFrame.MONTH || timeFrame == TimeFrame.YEAR) {

                    // Use batch caching for better performance (Redis Pipelining)
                    stockCacheService.cacheHistoricalDataBatch(symbol, timeFrame, ohlcvs);

                } else {
                    // For intraday data, use the intraday bars caching
                    stockCacheService.cacheIntradayBars(symbol, timeFrame.getApiValue(), ohlcvs);
                }
            }
        } catch (Exception e) {
            // Use the specialized exception logging
            CacheLoggingUtil.logCacheException(log, "CACHE_HISTORICAL", symbol,
                    "Error caching historical data", e);
            // Don't rethrow as this is a non-critical operation
        }
    }

    /**
     * Cache a fetched historical response for many symbols using one existing
     * Redis pipeline. This is best-effort, like the single-symbol method above:
     * invalid/empty members are skipped and a cache failure does not fail the
     * market-data response.
     */
    public void cacheHistoricalDataBatch(Map<String, HistoricalData> historicalDataBySymbol, TimeFrame timeFrame) {
        if (historicalDataBySymbol == null || historicalDataBySymbol.isEmpty() || timeFrame == null) {
            return;
        }

        // Preserve the existing intraday key/date behavior; this optimization is
        // for daily-or-larger candles used by index baseline/end calculations.
        if (timeFrame != TimeFrame.DAY && timeFrame != TimeFrame.WEEK
                && timeFrame != TimeFrame.MONTH && timeFrame != TimeFrame.YEAR) {
            historicalDataBySymbol.forEach((symbol, history) -> cacheHistoricalData(symbol, timeFrame, history));
            return;
        }

        long startedAt = System.nanoTime();
        List<StockBars> batch = new ArrayList<>(historicalDataBySymbol.size());
        int skipped = 0;
        for (Map.Entry<String, HistoricalData> entry : historicalDataBySymbol.entrySet()) {
            String symbol = entry.getKey();
            HistoricalData historicalData = entry.getValue();
            if (symbol == null || symbol.isBlank() || historicalData == null
                    || historicalData.getDataPoints() == null || historicalData.getDataPoints().isEmpty()) {
                skipped++;
                continue;
            }

            try {
                List<OHLCV> bars = historicalData.getDataPoints().stream()
                        .filter(point -> point != null && point.getTime() != null)
                        .map(point -> StockCacheService.createPricePoint(point.getTime(), point.getOpen(),
                                point.getHigh(), point.getLow(), point.getClose(), point.getVolume(), null))
                        .collect(Collectors.toList());
                if (bars.isEmpty()) {
                    skipped++;
                    continue;
                }

                batch.add(StockBars.builder()
                        .symbol(symbol)
                        .interval(timeFrame.getApiValue())
                        .startDate(bars.get(0).getTime().toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE))
                        .bars(bars)
                        .build());
            } catch (Exception e) {
                skipped++;
                log.warn("cacheHistoricalDataBatch", "Skipping invalid history member {}: {}", symbol,
                        e.getMessage());
            }
        }

        if (batch.isEmpty()) {
            log.info("cacheHistoricalDataBatch", "No valid members to cache (received={}, skipped={})",
                    historicalDataBySymbol.size(), skipped);
            return;
        }

        int pipelineBatches = 0;
        int successfulBatches = 0;
        for (int offset = 0; offset < batch.size(); offset += HISTORICAL_REDIS_PIPELINE_SYMBOL_BATCH_SIZE) {
            List<StockBars> pipelineBatch = batch.subList(offset,
                    Math.min(offset + HISTORICAL_REDIS_PIPELINE_SYMBOL_BATCH_SIZE, batch.size()));
            pipelineBatches++;
            try {
                boolean cached;
                cached = stockCacheService.cacheHistoricalDataBatch(pipelineBatch);
                if (cached) {
                    successfulBatches++;
                }
            } catch (Exception e) {
                // Keep the cache best-effort and continue with later bounded chunks.
                log.warn("cacheHistoricalDataBatch", "Redis pipeline batch failed (offset={}, symbols={}): {}",
                        offset, pipelineBatch.size(), e.getMessage());
            }
        }
        log.info("cacheHistoricalDataBatch",
                "Historical cache batch completed (timeframe={}, received={}, queued={}, skipped={}, pipelineBatches={}, successfulBatches={}, durationMs={})",
                timeFrame.getApiValue(), historicalDataBySymbol.size(), batch.size(), skipped, pipelineBatches,
                successfulBatches,
                (System.nanoTime() - startedAt) / 1_000_000);
    }

    public Map<String, OHLCQuote> getOHLCFromCache(List<String> tradingSymbols, TimeFrame timeFrame) {
        if (tradingSymbols == null || tradingSymbols.isEmpty()) {
            return Collections.emptyMap();
        }
        try {
            // Clean symbols (remove NSE_EQ:, NSE:, BSE_EQ:, BSE: exchange prefixes to match Redis keys)
            List<String> cleanSymbols = tradingSymbols.stream()
                    .map(symbol -> {
                        String clean = symbol != null ? symbol.trim() : "";
                        if (clean.contains("|")) {
                            clean = clean.substring(clean.indexOf("|") + 1);
                        }
                        return clean.replaceAll("(?i)^(NSE_EQ:|NSE:|BSE_EQ:|BSE:)", "").trim().toUpperCase();
                    })
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .collect(Collectors.toList());

            if (cleanSymbols.isEmpty()) {
                return Collections.emptyMap();
            }

            // Use the exchange session date, not calendar today. This lets Friday's
            // verified close serve weekend and holiday requests without Upstox calls.
            LocalDate resolvedSession = expectedQuoteSessionDate("NSE");
            String today = (resolvedSession != null ? resolvedSession : LocalDate.now())
                    .format(DateTimeFormatter.ISO_LOCAL_DATE);

            log.info("[INTERVAL_TRACE]", String.format(
                    "MarketDataCacheService.getOHLCFromCache: Attempting to retrieve OHLC data from cache for %d symbols with timeFrame: %s (enum: %s, apiValue: %s) on date: %s",
                    cleanSymbols.size(), timeFrame, timeFrame != null ? timeFrame.name() : "null",
                    timeFrame.getApiValue(), today));

            // Try to get data from cache
            Map<String, StockBars> cachedBars = stockCacheService.getSessionSnapshotBars(cleanSymbols,
                    timeFrame.getApiValue(), today);

            log.info("getOHLCFromCache", "[CACHE_RESULT] Redis returned {} stocks out of {} requested",
                    cachedBars != null ? cachedBars.size() : 0, cleanSymbols.size());

            if (cachedBars == null || cachedBars.isEmpty()) {
                return Collections.emptyMap();
            }

            LocalDateTime fiveMinuteCutoff = timeFrame == TimeFrame.FIVE_MINUTE && isLiveTickOverlayAllowed()
                    ? LocalDateTime.now(ZoneId.of("Asia/Kolkata")).minusMinutes(10) : null;

            // Convert cached data to OHLCQuote format
            Map<String, OHLCQuote> result = new HashMap<>();
            Map<String, String> cacheHits = new HashMap<>();

            for (Map.Entry<String, StockBars> entry : cachedBars.entrySet()) {
                String symbol = entry.getKey();
                StockBars bars = entry.getValue();

                if (bars != null && bars.getBars() != null && !bars.getBars().isEmpty()) {
                    // Get the latest bar
                    OHLCV latestBar = bars.getBars().get(bars.getBars().size() - 1);
                    if (fiveMinuteCutoff != null && (latestBar.getTime() == null
                            || latestBar.getTime().isBefore(fiveMinuteCutoff))) continue;

                    // Create OHLCQuote from the latest bar
                    OHLCQuote quote = createOHLCQuoteFromBar(latestBar);
                    quote.setBarTime(latestBar.getTime());
                    quote.setVolume(latestBar.getVolume());
                    result.put(symbol, quote);

                    // Also alias under requested original symbol formats (e.g. NSE_EQ:RELIANCE -> quote)
                    for (String orig : tradingSymbols) {
                        String cleanOrig = orig.replaceAll("(?i)^(NSE_EQ:|NSE:|BSE_EQ:|BSE:)", "").trim().toUpperCase();
                        if (cleanOrig.equalsIgnoreCase(symbol)) {
                            result.put(orig, quote);
                        }
                    }

                    // Record the cache hit for logging
                    cacheHits.put(symbol, String.format("O:%.2f,H:%.2f,L:%.2f,C:%.2f",
                            latestBar.getOpen(), latestBar.getHigh(), latestBar.getLow(), latestBar.getClose()));
                }
            }

            if (!result.isEmpty()) {
                // Log the cache hits with values
                log.info("getOHLCFromCache", "Retrieved OHLC data from cache for {} symbols", result.size());

                // Note: overlayLatestPrices is now called once at the orchestrator layer (MarketDataService) 
                // to avoid duplicate Redis MGET queries on cache hits while ensuring all paths are covered.
            }

            return result;
        } catch (Exception e) {
            // Use the specialized exception logging
            CacheLoggingUtil.logCacheException(log, "GET_OHLC_CACHE", String.join(", ", tradingSymbols),
                    "Error retrieving OHLC data from cache", e);
            return Collections.emptyMap();
        }
    }

    /**
     * trading is not broken by a calendar outage.
     */
    public void overlayLatestPrices(Map<String, OHLCQuote> result) {
        overlayLatestPrices(result, true);
    }

    public void overlayLatestPrices(Map<String, OHLCQuote> result, boolean overlayBarClose) {
        if (result == null || result.isEmpty()) {
            return;
        }

        final boolean overlayLiveLastPrice = OfficialClosePolicy.shouldOverlayLiveLastPrice(
                isLiveTickOverlayAllowed());

        // OPTIMIZATION: Combine individual Redis GET calls into 1 single Redis MGET (multiGet) call.
        // Support exchange-namespaced keys (e.g. market:latest-price:BSE:RELIANCE or market:latest-price:RELIANCE).
        List<Map.Entry<String, OHLCQuote>> entries = new ArrayList<>(result.entrySet());
        List<String> primaryKeys = new ArrayList<>(entries.size());
        List<String> fallbackKeys = new ArrayList<>(entries.size());
        List<String> exchanges = new ArrayList<>(entries.size());

        for (Map.Entry<String, OHLCQuote> entry : entries) {
            String raw = entry.getKey();
            String exchange = "NSE";
            String cleanSymbol = raw;

            if (cleanSymbol.contains("|")) {
                String[] parts = cleanSymbol.split("\\|", 2);
                exchange = parts[0];
                cleanSymbol = parts[1];
            } else if (cleanSymbol.contains(":")) {
                String[] parts = cleanSymbol.split(":", 2);
                exchange = parts[0];
                cleanSymbol = parts[1];
            }
            cleanSymbol = cleanSymbol.toUpperCase().trim();
            // Match cacheLatestPrices key format (NSE_FO|58884 -> NSE:58884) so forceRefresh overwrites are read back.
            exchange = canonicalExchange(raw);
            exchanges.add(exchange);

            // Primary: market:latest-price:EXCHANGE:SYMBOL
            primaryKeys.add("market:latest-price:" + exchange + ":" + cleanSymbol);
            // Fallback: market:latest-price:SYMBOL (for backward compatibility)
            if ("NSE".equalsIgnoreCase(exchange)) { fallbackKeys.add("market:latest-price:" + cleanSymbol); }
        }

        try {
            // Read quotes and dated baselines in one Redis batch. A baseline is used
            // only when its date matches the exchange calendar.
            List<String> combinedKeys = new ArrayList<>(primaryKeys.size() * 2);
            combinedKeys.addAll(primaryKeys);
            combinedKeys.addAll(fallbackKeys);

            List<String> baselineCloseKeys = new ArrayList<>(entries.size());
            List<String> baselineDateKeys = new ArrayList<>(entries.size());
            for (int i = 0; i < entries.size(); i++) {
                String symbol = normalizeSymbol(entries.get(i).getKey());
                baselineCloseKeys.add("market:prev-close:" + symbol);
                baselineDateKeys.add("market:prev-close-date:" + symbol);
            }
            combinedKeys.addAll(baselineCloseKeys);
            combinedKeys.addAll(baselineDateKeys);
            entries.forEach(entry -> combinedKeys.add(marketDepthKey(entry.getKey())));

            List<String> allValues = redisTemplate.opsForValue().multiGet(combinedKeys);
            
            int n = entries.size();
            List<String> jsonList = (allValues != null && allValues.size() >= n) ? allValues.subList(0, n) : null;
            List<String> fallbackJsonList = (allValues != null && allValues.size() >= 2 * n) ? allValues.subList(n, 2 * n) : null;
            List<String> baselineCloseList = (allValues != null && allValues.size() >= 3 * n)
                    ? allValues.subList(2 * n, 3 * n) : null;
            List<String> baselineDateList = (allValues != null && allValues.size() >= 4 * n)
                    ? allValues.subList(3 * n, 4 * n) : null;
            if (jsonList != null || fallbackJsonList != null) {
                for (int i = 0; i < entries.size(); i++) {
                    OHLCQuote quote = entries.get(i).getValue();
                    if (quote == null) continue;
                    int depthIndex = 4 * n + i;
                    if (allValues.size() > depthIndex) overlayStreamDepth(quote, allValues.get(depthIndex));

                    // Populate only a quote snapshot that belongs to the expected session.
                    // Dual-key freshness resolution: resolves between prefixed (NSE:SYMBOL) and bare (SYMBOL)
                    // and picks the freshest, session-valid snapshot, eliminating ghost key shadowing.
                    String primaryJson = (jsonList != null && i < jsonList.size()) ? jsonList.get(i) : null;
                    String fallbackJson = (fallbackJsonList != null && i < fallbackJsonList.size()) ? fallbackJsonList.get(i) : null;
                    String json = selectFreshestSnapshotJson(primaryJson, fallbackJson, exchanges.get(i));
                    if (json != null) {
                        try {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> latestData = objectMapper.readValue(json, Map.class);
                            double latestPrice = ((Number) latestData.getOrDefault("lastPrice", 0.0)).doubleValue();
                            double prevClose = ((Number) latestData.getOrDefault("previousClose", 0.0)).doubleValue();
                            LocalDate quoteDate = readDate(latestData.get("quoteTradeDate"));
                            LocalDate expectedDate = expectedQuoteSessionDate(exchanges.get(i));
                            boolean usable = isUsableLiveSnapshot(latestData, exchanges.get(i));
                            log.info("overlayLatestPrices", "Evaluating symbol={} latestPrice={} quoteDate={} expectedDate={} usable={}",
                                    entries.get(i).getKey(), latestPrice, quoteDate, expectedDate, usable);
                            if (!usable) {
                                log.info("overlayLatestPrices", "Ignoring stale quote snapshot symbol={} quoteDate={} expectedDate={}",
                                        entries.get(i).getKey(), quoteDate, expectedDate);
                                continue;
                            }

                            // Meaningful Comment: Relative Timestamp & Freshness Precedence (Section 28.1 & 30.2).
                            // If the incoming quote already has an authoritative timestamp from Upstox REST API
                            // and Redis contains an older or equal snapshot, do NOT overwrite fresh broker prices!
                            // Only overlay live tick data if Redis snapshot is strictly newer (e.g. live WebSocket tick vs 5m candle bar).
                            Instant incomingTimestamp = quote.getQuoteTimestamp();
                            Instant quoteInstant = null;
                            Object quoteTimestamp = latestData.get("quoteTimestamp");
                            if (quoteTimestamp instanceof String timestamp && !timestamp.isBlank()) {
                                try { quoteInstant = Instant.parse(timestamp); } catch (RuntimeException ignored) { }
                            }

                            boolean brokerQuoteIsNewer = incomingTimestamp != null && quoteInstant != null
                                    && !quoteInstant.isAfter(incomingTimestamp);

                            // Previous close baseline recovery (June fix):
                            // Even if broker quote is newer, if it lacks previousClose (<= 0.0), restore baseline from Redis snapshot.
                            if (prevClose > 0 && Double.isFinite(prevClose)) {
                                if (quote.getPreviousClose() <= 0.0 || !brokerQuoteIsNewer) {
                                    quote.setPreviousClose(prevClose);
                                }
                            }

                            if (!brokerQuoteIsNewer) {
                                Object change = latestData.get("change");
                                if (change instanceof Number number && Double.isFinite(number.doubleValue())) {
                                    quote.setChange(number.doubleValue());
                                }
                                Object changePercent = latestData.get("changePercent");
                                if (changePercent instanceof Number number && Double.isFinite(number.doubleValue())) {
                                    quote.setChangePercent(number.doubleValue());
                                }
                                Object volume = latestData.get("volume");
                                if (volume instanceof Number number && number.longValue() >= 0) {
                                    quote.setVolume(number.longValue());
                                }
                                Object oi = latestData.get("oi");
                                if (oi instanceof Number number && number.longValue() >= 0) {
                                    quote.setOi(number.longValue());
                                }
                                // Keep previousOi scoped to this instrument's quote entry.
                                Object previousOi = latestData.get("previousOi");
                                if (previousOi instanceof Number number && number.longValue() >= 0) {
                                    quote.setPreviousOi(number.longValue());
                                }
                                Object oiDayHigh = latestData.get("oiDayHigh");
                                if (oiDayHigh instanceof Number number && number.longValue() >= 0) {
                                    quote.setOiDayHigh(number.longValue());
                                }
                                Object oiDayLow = latestData.get("oiDayLow");
                                if (oiDayLow instanceof Number number && number.longValue() >= 0) {
                                    quote.setOiDayLow(number.longValue());
                                }
                                Object averagePrice = latestData.get("averagePrice");
                                if (averagePrice instanceof Number number && Double.isFinite(number.doubleValue())) {
                                    quote.setAveragePrice(number.doubleValue());
                                }
                                Object totalBuyQuantity = latestData.get("totalBuyQuantity");
                                if (totalBuyQuantity instanceof Number number && Double.isFinite(number.doubleValue())) {
                                    quote.setTotalBuyQuantity(number.doubleValue());
                                }
                                Object totalSellQuantity = latestData.get("totalSellQuantity");
                                if (totalSellQuantity instanceof Number number && Double.isFinite(number.doubleValue())) {
                                    quote.setTotalSellQuantity(number.doubleValue());
                                }
                                Object lowerCircuitLimit = latestData.get("lowerCircuitLimit");
                                if (lowerCircuitLimit instanceof Number number && Double.isFinite(number.doubleValue())) {
                                    quote.setLowerCircuitLimit(number.doubleValue());
                                }
                                Object upperCircuitLimit = latestData.get("upperCircuitLimit");
                                if (upperCircuitLimit instanceof Number number && Double.isFinite(number.doubleValue())) {
                                    quote.setUpperCircuitLimit(number.doubleValue());
                                }
                                Object depth = latestData.get("marketDepth");
                                if (quote.getMarketDepthTimestamp() == null && depth instanceof Map<?, ?>) {
                                    quote.setMarketDepth(objectMapper.convertValue(depth,
                                            com.am.marketdata.common.model.QuoteDepth.class));
                                }
                                if (quoteInstant != null) {
                                    quote.setQuoteTimestamp(quoteInstant);
                                }
                                if (quoteDate != null) {
                                    quote.setQuoteTradeDate(quoteDate);
                                }
                                if (marketHoursService.isMarketOpen() && quote.getMarketDepth() != null && quote.getMarketDepthTimestamp() == null && !isFreshMarketDepth(quote, entries.get(i).getKey())) {
                                    quote.setMarketDepth(null);
                                }
                                if (latestPrice > 0) {
                                    // FRESHNESS FIX (Rule 4): Same-session live tick / snapshot ALWAYS takes
                                    // precedence over any cached intraday bar. Both during market hours and after hours,
                                    // the session's verified latest snapshot is the authoritative lastPrice.
                                    quote.setLastPrice(latestPrice);
                                    if (overlayBarClose && quote.getOhlc() != null) {
                                        quote.getOhlc().setClose(latestPrice);
                                    }
                                }
                                // Populate OHLC from latest-price Redis JSON if missing or zeroes
                                double openVal = ((Number) latestData.getOrDefault("open", 0.0)).doubleValue();
                                double highVal = ((Number) latestData.getOrDefault("high", 0.0)).doubleValue();
                                double lowVal = ((Number) latestData.getOrDefault("low", 0.0)).doubleValue();
                                double closeVal = latestPrice > 0 ? latestPrice : ((Number) latestData.getOrDefault("close", 0.0)).doubleValue();
                                if (openVal > 0 || highVal > 0 || lowVal > 0 || closeVal > 0) {
                                    if (quote.getOhlc() == null || quote.getOhlc().getClose() == 0.0) {
                                        OHLCQuote.OHLC ohlcObj = quote.getOhlc() != null ? quote.getOhlc() : new OHLCQuote.OHLC();
                                        if (openVal > 0) ohlcObj.setOpen(openVal);
                                        if (highVal > 0) ohlcObj.setHigh(highVal);
                                        if (lowVal > 0) ohlcObj.setLow(lowVal);
                                        if (closeVal > 0) ohlcObj.setClose(closeVal);
                                        quote.setOhlc(ohlcObj);
                                    }
                                }
                            }

                            // Meaningful Comment: Populate change and changePercent whenever baseline previousClose is available (Section 30.7)
                            if (quote.getPreviousClose() > 0.0 && quote.getLastPrice() > 0.0
                                    && (quote.getChange() == null || quote.getChange() == 0.0)) {
                                double chg = quote.getLastPrice() - quote.getPreviousClose();
                                quote.setChange(chg);
                                quote.setChangePercent((chg / quote.getPreviousClose()) * 100.0);
                            }
                        } catch (Exception parseEx) {
                            log.warn("overlayLatestPrices", "Failed to parse Redis latest-price JSON for symbol {}: {}",
                                    entries.get(i).getKey(), parseEx.getMessage());
                        }
                    }
                }
            }

            // A dated scalar baseline avoids the repeated Mongo fallback when the
            // websocket snapshot did not carry previousClose. It never replaces LTP.
            if (baselineCloseList != null && baselineDateList != null) {
                for (int i = 0; i < entries.size(); i++) {
                    OHLCQuote quote = entries.get(i).getValue();
                    LocalDate expectedDate = expectedQuoteSessionDate(exchanges.get(i));
                    if (quote == null || quote.getPreviousClose() > 0.0 || expectedDate == null) continue;
                    String close = baselineCloseList.get(i);
                    String date = baselineDateList.get(i);
                    if (date != null && date.equals(expectedDate.toString())) {
                        try {
                            double parsed = Double.parseDouble(close);
                            if (Double.isFinite(parsed) && parsed > 0.0) {
                                quote.setPreviousClose(parsed);
                                if (quote.getLastPrice() > 0.0 && (quote.getChange() == null || quote.getChange() == 0.0)) {
                                    double chg = quote.getLastPrice() - parsed;
                                    quote.setChange(chg);
                                    quote.setChangePercent((chg / parsed) * 100.0);
                                }
                            }
                        } catch (RuntimeException ignored) {
                            // Invalid cache metadata falls through to the existing Mongo fallback.
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("overlayLatestPrices", "Batch overlay failed for {} symbols: {}", primaryKeys.size(), ex.getMessage(), ex);
        }

        // Mongo snapshots are useful only when they match the expected quote session.
        if (previousCloseRepository != null) {
            List<String> missingSymbols = new ArrayList<>();
            for (Map.Entry<String, OHLCQuote> entry : result.entrySet()) {
                if (entry.getValue() != null && entry.getValue().getPreviousClose() == 0.0) {
                    String norm = normalizeSymbol(entry.getKey());
                    if (norm != null) {
                        missingSymbols.add(norm);
                    }
                }
            }

            if (!missingSymbols.isEmpty()) {
                try {
                    List<PreviousCloseDocument> mongoDocs = previousCloseRepository.findBySymbolIn(missingSymbols);
                    if (mongoDocs != null && !mongoDocs.isEmpty()) {
                        Map<String, String> verifiedRedisBaseline = new HashMap<>();
                        Map<String, PreviousCloseDocument> dbCloseMap = mongoDocs.stream()
                                .filter(d -> d.getPreviousClose() != null && d.getPreviousClose() > 0)
                                .collect(Collectors.toMap(PreviousCloseDocument::getSymbol, d -> d, (v1, v2) -> v1));

                        for (Map.Entry<String, OHLCQuote> entry : result.entrySet()) {
                            OHLCQuote quote = entry.getValue();
                            if (quote != null && quote.getPreviousClose() == 0.0) {
                                String norm = normalizeSymbol(entry.getKey());
                                PreviousCloseDocument document = dbCloseMap.get(norm);
                                String rawSymbol = entry.getKey();
                                String exchange = rawSymbol.contains(":") ? rawSymbol.substring(0, rawSymbol.indexOf(':'))
                                        : (rawSymbol.contains("|") ? rawSymbol.substring(0, rawSymbol.indexOf('|')) : "NSE");
                                LocalDate expectedDate = expectedQuoteSessionDate(exchange);
                                boolean isSessionMatch = document != null && document.getPreviousClose() != null && document.getPreviousClose() > 0
                                        && expectedDate != null && expectedDate.toString().equals(document.getTradeDate());
                                if (isSessionMatch) {
                                    quote.setPreviousClose(document.getPreviousClose());
                                    if (quote.getLastPrice() > 0.0 && (quote.getChange() == null || quote.getChange() == 0.0)) {
                                        double chg = quote.getLastPrice() - document.getPreviousClose();
                                        quote.setChange(chg);
                                        quote.setChangePercent((chg / document.getPreviousClose()) * 100.0);
                                    }
                                    verifiedRedisBaseline.put("market:prev-close:" + norm,
                                            String.valueOf(document.getPreviousClose()));
                                    verifiedRedisBaseline.put("market:prev-close-date:" + norm,
                                            document.getTradeDate());
                                }
                            }
                        }
                        if (!verifiedRedisBaseline.isEmpty()) {
                            // Cache only a calendar-verified baseline. The next request can
                            // use the dated Redis metadata without repeating this Mongo query.
                            redisTemplate.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
                                for (Map.Entry<String, String> baseline : verifiedRedisBaseline.entrySet()) {
                                    byte[] key = redisTemplate.getStringSerializer().serialize(baseline.getKey());
                                    byte[] value = redisTemplate.getStringSerializer().serialize(baseline.getValue());
                                    connection.setEx(key, 26 * 3600, value);
                                }
                                return null;
                            });
                        }
                    }
                } catch (Exception mongoEx) {
                    log.warn("overlayLatestPrices", "Failed to fetch previousClose from MongoDB fallback: " + mongoEx.getMessage());
                }
            }

            // Meaningful Comment: Index symbol previousClose resolution (Section 30.5).
            // Indices (e.g. NIFTY 50, NIFTY BANK) are stored in collection stock_indices_market_data,
            // NOT previousCloseRepository. Check stockIndicesMarketDataService for any index quotes still lacking previousClose.
            if (stockIndicesMarketDataService != null) {
                Set<String> missingIndexSymbols = new HashSet<>();
                for (Map.Entry<String, OHLCQuote> entry : result.entrySet()) {
                    if (entry.getValue() != null && entry.getValue().getPreviousClose() == 0.0) {
                        String norm = normalizeSymbol(entry.getKey());
                        if (norm != null) {
                            if (indexSymbolRegistry != null) {
                                norm = indexSymbolRegistry.normalizeSymbol(norm);
                            }
                            missingIndexSymbols.add(norm);
                        }
                    }
                }
                if (!missingIndexSymbols.isEmpty()) {
                    try {
                        List<com.am.common.investment.model.stockindice.StockIndicesMarketData> indexDocs =
                                stockIndicesMarketDataService.findByIndexSymbols(missingIndexSymbols);
                        if (indexDocs != null && !indexDocs.isEmpty()) {
                            for (com.am.common.investment.model.stockindice.StockIndicesMarketData doc : indexDocs) {
                                if (doc != null && doc.getIndexSymbol() != null && doc.getMetadata() != null
                                        && doc.getMetadata().getPreviousClose() != null && doc.getMetadata().getPreviousClose() > 0) {
                                    double pClose = doc.getMetadata().getPreviousClose();
                                    for (Map.Entry<String, OHLCQuote> entry : result.entrySet()) {
                                        String norm = normalizeSymbol(entry.getKey());
                                        if (norm != null && indexSymbolRegistry != null) {
                                            norm = indexSymbolRegistry.normalizeSymbol(norm);
                                        }
                                        if (doc.getIndexSymbol().equalsIgnoreCase(norm)) {
                                            OHLCQuote q = entry.getValue();
                                            if (q != null && q.getPreviousClose() == 0.0) {
                                                q.setPreviousClose(pClose);
                                                if (q.getLastPrice() > 0.0 && (q.getChange() == null || q.getChange() == 0.0)) {
                                                    double chg = q.getLastPrice() - pClose;
                                                    q.setChange(chg);
                                                    q.setChangePercent((chg / pClose) * 100.0);
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Exception idxEx) {
                        log.warn("overlayLatestPrices", "Failed to fetch index previousClose from stock_indices_market_data: {}", idxEx.getMessage());
                    }
                }
            }

            // Meaningful Comment: Self-healing fallback. If any symbols still have previousClose = 0.0 after MongoDB lookup (e.g. they are missing in Nifty 500
            // and the scheduler never synced them), fetch them from the Historical API dynamically and cache them immediately.
            List<String> finalMissingSymbols = new java.util.ArrayList<>();
            for (Map.Entry<String, OHLCQuote> entry : result.entrySet()) {
                if (entry.getValue() != null && entry.getValue().getPreviousClose() == 0.0) {
                    finalMissingSymbols.add(entry.getKey());
                }
            }

            if (!finalMissingSymbols.isEmpty()) {
                if (cacheBackfillExecutor != null) {
                    CompletableFuture.runAsync(() -> {
                        try {
                            MarketDataProvider provider = upstoxMarketDataProvider;
                            if (provider != null) {
                                log.info("overlayLatestPrices", "Self-healing (async): Triggering historical fallback sync for " + finalMissingSymbols.size() + " symbols: " + finalMissingSymbols);
                                Map<String, OHLCQuote> freshQuotes = provider.getOHLC(finalMissingSymbols, TimeFrame.DAY);
                                if (freshQuotes != null && !freshQuotes.isEmpty()) {
                                    // Cache backfill the fresh quotes so subsequent reads have previousClose populated
                                    cacheOHLCData(freshQuotes, TimeFrame.DAY);
                                }
                            }
                        } catch (Exception selfHealEx) {
                            log.warn("overlayLatestPrices", "Failed async self-healing previousClose fallback: " + selfHealEx.getMessage());
                        }
                    }, cacheBackfillExecutor);
                }
            }
        }
    }
    /**
     * Batch retrieval of historical data from cache for multiple symbols
     * 
     * @param symbols       List of symbols to retrieve
     * @param timeFrame     The timeframe for the data
     * @param fromDate      Start date in ISO format (yyyy-MM-dd)
     * @param toDate        End date in ISO format (yyyy-MM-dd)
     * @param isIndexSymbol Whether the symbols are index symbols (for index cache
     *                      checking)
     * @return Map of symbol to HistoricalData for all symbols found in cache
     */
    public Map<String, HistoricalData> getHistoricalDataFromCacheBatch(List<String> symbols, TimeFrame timeFrame,
            String fromDate, String toDate, boolean isIndexSymbol) {
        try {
            if (symbols == null || symbols.isEmpty()) {
                return Collections.emptyMap();
            }

            log.info("[BATCH_CACHE]", String.format(
                    "Attempting to retrieve historical data from cache for %d symbols with timeFrame: %s (apiValue: %s), from: %s, to: %s",
                    symbols.size(), timeFrame, timeFrame != null ? timeFrame.getApiValue() : "null", fromDate,
                    toDate));

            Map<String, HistoricalData> result = new HashMap<>();

            // For daily/weekly/monthly/yearly data or multi-day date ranges
            boolean isMultiDay = fromDate != null && toDate != null && !fromDate.equals(toDate);
            if (timeFrame == TimeFrame.DAY || timeFrame == TimeFrame.WEEK || timeFrame == TimeFrame.MONTH
                    || timeFrame == TimeFrame.YEAR || isMultiDay) {

                // Use the date range method to get all data in a single call
                Map<String, List<StockBars>> batchBars = stockCacheService.getHistoricalBarsWithStats(symbols,
                        fromDate, toDate, timeFrame.getApiValue(), isIndexSymbol);

                if (batchBars != null && !batchBars.isEmpty()) {
                    // Process each symbol's data
                    for (Map.Entry<String, List<StockBars>> entry : batchBars.entrySet()) {
                        String symbol = entry.getKey();
                        List<StockBars> stockBarsList = entry.getValue();

                        if (stockBarsList != null && !stockBarsList.isEmpty()) {
                            // Create HistoricalData for this symbol
                            HistoricalData historicalData = new HistoricalData();
                            historicalData.setTradingSymbol(symbol);
                            List<OHLCVTPoint> dataPoints = new ArrayList<>();

                            // Add all bars to the data points
                            for (StockBars stockBars : stockBarsList) {
                                if (stockBars.getBars() != null && !stockBars.getBars().isEmpty()) {
                                    for (OHLCV bar : stockBars.getBars()) {
                                        OHLCVTPoint point = OHLCVTPoint.builder()
                                                .time(bar.getTime())
                                                .open(bar.getOpen())
                                                .high(bar.getHigh())
                                                .low(bar.getLow())
                                                .close(bar.getClose())
                                                .volume(bar.getVolume())
                                                .build();
                                        dataPoints.add(point);
                                    }
                                }
                            }

                            if (!dataPoints.isEmpty()) {
                                historicalData.setDataPoints(dataPoints);
                                result.put(symbol, historicalData);
                            }
                        }
                    }
                }
            } else {
                // For intraday data
                // Batch retrieve intraday bars for all symbols
                Map<String, StockBars> batchBars = stockCacheService.getMultiSymbolBarsWithStats(symbols,
                        timeFrame.getApiValue(), fromDate);

                if (batchBars != null && !batchBars.isEmpty()) {
                    for (Map.Entry<String, StockBars> entry : batchBars.entrySet()) {
                        String symbol = entry.getKey();
                        StockBars stockBars = entry.getValue();

                        if (stockBars != null && stockBars.getBars() != null && !stockBars.getBars().isEmpty()) {
                            result.put(symbol, convertToHistoricalData(symbol, stockBars.getBars()));
                        }
                    }
                }
            }

            if (!result.isEmpty()) {
                log.info("[BATCH_CACHE]",
                        String.format("Retrieved historical data from cache for %d/%d symbols with timeFrame: %s",
                                result.size(), symbols.size(), timeFrame.getApiValue()));
            }

            return result;
        } catch (Exception e) {
            CacheLoggingUtil.logCacheException(log, "BATCH_GET_HISTORICAL_CACHE", String.join(", ", symbols),
                    "Error retrieving historical data from cache in batch", e);
            return Collections.emptyMap();
        }
    }

    /**
     * Cache aggregated historical data at index level
     * 
     * @param indexSymbol     The index symbol (e.g., "NIFTY 50")
     * @param timeFrame       The timeframe for the data
     * @param fromDate        Start date in ISO format (yyyy-MM-dd)
     * @param toDate          End date in ISO format (yyyy-MM-dd)
     * @param constituentData Map of constituent symbol to HistoricalData
     */
    public void cacheIndexHistoricalData(String indexSymbol, TimeFrame timeFrame, String fromDate, String toDate,
            Map<String, HistoricalData> constituentData) {
        try {
            if (constituentData == null || constituentData.isEmpty()) {
                log.warn("[INDEX_CACHE]", "No constituent data to cache for index: " + indexSymbol);
                return;
            }

            String cacheKey = String.format("index:historical:%s:%s:%s:%s",
                    indexSymbol.toUpperCase(), timeFrame.getApiValue(), fromDate, toDate);

            // Convert the map to a format suitable for Redis storage
            // We'll store it as a hash with each constituent as a field
            Map<String, String> hashData = new HashMap<>();
            for (Map.Entry<String, HistoricalData> entry : constituentData.entrySet()) {
                String symbol = entry.getKey();
                HistoricalData data = entry.getValue();

                // Serialize the HistoricalData to JSON string
                try {
                    String jsonData = serializeHistoricalData(data);
                    hashData.put(symbol, jsonData);
                } catch (Exception e) {
                    log.warn("[INDEX_CACHE]", "Failed to serialize data for symbol: " + symbol, e);
                }
            }

            if (!hashData.isEmpty()) {
                stockCacheService.cacheIndexHistoricalData(cacheKey, hashData);
                log.info("[INDEX_CACHE]",
                        String.format("Cached index historical data for %s with %d constituents (key: %s)",
                                indexSymbol, constituentData.size(), cacheKey));
            }
        } catch (Exception e) {
            CacheLoggingUtil.logCacheException(log, "CACHE_INDEX_HISTORICAL", indexSymbol,
                    "Error caching index historical data", e);
        }
    }

    /**
     * Retrieve cached index-level historical data
     * 
     * @param indexSymbol The index symbol (e.g., "NIFTY 50")
     * @param timeFrame   The timeframe for the data
     * @param fromDate    Start date in ISO format (yyyy-MM-dd)
     * @param toDate      End date in ISO format (yyyy-MM-dd)
     * @return Map of constituent symbol to HistoricalData if found, null otherwise
     */
    public Map<String, HistoricalData> getIndexHistoricalDataFromCache(String indexSymbol, TimeFrame timeFrame,
            String fromDate, String toDate) {
        try {
            String cacheKey = String.format("index:historical:%s:%s:%s:%s",
                    indexSymbol.toUpperCase(), timeFrame.getApiValue(), fromDate, toDate);

            Map<String, String> hashData = stockCacheService.getIndexHistoricalData(cacheKey);

            if (hashData != null && !hashData.isEmpty()) {
                Map<String, HistoricalData> result = new HashMap<>();

                for (Map.Entry<String, String> entry : hashData.entrySet()) {
                    String symbol = entry.getKey();
                    String jsonData = entry.getValue();

                    try {
                        HistoricalData data = deserializeHistoricalData(jsonData);
                        result.put(symbol, data);
                    } catch (Exception e) {
                        log.warn("[INDEX_CACHE]", "Failed to deserialize data for symbol: " + symbol, e);
                    }
                }

                if (!result.isEmpty()) {
                    log.info("[INDEX_CACHE]",
                            String.format("Retrieved index historical data from cache for %s with %d constituents",
                                    indexSymbol, result.size()));
                    return result;
                }
            }

            return null;
        } catch (Exception e) {
            CacheLoggingUtil.logCacheException(log, "GET_INDEX_HISTORICAL_CACHE", indexSymbol,
                    "Error retrieving index historical data from cache", e);
            return null;
        }
    }

    /**
     * Serialize HistoricalData to JSON string using Jackson
     */
    private String serializeHistoricalData(HistoricalData data) throws Exception {
        return objectMapper.writeValueAsString(data);
    }

    /**
     * Deserialize JSON string to HistoricalData using Jackson
     */
    private HistoricalData deserializeHistoricalData(String jsonData) throws Exception {
        return objectMapper.readValue(jsonData, HistoricalData.class);
    }

    public HistoricalData getHistoricalDataFromCache(String symbol, TimeFrame timeFrame, String fromDate,
            String toDate) {
        try {
            // Parse dates
            LocalDate from = LocalDate.parse(fromDate, DateTimeFormatter.ISO_LOCAL_DATE);
            LocalDate to = LocalDate.parse(toDate, DateTimeFormatter.ISO_LOCAL_DATE);

            // For daily data
            if (timeFrame == TimeFrame.DAY || timeFrame == TimeFrame.WEEK || timeFrame == TimeFrame.MONTH
                    || timeFrame == TimeFrame.YEAR) {
                // Get historical bars for each day in the range
                List<OHLCV> points = new ArrayList<>();
                Map<String, String> cacheHits = new HashMap<>();

                // Iterate through each day in the range
                LocalDate current = from;
                while (!current.isAfter(to)) {
                    String dateStr = current.format(DateTimeFormatter.ISO_LOCAL_DATE);
                    String cacheKey = String.format("stock:historical:%s:%s:%s",
                            symbol.toUpperCase(), timeFrame.getApiValue(), dateStr);

                    StockBars stockBars = stockCacheService.getBarsWithStats(symbol, timeFrame.getApiValue(), dateStr);
                    List<OHLCV> bars = (stockBars != null) ? stockBars.getBars() : null;
                    OHLCV bar = null;
                    if (bars != null && !bars.isEmpty()) {
                        bar = bars.get(0);

                        // Record the cache hit for logging
                        cacheHits.put(cacheKey, String.format("O:%.2f,H:%.2f,L:%.2f,C:%.2f",
                                bar.getOpen(), bar.getHigh(), bar.getLow(), bar.getClose()));
                    }

                    if (bar != null) {
                        points.add(bar);
                    }

                    current = current.plusDays(1);
                }

                if (!points.isEmpty()) {
                    // Always log just the count in INFO
                    log.info("getHistoricalDataFromCache",
                            String.format(
                                    "Retrieved %d historical data points from cache for symbol: %s (%d cache hits)",
                                    points.size(), symbol, cacheHits.size()));

                    return convertToHistoricalData(symbol, points);
                }
            } else {
                // For intraday data
                // Get intraday bars for the specified interval
                String dateStr = from.format(DateTimeFormatter.ISO_LOCAL_DATE);
                String cacheKey = String.format("stock:intraday:%s:%s:%s",
                        symbol.toUpperCase(), timeFrame.getApiValue(), dateStr);

                StockBars stockBars = stockCacheService.getBarsWithStats(symbol, timeFrame.getApiValue(), dateStr);
                List<OHLCV> bars = (stockBars != null) ? stockBars.getBars() : null;

                if (bars != null && !bars.isEmpty()) {
                    // Log the cache hit
                    log.info("getHistoricalDataFromCache",
                            String.format("Retrieved %d intraday data points from cache for symbol: %s with key: %s",
                                    bars.size(), symbol, cacheKey));

                    return convertToHistoricalData(symbol, bars);
                }
            }

            return null;
        } catch (Exception e) {
            // Use the specialized exception logging
            CacheLoggingUtil.logCacheException(log, "GET_HISTORICAL_CACHE", symbol,
                    "Error retrieving historical data from cache", e);
            return null;
        }
    }

    /**
     * Convert OHLCV list to HistoricalData
     *
     * @param symbol The trading symbol
     * @param points List of OHLCV objects
     * @return HistoricalData object
     */
    private HistoricalData convertToHistoricalData(String symbol, List<OHLCV> points) {
        HistoricalData historicalData = new HistoricalData();
        historicalData.setTradingSymbol(symbol);

        List<OHLCVTPoint> ohlcvtPoints = points.stream().map(point -> OHLCVTPoint.builder()
                .time(point.getTime())
                .open(point.getOpen())
                .high(point.getHigh())
                .low(point.getLow())
                .close(point.getClose())
                .volume(point.getVolume())
                .build()).collect(Collectors.toList());
        // Set the OHLCV list directly as dataPoints
        historicalData.setDataPoints(ohlcvtPoints);

        // No need for additional logging here as the calling methods already log the
        // details

        return historicalData;
    }

    /**
     * Create an OHLCQuote object from an OHLCV
     *
     * @param bar The OHLCV bar
     * @return OHLCQuote object
     */
    private OHLCQuote createOHLCQuoteFromBar(OHLCV bar) {
        // Create a new OHLCQuote object
        OHLCQuote quote = new OHLCQuote();

        // Create and set the OHLC object
        OHLCQuote.OHLC ohlc = new OHLCQuote.OHLC();
        ohlc.setOpen(bar.getOpen());
        ohlc.setHigh(bar.getHigh());
        ohlc.setLow(bar.getLow());
        ohlc.setClose(bar.getClose());

        // Redis OHLC bars may omit lastPrice; the candle close is the valid
        // last price fallback and must not turn a cache hit into a provider call.
        quote.setOhlc(ohlc);
        quote.setLastPrice(bar.getLastPrice() != null ? bar.getLastPrice() : bar.getClose());

        return quote;
    }

    /**
     * Get quotes for a list of symbols with timeframe support
     * 
     * @param symbols       List of trading symbols
     * @param isIndexSymbol Whether the symbols are index symbols
     * @param timeFrame     The timeframe for the quotes
     * @param forceRefresh  Whether to force refresh from provider
     * @return Map containing quotes or error information
     */
    public Map<String, Object> getQuotes(Set<String> symbols, boolean isIndexSymbol, TimeFrame timeFrame,
            boolean forceRefresh) {
        try {
            // Log the request
            log.info("getQuotes", String.format("Getting quotes for %d symbols with timeFrame: %s, forceRefresh: %s",
                    symbols.size(), timeFrame.getApiValue(), forceRefresh));

            // Convert Set<String> to List<String>
            List<String> symbolList = new ArrayList<>(symbols);

            // Try to get data from cache first if not forcing refresh
            if (!forceRefresh) {
                Map<String, OHLCQuote> cachedData = getOHLCFromCache(symbolList, timeFrame);
                if (!cachedData.isEmpty()) {
                    // The bar cache holds historical OHLC only. Overlay the latest Redis quote
                    // snapshot so fresh price details and order-book depth reach API consumers.
                    overlayLatestPrices(cachedData);
                    log.info("getQuotes", String.format("Retrieved quotes from cache for %d symbols with timeFrame: %s",
                            cachedData.size(), timeFrame.getApiValue()));
                    Map<String, Object> response = new HashMap<>();
                    response.put("quotes", cachedData);
                    response.put("source", "cache");
                    return response;
                }

                // LATENCY OPTIMIZATION: When intraday bar cache is empty, check Redis latest-price snapshots
                // before falling back to the slow external provider. If valid quotes exist for the requested
                // symbols, return them directly (<2ms) without hitting Upstox.
                Map<String, OHLCQuote> latestPrices = getLatestPrices(symbols);
                if (!latestPrices.isEmpty()) {
                    overlayLatestPrices(latestPrices);
                    log.info("getQuotes", String.format("Retrieved quotes from latest-price cache for %d symbols",
                            latestPrices.size()));
                    Map<String, Object> response = new HashMap<>();
                    response.put("quotes", latestPrices);
                    response.put("source", "cache");
                    return response;
                }
            }

            log.info("getQuotes", String.format("Fetching quotes from provider for %d symbols with timeFrame: %s",
                    symbols.size(), timeFrame.getApiValue()));
            MarketDataService marketDataService = ApplicationContextProvider.getBean(MarketDataService.class);
            Map<String, OHLCQuote> providerData = marketDataService.getOHLC(symbolList, timeFrame, true, null);

            if (providerData == null || providerData.isEmpty()) {
                log.warn("getQuotes",
                        "No quotes data returned from provider for timeFrame: " + timeFrame.getApiValue());
                Map<String, Object> errorResponse = new HashMap<>();
                errorResponse.put("ERROR", Map.of(
                        "error", "NO_DATA",
                        "message", "No quotes data available for the requested symbols and timeframe"));
                return errorResponse;
            }

            cacheOHLCData(providerData, timeFrame);

            Map<String, Object> response = new HashMap<>();
            response.put("quotes", providerData);
            response.put("source", "provider");

            return response;
        } catch (Exception e) {
            // Log the error
            CacheLoggingUtil.logCacheException(log, "GET_QUOTES", String.join(", ", symbols),
                    "Error retrieving quotes", e);

            // Return error response
            Map<String, Object> errorResponse = new HashMap<>();
            errorResponse.put("ERROR", Map.of(
                    "error", "PROVIDER_ERROR",
                    "message", e.getMessage()));
            return errorResponse;
        }
    }

    private record CachedDepth(com.am.marketdata.common.model.QuoteDepth depth, Instant timestamp) {}

    private String marketDepthKey(String rawSymbol) {
        String[] parts = rawSymbol.trim().toUpperCase(java.util.Locale.ROOT).split("[:|]", 2);
        String exchange = parts.length == 2 ? parts[0] : "NSE";
        if (exchange.endsWith("_EQ")) {
            exchange = exchange.substring(0, exchange.length() - 3);
        }
        return "market:latest-depth:" + exchange + ":" + parts[parts.length - 1];
    }

    private void overlayStreamDepth(OHLCQuote quote, String json) {
        if (json == null) return;
        try {
            CachedDepth depth = objectMapper.readValue(json, CachedDepth.class);
            if (depth.timestamp() != null && (quote.getMarketDepthTimestamp() == null
                            || depth.timestamp().isAfter(quote.getMarketDepthTimestamp()))) {
                quote.setMarketDepth(depth.depth());
                quote.setMarketDepthTimestamp(depth.timestamp());
            }
        } catch (Exception e) {
            log.warn("overlayStreamDepth", "Invalid cached depth payload", e);
        }
    }

    private boolean isFreshMarketDepth(OHLCQuote quote, String symbol) {
        if (quote == null || quote.getMarketDepth() == null
                || marketDepthMaxAgeSeconds <= 0) return false;
        // Market closure alone does not make a recent exchange snapshot stale.
        // The timestamp check prevents an old order book from being shown as current.
        long maxAgeMillis = TimeUnit.SECONDS.toMillis(marketDepthMaxAgeSeconds);
        return MarketDepthFreshness.isFresh(quote.getMarketDepthTimestamp() != null
                ? quote.getMarketDepthTimestamp() : quote.getQuoteTimestamp(), maxAgeMillis);
    }

    public void setActiveProvider(String providerName) {
        stockCacheService.setActiveProvider(providerName);
    }

    public String getActiveProvider() {
        return stockCacheService.getActiveProvider();
    }

    /**
     * Cache the latest streaming prices strictly in Redis with a 6-hour TTL.
     * Normalized format is used.
     */
    public boolean cacheLatestPrices(Map<String, OHLCQuote> quotes) {
        if (quotes == null || quotes.isEmpty()) {
            return false;
        }

        try {
            // Step 1: Pre-normalize all symbols and build lookup keys to check Redis
            List<String> normalizedSymbols = new ArrayList<>();
            List<String> redisPrevCloseKeys = new ArrayList<>();
            List<String> redisPrevCloseDateKeys = new ArrayList<>();
            Map<String, String> normalizedToRaw = new HashMap<>();

            for (String rawSymbol : quotes.keySet()) {
                String symbol = rawSymbol;
                if (symbol.contains("|")) {
                    symbol = symbol.substring(symbol.indexOf("|") + 1);
                }
                if (symbol.contains(":")) {
                    symbol = symbol.substring(symbol.indexOf(":") + 1);
                }
                symbol = symbol.toUpperCase().trim();
                normalizedSymbols.add(symbol);
                redisPrevCloseKeys.add("market:prev-close:" + symbol);
                redisPrevCloseDateKeys.add("market:prev-close-date:" + symbol);
                normalizedToRaw.put(symbol, rawSymbol);
            }

            // Step 2: Bulk multiGet to check which prev-close keys are already in Redis
            List<String> existingCloseMetadata = Collections.emptyList();
            List<String> closeLookupKeys = new ArrayList<>(redisPrevCloseKeys.size() * 2);
            closeLookupKeys.addAll(redisPrevCloseKeys);
            closeLookupKeys.addAll(redisPrevCloseDateKeys);
            try {
                existingCloseMetadata = redisTemplate.opsForValue().multiGet(closeLookupKeys);
            } catch (Exception redisCheckEx) {
                log.warn("cacheLatestPrices", "Failed to check previous-close cache metadata, refreshing dated values", redisCheckEx);
            }

            // Map each symbol to whether it already has a previous close cached
            Map<String, String> existingPrevCloseBySymbol = new HashMap<>();
            Map<String, String> existingPrevCloseDateBySymbol = new HashMap<>();
            for (int i = 0; i < normalizedSymbols.size(); i++) {
                String symbol = normalizedSymbols.get(i);
                String existingValue = existingCloseMetadata != null && i < existingCloseMetadata.size()
                        ? existingCloseMetadata.get(i) : null;
                int dateIndex = normalizedSymbols.size() + i;
                String existingDate = existingCloseMetadata != null && dateIndex < existingCloseMetadata.size()
                        ? existingCloseMetadata.get(dateIndex) : null;
                if (existingValue == null) {
                    SessionClose hot = hotPreviousCloses.get("NSE:" + symbol);
                    if (hot == null) hot = hotPreviousCloses.get("BSE:" + symbol);
                    if (hot != null) {
                        existingValue = String.valueOf(hot.price());
                        existingDate = hot.sessionDate() != null ? hot.sessionDate().toString() : null;
                    }
                }
                existingPrevCloseBySymbol.put(symbol, existingValue);
                existingPrevCloseDateBySymbol.put(symbol, existingDate);
            }

            // Step 3: Accumulate Redis pipeline commands and MongoDB documents
            Map<String, String> latestPriceRedisWrites = new HashMap<>();
            Map<String, Long> latestPriceSourceTimes = new HashMap<>();
            Map<String, String> prevCloseRedisWrites = new HashMap<>();
            List<PreviousCloseDocument> mongoPrevCloseDocs = new ArrayList<>();

            for (String symbol : normalizedSymbols) {
                String rawSymbol = normalizedToRaw.get(symbol);
                OHLCQuote quote = quotes.get(rawSymbol);
                if (quote == null || quote.getLastPrice() <= 0.0) {
                    continue;
                }

                double lastPrice = quote.getLastPrice();
                double open = quote.getOhlc() != null ? quote.getOhlc().getOpen() : 0.0;
                double high = quote.getOhlc() != null ? quote.getOhlc().getHigh() : 0.0;
                double low = quote.getOhlc() != null ? quote.getOhlc().getLow() : 0.0;
                double previousClose = quote.getPreviousClose();
                LocalDate quoteTradeDate = quote.getQuoteTradeDate();
                if (quoteTradeDate == null && quote.getQuoteTimestamp() != null) {
                    quoteTradeDate = quote.getQuoteTimestamp().atZone(ZoneId.of("Asia/Kolkata")).toLocalDate();
                }
                if (quoteTradeDate == null && isLiveTickOverlayAllowed()) {
                    quoteTradeDate = LocalDate.now(ZoneId.of("Asia/Kolkata"));
                }

                // Refresh a changed previous close. The old scalar key has no date, so
                // leaving yesterday's value in place can override a newer quote snapshot.
                String existingPrevClose = existingPrevCloseBySymbol.get(symbol);
                boolean previousCloseChanged = existingPrevClose == null;
                if (existingPrevClose != null) {
                    try {
                        previousCloseChanged = Math.abs(Double.parseDouble(existingPrevClose) - previousClose) >= 0.005;
                    } catch (NumberFormatException ignored) {
                        previousCloseChanged = true;
                    }
                }
                boolean previousCloseSessionChanged = quoteTradeDate != null
                        && !quoteTradeDate.toString().equals(existingPrevCloseDateBySymbol.get(symbol));
                if (previousClose > 0.0 && (previousCloseChanged || previousCloseSessionChanged)) {
                    if (!isIsin(symbol)) { prevCloseRedisWrites.put("market:prev-close:" + canonicalExchange(rawSymbol) + ":" + symbol, String.valueOf(previousClose)); }
                    if (quoteTradeDate != null) {
                        if (!isIsin(symbol)) { prevCloseRedisWrites.put("market:prev-close-date:" + canonicalExchange(rawSymbol) + ":" + symbol, quoteTradeDate.toString()); }
                        hotPreviousCloses.put("NSE:" + symbol, new SessionClose(quoteTradeDate, previousClose));
                    }

                    if (previousCloseRepository != null && quoteTradeDate != null) {
                        PreviousCloseDocument doc = PreviousCloseDocument.builder()
                                .symbol(symbol)
                                .previousClose(previousClose)
                                .tradeDate(quoteTradeDate.toString())
                                .updatedAt(Instant.now())
                                .build();
                        mongoPrevCloseDocs.add(doc);
                    }
                }

                Map<String, Object> cacheData = new HashMap<>();
                cacheData.put("symbol", symbol);
                cacheData.put("lastPrice", lastPrice);
                cacheData.put("open", open);
                cacheData.put("high", high);
                cacheData.put("low", low);
                if (Double.isFinite(previousClose) && previousClose > 0.0) {
                    double change = lastPrice - previousClose;
                    cacheData.put("previousClose", previousClose);
                    cacheData.put("change", change);
                    cacheData.put("changePercent", change / previousClose * 100.0);
                }
                cacheData.put("updatedAt", System.currentTimeMillis());
                cacheData.put("source", "UPSTOX_WS");
                if (quote.getQuoteTimestamp() != null) {
                    cacheData.put("quoteTimestamp", quote.getQuoteTimestamp().toString());
                }
                if (quoteTradeDate != null) {
                    cacheData.put("quoteTradeDate", quoteTradeDate.toString());
                }
                if (quote.getVolume() != null) cacheData.put("volume", quote.getVolume());
                if (quote.getOi() != null) cacheData.put("oi", quote.getOi());
                if (quote.getPreviousOi() != null) cacheData.put("previousOi", quote.getPreviousOi());
                if (quote.getOiDayHigh() != null) cacheData.put("oiDayHigh", quote.getOiDayHigh());
                if (quote.getOiDayLow() != null) cacheData.put("oiDayLow", quote.getOiDayLow());
                if (quote.getAveragePrice() != null) cacheData.put("averagePrice", quote.getAveragePrice());
                if (quote.getTotalBuyQuantity() != null) cacheData.put("totalBuyQuantity", quote.getTotalBuyQuantity());
                if (quote.getTotalSellQuantity() != null) cacheData.put("totalSellQuantity", quote.getTotalSellQuantity());
                if (quote.getLowerCircuitLimit() != null) cacheData.put("lowerCircuitLimit", quote.getLowerCircuitLimit());
                if (quote.getUpperCircuitLimit() != null) cacheData.put("upperCircuitLimit", quote.getUpperCircuitLimit());
                if (quote.getMarketDepth() != null && quote.getMarketDepthTimestamp() == null) cacheData.put("marketDepth", quote.getMarketDepth());

                String json = objectMapper.writeValueAsString(cacheData);
                // The ordering guard cannot safely compare a quote without a
                // provider source timestamp. Do not let a legacy/fallback value
                // overwrite a newer timestamped live tick in Redis.
                if (quote.getQuoteTimestamp() == null) {
                    log.warn("cacheLatestPrices", "Skipping latest-price cache write for {} because quoteTimestamp is missing", symbol);
                    continue;
                }
                if (isIsin(symbol)) {
                    continue;
                }
                String canonicalKey = canonicalExchange(rawSymbol) + ":" + symbol;
                String qualifiedLatestKey = "market:latest-price:" + canonicalKey;
                latestPriceRedisWrites.put(qualifiedLatestKey, json);
                latestPriceSourceTimes.put(qualifiedLatestKey, quote.getQuoteTimestamp().toEpochMilli());
            }

            // Preserve depth independently so a price-only tick cannot replace it.
            for (var entry : quotes.entrySet()) {
                OHLCQuote quote = entry.getValue();
                if (quote != null && quote.getMarketDepth() != null && quote.getMarketDepthTimestamp() != null) {
                    String depthKey = marketDepthKey(entry.getKey());
                    latestPriceRedisWrites.put(depthKey, objectMapper.writeValueAsString(
                            new CachedDepth(quote.getMarketDepth(), quote.getMarketDepthTimestamp())));
                    latestPriceSourceTimes.put(depthKey, quote.getMarketDepthTimestamp().toEpochMilli());
                }
            }

            // Step 4: Execute bulk Redis pipelined write for latest prices (7 days TTL - weekend & holiday resilient).
            // Timestamped provider ticks use an atomic Redis compare-and-set so a
            // late WebSocket frame cannot overwrite a newer quote.
            if (!latestPriceRedisWrites.isEmpty()) {
                redisTemplate.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
                    for (Map.Entry<String, String> e : latestPriceRedisWrites.entrySet()) {
                        byte[] keyBytes = redisTemplate.getStringSerializer().serialize(e.getKey());
                        byte[] valueBytes = redisTemplate.getStringSerializer().serialize(e.getValue());
                        Long sourceTime = latestPriceSourceTimes.get(e.getKey());
                        if (sourceTime != null && sourceTime > 0) {
                            byte[] timestampKey = redisTemplate.getStringSerializer()
                                    .serialize(e.getKey() + ":source-time");
                            byte[] sourceTimeBytes = String.valueOf(sourceTime).getBytes(StandardCharsets.UTF_8);
                            byte[] ttlBytes = String.valueOf(7 * 24 * 3600).getBytes(StandardCharsets.UTF_8);
                            byte[] scriptBytes = WRITE_NEWER_LATEST_PRICE.getBytes(StandardCharsets.UTF_8);
                            connection.eval(scriptBytes, ReturnType.INTEGER, 2,
                                    keyBytes, timestampKey, sourceTimeBytes, ttlBytes, valueBytes);
                        } else {
                            connection.setEx(keyBytes, 7 * 24 * 3600, valueBytes); // 7 days expiration
                        }
                    }
                    return null;
                });
            }

            // Step 5: Save previous close and its session date together for safe reads.
            if (!prevCloseRedisWrites.isEmpty()) {
                redisTemplate.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
                    for (Map.Entry<String, String> e : prevCloseRedisWrites.entrySet()) {
                        byte[] keyBytes = redisTemplate.getStringSerializer().serialize(e.getKey());
                        byte[] valueBytes = redisTemplate.getStringSerializer().serialize(e.getValue());
                        connection.setEx(keyBytes, 26 * 3600, valueBytes); // 26 hours expiration
                    }
                    return null;
                });
                log.info("cacheLatestPrices", "Pipelined {} new previous close values to Redis", prevCloseRedisWrites.size());
            }

            // Step 6: Bulk save to MongoDB (only for new/uncached previous closes)
            if (previousCloseRepository != null && !mongoPrevCloseDocs.isEmpty()) {
                try {
                    previousCloseRepository.saveAll(mongoPrevCloseDocs);
                    log.info("cacheLatestPrices", "Saved {} new previous close documents to MongoDB in bulk", mongoPrevCloseDocs.size());
                } catch (Exception mongoEx) {
                    log.warn("cacheLatestPrices", "Failed to bulk save previous closes in MongoDB", mongoEx);
                }
            }

            return !latestPriceRedisWrites.isEmpty();

        } catch (Exception e) {
            log.error("cacheLatestPrices", "Error caching latest prices to Redis/MongoDB in bulk", e);
            return false;
        }
    }

    /**
     * Live last-trade overlay is only valid while the cash market is open.
     * Closed / weekend / holiday → official daily close must win (see MarketDataService).
     */
    private boolean isLiveTickOverlayAllowed() {
        if (marketHoursService == null) {
            return true;
        }
        try {
            return marketHoursService.isMarketOpen();
        } catch (Exception e) {
            log.warn("overlayLatestPrices", "Market hours check failed; keeping live-tick overlay: " + e.getMessage());
            return true;
        }
    }

    /**
     * Retrieve the latest streaming prices strictly from Redis.
     */
    public Map<String, OHLCQuote> getLatestPrices(Set<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, OHLCQuote> result = new HashMap<>();
        try {
            List<String> requestedSymbols = new ArrayList<>(symbols);
            // Use MGET in bounded chunks. A NIFTY 500 request must not make 500
            // sequential Redis round trips or build an unbounded command payload.
            for (int start = 0; start < requestedSymbols.size(); start += 500) {
                List<String> chunk = requestedSymbols.subList(start, Math.min(start + 500, requestedSymbols.size()));
                List<String> primaryKeys = new ArrayList<>(chunk.size());
                List<String> fallbackKeys = new ArrayList<>(chunk.size());
                for (String symbol : chunk) {
                    String raw = symbol == null ? "" : symbol.trim().toUpperCase();
                    String exchange = "NSE";
                    if (raw.contains("|")) {
                        String[] parts = raw.split("\\|", 2);
                        exchange = parts[0];
                        raw = parts[1];
                    } else if (raw.contains(":")) {
                        String[] parts = raw.split(":", 2);
                        exchange = parts[0];
                        raw = parts[1];
                    }
                    String cleanSymbol = raw.trim().toUpperCase();
                    // Match cacheLatestPrices key format (NSE_FO|58884 -> NSE:58884).
                    exchange = canonicalExchange(symbol);
                    primaryKeys.add("market:latest-price:" + exchange + ":" + cleanSymbol);
                    if ("NSE".equalsIgnoreCase(exchange)) { fallbackKeys.add("market:latest-price:" + cleanSymbol); }
                }
                List<String> keys = new ArrayList<>(chunk.size() * 2);
                keys.addAll(primaryKeys);
                keys.addAll(fallbackKeys);
                List<String> values = redisTemplate.opsForValue().multiGet(keys);

                for (int index = 0; index < chunk.size(); index++) {
                    String symbol = chunk.get(index);
                    String cleanSymbol = canonicalTicker(symbol);
                    String rawSymbol = symbol == null ? "" : symbol.trim().toUpperCase();
                    String exchange = "NSE";
                    if (rawSymbol.contains("|")) {
                        String[] parts = rawSymbol.split("\\|", 2);
                        exchange = parts[0];
                    } else if (rawSymbol.contains(":")) {
                        String[] parts = rawSymbol.split(":", 2);
                        exchange = parts[0];
                    }
                    String primaryJson = values != null && index < values.size() ? values.get(index) : null;
                    String fallbackJson = values != null && index + chunk.size() < values.size() ? values.get(index + chunk.size()) : null;
                    String json = selectFreshestSnapshotJson(primaryJson, fallbackJson, exchange);
                    if (json != null) {
                    Map<String, Object> map = objectMapper.readValue(json, Map.class);

                    // Only ignore Redis prices as stale during active market hours.
                    // When market is closed, the closing session price remains valid until the next session.
                    if (!isUsableLiveSnapshot(map, exchange)) {
                        log.warn("getLatestPrices", "Redis price for {} is stale or belongs to an unexpected market session; ignoring", cleanSymbol);
                        continue;
                    }

                    double lastPrice = ((Number) map.getOrDefault("lastPrice", 0.0)).doubleValue();
                    double open = ((Number) map.getOrDefault("open", 0.0)).doubleValue();
                    double high = ((Number) map.getOrDefault("high", 0.0)).doubleValue();
                    double low = ((Number) map.getOrDefault("low", 0.0)).doubleValue();
                    double previousClose = ((Number) map.getOrDefault("previousClose", 0.0)).doubleValue();

                    OHLCQuote.OHLC ohlc = new OHLCQuote.OHLC();
                    ohlc.setOpen(open);
                    ohlc.setHigh(high);
                    ohlc.setLow(low);
                    ohlc.setClose(lastPrice);

                    OHLCQuote quote = new OHLCQuote();
                    quote.setLastPrice(lastPrice);
                    quote.setOhlc(ohlc);
                    quote.setPreviousClose(previousClose);
                    LocalDate quoteTradeDate = readDate(map.get("quoteTradeDate"));
                    if (quoteTradeDate != null) {
                        quote.setQuoteTradeDate(quoteTradeDate);
                    }
                    Object quoteTimestamp = map.get("quoteTimestamp");
                    if (quoteTimestamp instanceof String timestamp && !timestamp.isBlank()) {
                        try {
                            quote.setQuoteTimestamp(Instant.parse(timestamp));
                        } catch (RuntimeException ignored) {
                        }
                    }

                    if (Double.isFinite(lastPrice) && lastPrice > 0.0) {
                        result.put(symbol, quote);
                    } else {
                        log.warn("getLatestPrices", "Ignoring non-positive cached last price for {}", cleanSymbol);
                    }
                }
            }
            }
        } catch (Exception e) {
            log.error("getLatestPrices", "Error fetching latest prices from Redis", e);
        }
        return result;
    }

    private String canonicalTicker(String symbol) {
        String cleanSymbol = symbol == null ? "" : symbol.trim().toUpperCase();
        if (cleanSymbol.contains("|")) {
            cleanSymbol = cleanSymbol.substring(cleanSymbol.indexOf("|") + 1);
        }
        if (cleanSymbol.contains(":")) {
            cleanSymbol = cleanSymbol.substring(cleanSymbol.indexOf(":") + 1);
        }
        return cleanSymbol.trim();
    }

    /**
     * Cache option chain data with dynamic TTL.
     * Also updates a 24-hour stale backup cache for disaster recovery / upstream downtime.
     */
    public void cacheOptionChain(String underlyingSymbol, String expiryDate, Map<String, Object> data, boolean isMarketOpen) {
        if (underlyingSymbol == null || data == null || data.isEmpty()) {
            return;
        }
        String cleanSymbol = normalizeSymbol(underlyingSymbol);
        String expiryKey = (expiryDate != null && !expiryDate.isEmpty()) ? expiryDate : "DEFAULT";
        String primaryKey = "market:optionchain:" + cleanSymbol + ":" + expiryKey;
        String staleKey = "market:optionchain:stale:" + cleanSymbol + ":" + expiryKey;

        try {
            String json = objectMapper.writeValueAsString(data);
            // Live market: 60s. After-hours / weekend / holiday: 12 hours
            long ttlSeconds = isMarketOpen ? 60L : 43200L;
            redisTemplate.opsForValue().set(primaryKey, json, ttlSeconds, TimeUnit.SECONDS);

            // Stale backup key valid for 24 hours
            redisTemplate.opsForValue().set(staleKey, json, 86400L, TimeUnit.SECONDS);
            log.info("cacheOptionChain", "Cached option chain for key: " + primaryKey + " with TTL: " + ttlSeconds + "s");
        } catch (Exception e) {
            log.warn("cacheOptionChain", "Failed to cache option chain in Redis: " + e.getMessage());
        }
    }

    /**
     * Get fresh option chain from Redis.
     */
    public Map<String, Object> getOptionChainFromCache(String underlyingSymbol, String expiryDate) {
        if (underlyingSymbol == null) {
            return null;
        }
        String cleanSymbol = normalizeSymbol(underlyingSymbol);
        String expiryKey = (expiryDate != null && !expiryDate.isEmpty()) ? expiryDate : "DEFAULT";
        String primaryKey = "market:optionchain:" + cleanSymbol + ":" + expiryKey;

        try {
            String json = redisTemplate.opsForValue().get(primaryKey);
            if (json != null && !json.isEmpty()) {
                return objectMapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            }
        } catch (Exception e) {
            log.warn("getOptionChainFromCache", "Error reading option chain cache for key: " + primaryKey + ": " + e.getMessage());
        }
        return null;
    }

    /**
     * Get stale fallback option chain when upstream (Upstox) fails.
     */
    public Map<String, Object> getStaleOptionChain(String underlyingSymbol, String expiryDate) {
        if (underlyingSymbol == null) {
            return null;
        }
        String cleanSymbol = normalizeSymbol(underlyingSymbol);
        String expiryKey = (expiryDate != null && !expiryDate.isEmpty()) ? expiryDate : "DEFAULT";
        String staleKey = "market:optionchain:stale:" + cleanSymbol + ":" + expiryKey;

        try {
            String json = redisTemplate.opsForValue().get(staleKey);
            if (json != null && !json.isEmpty()) {
                Map<String, Object> map = objectMapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                if (map != null) {
                    map.put("isStale", true);
                }
                return map;
            }
        } catch (Exception e) {
            log.warn("getStaleOptionChain", "Error reading stale option chain cache: " + e.getMessage());
        }
        return null;
    }

    /**
     * Acquire a distributed lock for option chain calculation/fetching (Cache Stampede / Thundering Herd shield).
     * Returns true if lock was acquired.
     */
    public boolean acquireOptionChainLock(String underlyingSymbol, String expiryDate, long lockSeconds) {
        String cleanSymbol = normalizeSymbol(underlyingSymbol);
        String expiryKey = (expiryDate != null && !expiryDate.isEmpty()) ? expiryDate : "DEFAULT";
        String lockKey = "lock:optionchain:" + cleanSymbol + ":" + expiryKey;

        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(lockKey, "LOCKED", lockSeconds, TimeUnit.SECONDS);
            return Boolean.TRUE.equals(acquired);
        } catch (Exception e) {
            log.warn("acquireOptionChainLock", "Redis lock error: " + e.getMessage());
            return true; // fail open if redis lock fails
        }
    }

    /**
     * Release distributed lock for option chain.
     */
    public void releaseOptionChainLock(String underlyingSymbol, String expiryDate) {
        String cleanSymbol = normalizeSymbol(underlyingSymbol);
        String expiryKey = (expiryDate != null && !expiryDate.isEmpty()) ? expiryDate : "DEFAULT";
        String lockKey = "lock:optionchain:" + cleanSymbol + ":" + expiryKey;

        try {
            redisTemplate.delete(lockKey);
        } catch (Exception e) {
            log.warn("releaseOptionChainLock", "Failed to release lock: " + e.getMessage());
        }
    }

    /**
     * Retrieve cached timeframe base prices (e.g. 1W, 1M, 1Y) for indices from Redis.
     */
    public Map<String, Double> getIndexBasePrices(String timeframe, Set<String> symbols) {
        if (symbols == null || symbols.isEmpty() || timeframe == null) {
            return Collections.emptyMap();
        }
        Map<String, Double> result = new HashMap<>();
        try {
            LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
            List<String> symbolList = new ArrayList<>(symbols);
            List<String> keys = symbolList.stream()
                    .map(s -> "index:base-price:" + timeframe + ":" + today + ":" + normalizeSymbol(s))
                    .collect(Collectors.toList());
            List<String> values = redisTemplate.opsForValue().multiGet(keys);
            if (values != null) {
                for (int i = 0; i < symbolList.size(); i++) {
                    String val = values.get(i);
                    if (val != null) {
                        try {
                            double price = Double.parseDouble(val);
                            if (Double.isFinite(price) && price > 0.0) {
                                result.put(symbolList.get(i), price);
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("getIndexBasePrices", "Failed to retrieve index base prices from Redis: " + ex.getMessage());
        }
        return result;
    }

    /**
     * Cache computed timeframe base prices in Redis with a 24-hour TTL.
     */
    public void cacheIndexBasePrices(String timeframe, Map<String, Double> basePrices) {
        if (basePrices == null || basePrices.isEmpty() || timeframe == null) {
            return;
        }
        try {
            LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
            Map<String, String> writes = new HashMap<>();
            for (Map.Entry<String, Double> entry : basePrices.entrySet()) {
                if (entry.getValue() != null && entry.getValue() > 0.0) {
                    String key = "index:base-price:" + timeframe + ":" + today + ":" + normalizeSymbol(entry.getKey());
                    writes.put(key, String.valueOf(entry.getValue()));
                }
            }
            if (!writes.isEmpty()) {
                redisTemplate.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
                    for (Map.Entry<String, String> e : writes.entrySet()) {
                        byte[] keyBytes = redisTemplate.getStringSerializer().serialize(e.getKey());
                        byte[] valBytes = redisTemplate.getStringSerializer().serialize(e.getValue());
                        connection.setEx(keyBytes, 24 * 3600, valBytes);
                    }
                    return null;
                });
            }
        } catch (Exception ex) {
            log.warn("cacheIndexBasePrices", "Failed to cache index base prices in Redis: " + ex.getMessage());
        }
    }
}
