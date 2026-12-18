package com.am.marketdata.service;

import com.am.common.investment.model.equity.EquityPrice;
import com.am.common.investment.model.equity.Instrument;
import com.am.common.investment.model.historical.HistoricalData;
import com.am.common.investment.model.historical.OHLCVTPoint;
import com.am.common.investment.service.StockIndicesMarketDataService;
import com.am.common.investment.service.instrument.InstrumentService;
import com.am.marketdata.common.model.OHLCQuote;
import com.am.marketdata.common.model.InstrumentIdentity;
import com.am.marketdata.common.model.TimeFrame;
import com.am.marketdata.mapper.InstrumentMapper;
import com.am.marketdata.mapper.MarketDataGenericMapper;
import com.am.observability.flow.FlowLogger;
import com.am.observability.flow.FlowSpan;
import com.am.marketdata.service.util.DataSourceType;
import com.am.marketdata.service.util.DataRetrievalStrategyUtil;
import com.am.marketdata.service.util.HistoricalDataRetriever;
import com.am.marketdata.service.util.MarketDataRetrievalUtil;
import com.am.marketdata.service.util.OHLCDataRetriever;
import com.marketdata.common.MarketDataProvider;
import com.am.marketdata.provider.common.MarketDataProviderFactory;
import com.zerodhatech.models.LTPQuote;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Implementation of MarketDataService
 * Handles all market data processing logic including fetching, validation, and
 * processing
 */
@Slf4j
@Service
public class MarketDataService {

    private final MarketDataProviderFactory providerFactory;
    private final InstrumentService instrumentService;
    private final MeterRegistry meterRegistry;
    private final InstrumentMapper instrumentMapper;
    private final MarketDataGenericMapper genericMapper;
    private final MarketDataPersistenceService persistenceService;
    private final MarketDataRetrievalUtil marketDataRetrievalUtil;
    private final com.am.marketdata.service.kafka.producer.MarketDataProducer producer;

    @Value("${market.data.max.retries:3}")
    private int maxRetries;

    @Value("${market.data.retry.delay.ms:1000}")
    private int retryDelayMs;

    @Value("${market-data.provider:upstox}")
    private String defaultProvider;

    private final FlowLogger flowLogger;
    private final StockIndicesMarketDataService stockIndicesService;
    private final IndexSymbolRegistry indexSymbolRegistry;
    private final MarketHoursService marketHoursService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private StockDepthCheckpointService stockDepthCheckpointService;
    private final MarketDataCacheService cacheService;

    @Autowired
    public MarketDataService(MarketDataProviderFactory providerFactory, InstrumentService instrumentService,
            MeterRegistry meterRegistry, InstrumentMapper instrumentMapper,
            MarketDataGenericMapper genericMapper, MarketDataPersistenceService persistenceService,
            MarketDataRetrievalUtil marketDataRetrievalUtil,
            java.util.Optional<com.am.marketdata.service.kafka.producer.MarketDataProducer> producer,
            StockIndicesMarketDataService stockIndicesService,
            java.util.Optional<FlowLogger> flowLogger,
            java.util.Optional<MarketHoursService> marketHoursService,
            @org.springframework.beans.factory.annotation.Qualifier("serviceModuleMarketDataCacheService") MarketDataCacheService cacheService,
            IndexSymbolRegistry indexSymbolRegistry) {
        this.providerFactory = providerFactory;
        this.instrumentService = instrumentService;
        this.meterRegistry = meterRegistry;
        this.instrumentMapper = instrumentMapper;
        this.genericMapper = genericMapper;
        this.persistenceService = persistenceService;
        this.marketDataRetrievalUtil = marketDataRetrievalUtil;
        this.producer = producer != null ? producer.orElse(null) : null;
        this.stockIndicesService = stockIndicesService;
        this.indexSymbolRegistry = indexSymbolRegistry;
        this.flowLogger = flowLogger != null ? flowLogger.orElse(null) : null;
        this.marketHoursService = marketHoursService != null ? marketHoursService.orElse(null) : null;
        this.cacheService = cacheService;
    }

    public MarketDataService(MarketDataProviderFactory providerFactory, InstrumentService instrumentService,
            MeterRegistry meterRegistry, InstrumentMapper instrumentMapper,
            MarketDataGenericMapper genericMapper, MarketDataPersistenceService persistenceService,
            MarketDataRetrievalUtil marketDataRetrievalUtil,
            java.util.Optional<com.am.marketdata.service.kafka.producer.MarketDataProducer> producer,
            StockIndicesMarketDataService stockIndicesService,
            FlowLogger flowLogger,
            java.util.Optional<MarketHoursService> marketHoursService,
            MarketDataCacheService cacheService) {
        this(providerFactory, instrumentService, meterRegistry, instrumentMapper, genericMapper,
             persistenceService, marketDataRetrievalUtil, producer, stockIndicesService,
             java.util.Optional.ofNullable(flowLogger), marketHoursService, cacheService, null);
    }

    /** Compatibility constructor retained for focused unit tests and non-Spring callers. */
    public MarketDataService(MarketDataProviderFactory providerFactory, InstrumentService instrumentService,
            MeterRegistry meterRegistry, InstrumentMapper instrumentMapper,
            MarketDataGenericMapper genericMapper, MarketDataPersistenceService persistenceService,
            MarketDataRetrievalUtil marketDataRetrievalUtil,
            java.util.Optional<com.am.marketdata.service.kafka.producer.MarketDataProducer> producer,
            StockIndicesMarketDataService stockIndicesService,
            java.util.Optional<FlowLogger> flowLogger,
            java.util.Optional<MarketHoursService> marketHoursService,
            @org.springframework.beans.factory.annotation.Qualifier("serviceModuleMarketDataCacheService") MarketDataCacheService cacheService) {
        this(providerFactory, instrumentService, meterRegistry, instrumentMapper, genericMapper,
                persistenceService, marketDataRetrievalUtil, producer, stockIndicesService,
                flowLogger, marketHoursService, cacheService, null);
    }

    private String resolveProviderName(String providerName) {
        if (providerName == null || providerName.trim().isEmpty()) {
            providerName = cacheService.getActiveProvider();
        }
        if (providerName == null) {
            providerName = defaultProvider;
        }
        return providerName;
    }

    /**
     * Resolves plain symbols against the same index metadata used by the API
     * symbol resolver. This keeps analysis endpoints from silently treating an
     * index name such as NIFTY 50 as an equity symbol.
     */
    public boolean isIndexSymbol(String symbol) {
        if (symbol == null || symbol.trim().isEmpty()) {
            return false;
        }

        String normalized = symbol.trim().toUpperCase(java.util.Locale.ROOT);
        for (String prefix : java.util.List.of("GLOBAL_INDEX|", "GLOBAL_INDEX:", "NSE_INDEX|",
                "NSE_INDEX:", "BSE_INDEX|", "BSE_INDEX:")) {
            if (normalized.startsWith(prefix)) {
                return true;
            }
        }

        String lookup = normalized;
        for (String prefix : java.util.List.of("NSE:", "BSE:", "NSE_EQ:", "BSE_EQ:")) {
            if (lookup.startsWith(prefix)) {
                lookup = lookup.substring(prefix.length()).trim();
                break;
            }
        }

        final String indexLookup = lookup;
        try {
            if (indexSymbolRegistry != null
                    && !indexSymbolRegistry.resolveKnownIndexNames(Collections.singleton(indexLookup)).isEmpty()) {
                return true;
            }
            List<com.am.common.investment.model.stockindice.StockIndicesMarketData> matches =
                    stockIndicesService.findByIndexSymbols(Collections.singleton(indexLookup));
            return matches != null && matches.stream()
                    .anyMatch(index -> index != null && index.getIndexSymbol() != null
                            && indexLookup.equalsIgnoreCase(index.getIndexSymbol().trim()));
        } catch (Exception e) {
            // Metadata outages must not fail the endpoint. The retriever will
            // preserve its historical fallback behavior in this case.
            log.warn("Unable to classify historical symbol {} as an index: {}", symbol, e.getMessage());
            return false;
        }
    }

    public Map<String, String> getLoginUrl(String providerName) {
        Timer.Sample timer = Timer.start(meterRegistry);
        try {
            providerName = resolveProviderName(providerName);
            MarketDataProvider provider = providerFactory.getProvider(providerName);
            String loginUrl = provider.getLoginUrl();

            Map<String, String> response = new HashMap<>();
            response.put("loginUrl", loginUrl);
            response.put("provider", provider.getProviderName());

            return response;
        } catch (Exception e) {
            log.error("Error getting login URL: {}", e.getMessage(), e);
            meterRegistry.counter("market.data.failure.count", "operation", "getLoginUrl").increment();
            throw new RuntimeException("Failed to get login URL", e);
        } finally {
            timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "getLoginUrl"));
        }
    }

    public Object generateSession(String requestToken) {
        Timer.Sample timer = Timer.start(meterRegistry);
        try {
            if (requestToken == null || requestToken.trim().isEmpty()) {
                throw new IllegalArgumentException("Request token cannot be null or empty");
            }
            String providerName = cacheService.getActiveProvider();
            providerName = resolveProviderName(providerName);
            String finalProviderName = providerName;
            finalProviderName = "upstox"; // For lambda

            MarketDataProvider provider = providerFactory.getProvider(finalProviderName);
            Object session = marketDataRetrievalUtil.retryOnFailure(() -> provider.generateSession(requestToken),
                    "generateSession");

            // Set active provider
            cacheService.setActiveProvider(finalProviderName);

            return session;
        } catch (Exception e) {
            log.error("Error generating session: {}", e.getMessage(), e);
            meterRegistry.counter("market.data.failure.count", "operation", "generateSession").increment();
            throw new RuntimeException("Failed to generate session", e);
        } finally {
            timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "generateSession"));
        }
    }

    public Map<String, Object> getQuotes(String[] symbols, String providerName) {
        if (symbols == null || symbols.length == 0) {
            return Collections.emptyMap();
        }
        Timer.Sample timer = Timer.start(meterRegistry);
        try {
            providerName = resolveProviderName(providerName);
            // validateSymbols(symbols);

            MarketDataProvider provider = providerFactory.getProvider(providerName);
            // Must use final variable in lambda
            final MarketDataProvider finalProvider = provider;
            return retryOnFailure(() -> finalProvider.getQuotes(symbols), "getQuotes");
        } catch (Exception e) {
            log.error("Error getting quotes: {}", e.getMessage(), e);
            meterRegistry.counter("market.data.failure.count", "operation", "getQuotes").increment();
            throw new RuntimeException("Failed to get quotes", e);
        } finally {
            timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "getQuotes"));
        }
    }

    public Map<String, OHLCQuote> getOHLC(List<String> tradingSymbols, TimeFrame timeFrame, boolean forceRefresh,
            String providerName) {
        return getOHLC(tradingSymbols, timeFrame, forceRefresh, providerName, true);
    }

    /**
     * Read OHLC data with an optional provider fallback. Internal analytics can
     * use cache/database-only reads when a historical miss must not create a
     * slow provider request for every constituent.
     */
    public Map<String, OHLCQuote> getOHLC(List<String> tradingSymbols, TimeFrame timeFrame, boolean forceRefresh,
            String providerName, boolean allowProviderFallback) {
        if (tradingSymbols == null || tradingSymbols.isEmpty()) {
            return Collections.emptyMap();
        }
        String tfValue = timeFrame != null ? timeFrame.getApiValue() : "default";
        Timer.Sample timer = Timer.start(meterRegistry);
        
        try (FlowSpan span = flowLogger != null ? flowLogger.start("service.market.ohlc", 
                "symbolsCount", tradingSymbols.size(), "timeFrame", tfValue, "forceRefresh", forceRefresh) : null) {
            try {
                providerName = resolveProviderName(providerName);

                OHLCDataRetriever retriever = createOHLCDataRetriever(providerName, forceRefresh, allowProviderFallback);
                Map<String, OHLCQuote> result = retriever.retrieveData(tradingSymbols, timeFrame, forceRefresh);

                if (result != null && !result.isEmpty()) {
                    // BIDIRECTIONAL CACHE HEALING & BROKER PRIORITY:
                    // If quotes were fetched directly from the broker provider with forceRefresh=true,
                    // the broker quote is authoritative. We immediately update Redis (cacheLatestPrices)
                    // so Redis is healed with the fresh prices instead of being clobbered by stale snapshots.
                    if (forceRefresh) {
                        cacheService.cacheLatestPrices(result);
                    } else {
                        cacheService.overlayLatestPrices(result, timeFrame != TimeFrame.FIVE_MINUTE);
                        cacheService.cacheLatestPrices(result);
                    }
                    applyOfficialDailyCloseWhenMarketClosed(result);
                }

                meterRegistry.counter("market.data.success.count", "operation", "getOHLC", "timeFrame", tfValue).increment();
                if (flowLogger != null && span != null) {
                    flowLogger.complete(span, "provider", providerName, "resultCount", result != null ? result.size() : 0);
                }
                return result;
            } catch (Exception e) {
                log.error("Error getting OHLC data for symbolsCount={} timeFrame={}", tradingSymbols.size(), tfValue, e);
                meterRegistry.counter("market.data.failure.count", "operation", "getOHLC", "timeFrame", tfValue).increment();
                if (flowLogger != null && span != null) {
                    flowLogger.fail(span, e);
                }
                throw new RuntimeException("Failed to get OHLC data for timeFrame " + tfValue, e);
            } finally {
                timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "getOHLC", "timeFrame", tfValue));
            }
        }
    }

    private OHLCDataRetriever createOHLCDataRetriever(String providerName, boolean forceRefresh,
            boolean allowProviderFallback) {
        List<DataSourceType> retrievalOrder = allowProviderFallback
                ? DataRetrievalStrategyUtil.getRetrievalOrder(forceRefresh)
                : Arrays.asList(DataSourceType.CACHE, DataSourceType.DATABASE);
        return OHLCDataRetriever.builder()
                .persistenceService(persistenceService)
                .providerFactory(providerFactory)
                .retrievalOrder(retrievalOrder)
                .cacheResults(true)
                .targetProviderName(providerName)
                .producer(producer)
                .build();
    }

    /**
     * Preserves a valid provider quote after the market closes.
     *
     * <p>{@code previousClose} belongs to the prior session and is only the
     * baseline for calculating today's change. It must never replace today's
     * {@code lastPrice} or OHLC close. Doing that made every after-hours quote
     * look unchanged and displayed yesterday's price as today's close.</p>
     *
     * <p>A future verified session-close snapshot may be applied by the
     * ingestion path once it carries the same trade date and identity. This
     * request path deliberately keeps the positive quote it already has rather
     * than issuing background history calls or guessing a close.</p>
     */
    private void applyOfficialDailyCloseWhenMarketClosed(Map<String, OHLCQuote> quotes) {
        if (quotes == null || quotes.isEmpty()) {
            return;
        }
        if (marketHoursService == null) {
            return;
        }
        try {
            if (marketHoursService.isMarketOpen()) {
                return;
            }
        } catch (Exception e) {
            // Keep the provider quote when calendar data is unavailable. It
            // is safer than replacing it with a prior-session value.
            log.warn("Could not resolve market hours; preserving provider OHLC quote: {}", e.getMessage());
            return;
        }

        long preservedQuotes = quotes.values().stream()
                .filter(quote -> quote != null && quote.getLastPrice() > 0.0)
                .count();
        long missingQuotes = quotes.size() - preservedQuotes;

        log.info("Closed-market OHLC kept {} current quote(s); {} quote(s) still need ingestion recovery. "
                        + "Previous close remains a comparison base.",
                preservedQuotes, missingQuotes);
    }

    public HistoricalData getHistoricalData(String symbol, Date fromDate, Date toDate, TimeFrame interval,
            boolean continuous, Map<String, Object> additionalParams, String providerName) {
        return getHistoricalData(symbol, fromDate, toDate, interval, continuous, additionalParams, providerName,
                false);
    }

    /**
     * Retrieves historical data while preserving the semantic type of the symbol.
     *
     * <p>Indexes and equities are persisted in different Influx measurements. A
     * caller that knows the request represents an index must pass {@code true};
     * otherwise the retriever defaults to the equity measurement.</p>
     */
    public HistoricalData getHistoricalData(String symbol, Date fromDate, Date toDate, TimeFrame interval,
            boolean continuous, Map<String, Object> additionalParams, String providerName,
            boolean isIndexSymbol) {
        return getHistoricalData(symbol, fromDate, toDate, interval, continuous, additionalParams, providerName,
                isIndexSymbol, 0);
    }

    public HistoricalData getHistoricalData(String symbol, Date fromDate, Date toDate, TimeFrame interval,
            boolean continuous, Map<String, Object> additionalParams, String providerName,
            boolean isIndexSymbol, long databaseBudgetMs) {
        Timer.Sample timer = Timer.start(meterRegistry);
        log.info(
                "[INTERVAL_TRACE] MarketDataService.getHistoricalData: Fetching historical data for symbol: {}, interval: {} (enum: {}, apiValue: {}), from: {}, to: {}, continuous: {}, isIndexSymbol: {}",
                symbol, interval, interval != null ? interval.name() : "null",
                interval != null ? interval.getApiValue() : "null", fromDate, toDate, continuous, isIndexSymbol);

        try {
            providerName = resolveProviderName(providerName);

            log.info(
                    "[INTERVAL_TRACE] MarketDataService.getHistoricalData → HistoricalDataRetriever: Building retriever with interval: {} (apiValue: {})",
                    interval, interval != null ? interval.getApiValue() : "null");

            HistoricalDataRetriever retriever = HistoricalDataRetriever.builder()
                    .persistenceService(persistenceService)
                    .providerFactory(providerFactory)
                    .retrievalOrder(
                            Arrays.asList(DataSourceType.CACHE, DataSourceType.DATABASE, DataSourceType.PROVIDER))
                    .cacheResults(true)
                    .fromDate(fromDate)
                    .toDate(toDate)
                    .interval(interval)
                    .continuous(continuous)
                    .additionalParams(additionalParams)
                    .targetProviderName(providerName)
                    .isIndexSymbol(isIndexSymbol)
                    .producer(producer)
                    .databaseBudgetMs(databaseBudgetMs)
                    .build();

            log.info(
                    "[INTERVAL_TRACE] MarketDataService.getHistoricalData → HistoricalDataRetriever.retrieveData: Calling with interval: {}",
                    interval);

            Map<String, HistoricalData> result = retriever.retrieveData(
                    Collections.singletonList(symbol),
                    interval,
                    false);

            HistoricalData historicalData = result.get(symbol);
            log.info(
                    "[INTERVAL_TRACE] MarketDataService.getHistoricalData: Retrieved {} data points for symbol: {}, interval: {}",
                    historicalData != null && historicalData.getDataPoints() != null
                            ? historicalData.getDataPoints().size()
                            : 0,
                    symbol, interval != null ? interval.getApiValue() : "null");

            return historicalData;
        } catch (Exception e) {
            log.error("[INTERVAL_TRACE] Error getting historical data for interval {}: {}",
                    interval != null ? interval.getApiValue() : "null", e.getMessage(), e);
            meterRegistry.counter("market.data.failure.count", "operation", "getHistoricalData").increment();
            throw new RuntimeException("Failed to get historical data", e);
        } finally {
            timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "getHistoricalData"));
        }
    }

    /**
     * Batch retrieval of historical data for multiple symbols
     * 
     * @param symbols          List of symbols to retrieve
     * @param fromDate         Start date
     * @param toDate           End date
     * @param interval         Time interval
     * @param continuous       Whether to use continuous data
     * @param additionalParams Additional parameters
     * @param providerName     Provider name
     * @param isIndexSymbol    Whether the symbols are index symbols (for index
     *                         cache checking)
     * @param forceRefresh     Whether to force refresh from provider, skipping
     *                         cache/database
     * @return Map of symbol to HistoricalData
     */
    public Map<String, HistoricalData> getHistoricalDataBatch(List<String> symbols, Date fromDate, Date toDate,
            TimeFrame interval, boolean continuous, Map<String, Object> additionalParams, String providerName,
            boolean isIndexSymbol, boolean forceRefresh) {
        return getHistoricalDataBatch(symbols, fromDate, toDate, interval, continuous, additionalParams,
                providerName, isIndexSymbol, forceRefresh, true);
    }

    public Map<String, HistoricalData> getHistoricalDataBatch(List<String> symbols, Date fromDate, Date toDate,
            TimeFrame interval, boolean continuous, Map<String, Object> additionalParams, String providerName,
            boolean isIndexSymbol, boolean forceRefresh, boolean allowProviderFallback) {
        return getHistoricalDataBatch(symbols, fromDate, toDate, interval, continuous, additionalParams,
                providerName, isIndexSymbol, forceRefresh, allowProviderFallback, true);
    }

    /**
     * Internal retrieval policy overload. Existing callers retain the standard
     * cache/database/provider flow; chart reads can opt out of both cache and
     * provider tiers while leaving persistence writes untouched.
     */
    public Map<String, HistoricalData> getHistoricalDataBatch(List<String> symbols, Date fromDate, Date toDate,
            TimeFrame interval, boolean continuous, Map<String, Object> additionalParams, String providerName,
            boolean isIndexSymbol, boolean forceRefresh, boolean allowProviderFallback, boolean allowCache) {
        if (symbols == null || symbols.isEmpty()) {
            return Collections.emptyMap();
        }
        Timer.Sample timer = Timer.start(meterRegistry);
        String tfValue = interval != null ? interval.getApiValue() : "null";
        
        try (FlowSpan span = flowLogger != null ? flowLogger.start("service.market.historical.batch", 
                "symbolsCount", symbols.size(), "interval", tfValue, "forceRefresh", forceRefresh) : null) {
            try {
                providerName = resolveProviderName(providerName);

                List<DataSourceType> retrievalOrder;
                if (forceRefresh && allowProviderFallback) {
                    retrievalOrder = DataRetrievalStrategyUtil.getRetrievalOrder(true);
                } else {
                    retrievalOrder = new ArrayList<>();
                    if (allowCache) {
                        retrievalOrder.add(DataSourceType.CACHE);
                    }
                    retrievalOrder.add(DataSourceType.DATABASE);
                    if (allowProviderFallback) {
                        retrievalOrder.add(DataSourceType.PROVIDER);
                    }
                }
                HistoricalDataRetriever retriever = HistoricalDataRetriever.builder()
                        .persistenceService(persistenceService)
                        .providerFactory(providerFactory)
                        .retrievalOrder(retrievalOrder)
                        .cacheResults(allowCache)
                        .fromDate(fromDate)
                        .toDate(toDate)
                        .interval(interval)
                        .continuous(continuous)
                        .additionalParams(additionalParams)
                        .targetProviderName(providerName)
                        .isIndexSymbol(isIndexSymbol)
                        .producer(producer)
                        .build();

                Map<String, HistoricalData> result = retriever.retrieveData(symbols, interval, forceRefresh);

                int totalDataPoints = result.values().stream()
                        .filter(hd -> hd != null && hd.getDataPoints() != null)
                        .mapToInt(hd -> hd.getDataPoints().size())
                        .sum();

                meterRegistry.counter("market.data.success.count", "operation", "getHistoricalDataBatch", "timeFrame", tfValue).increment();
                if (flowLogger != null && span != null) {
                    flowLogger.complete(span, "provider", providerName, "resultCount", result.size(), "totalPoints", totalDataPoints);
                }
                return result;
            } catch (Exception e) {
                log.error("Error getting batch historical data for symbolsCount={} interval={}", symbols.size(), tfValue, e);
                meterRegistry.counter("market.data.failure.count", "operation", "getHistoricalDataBatch").increment();
                if (flowLogger != null && span != null) {
                    flowLogger.fail(span, e);
                }
                throw new RuntimeException("Failed to get batch historical data", e);
            } finally {
                timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "getHistoricalDataBatch",
                        "timeFrame", tfValue));
            }
        }
    }

    public MarketDataCacheService getCacheService() {
        return cacheService;
    }

    public Double getPreviousClose(String symbol) {
        return cacheService != null ? cacheService.getPreviousClose(symbol) : null;
    }

    public Map<String, Double> getPreviousCloses(List<String> symbols) {
        return cacheService != null ? cacheService.getPreviousCloses(symbols) : Map.of();
    }

    public List<Instrument> getAllSymbols(String providerName) {
        Timer.Sample timer = Timer.start(meterRegistry);
        try {
            providerName = resolveProviderName(providerName);
            log.info("Fetching instruments from provider: {}", providerName);

            MarketDataProvider provider = providerFactory.getProvider(providerName);
            final MarketDataProvider finalProvider = provider;
            List<com.zerodhatech.models.Instrument> instruments = retryOnFailure(
                    () -> finalProvider.getAllInstruments(),
                    "getAllInstruments");

            List<com.zerodhatech.models.Instrument> zerodhaInstruments = instruments.stream()
                    .filter(obj -> obj instanceof com.zerodhatech.models.Instrument)
                    .map(obj -> (com.zerodhatech.models.Instrument) obj)
                    .collect(Collectors.toList());

            if (zerodhaInstruments != null && !zerodhaInstruments.isEmpty()) {
                log.info("Fetched {} symbols from provider, converting to common model", zerodhaInstruments.size());

                List<Instrument> commonInstruments = instrumentMapper.toCommonInstruments(zerodhaInstruments);

                log.info("Converted {} instruments, saving to database", commonInstruments.size());

                instrumentService.saveAll(commonInstruments);

                log.info("Successfully saved {} instruments to database", commonInstruments.size());

                return commonInstruments;
            } else {
                log.warn("No instruments returned from provider");
                return new ArrayList<>();
            }
        } catch (Exception e) {
            log.error("Error fetching all symbols: {}", e.getMessage(), e);
            meterRegistry.counter("market.data.failure.count", "operation", "getAllSymbols").increment();
            throw new RuntimeException("Failed to get all instruments", e);
        } finally {
            timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "getAllSymbols"));
        }
    }

    public List<Instrument> getSymbolPagination(int page, int size, String symbol, String type, String exchange,
            String providerName) {
        Timer.Sample timer = Timer.start(meterRegistry);
        try {
            providerName = resolveProviderName(providerName);
            // Get all instruments first
            List<Instrument> allInstruments = getAllSymbols(providerName);

            // Apply filters if provided
            List<Instrument> filteredInstruments = allInstruments.stream()
                    .filter(instrument -> symbol == null || symbol.isEmpty() ||
                            instrument.getTradingSymbol().toLowerCase().contains(symbol.toLowerCase()))
                    .filter(instrument -> type == null || type.isEmpty() ||
                            (instrument.getInstrumentType() != null &&
                                    instrument.getInstrumentType().toString().equalsIgnoreCase(type)))
                    .filter(instrument -> exchange == null || exchange.isEmpty() ||
                            (instrument.getSegment() != null &&
                                    instrument.getSegment().toString().equalsIgnoreCase(exchange)))
                    .collect(Collectors.toList());

            // Apply pagination
            int fromIndex = page * size;
            int toIndex = Math.min(fromIndex + size, filteredInstruments.size());

            // Check if fromIndex is valid
            if (fromIndex >= filteredInstruments.size()) {
                return new ArrayList<>();
            }

            log.info("Returning page {} of size {} (filtered from {} instruments)",
                    page, size, filteredInstruments.size());

            return filteredInstruments.subList(fromIndex, toIndex);
        } catch (Exception e) {
            log.error("Error fetching paginated symbols: {}", e.getMessage(), e);
            meterRegistry.counter("market.data.failure.count", "operation", "getSymbolPagination").increment();
            throw new RuntimeException("Failed to get paginated instruments", e);
        } finally {
            timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "getSymbolPagination"));
        }
    }

    public List<Object> getSymbolsForExchange(String exchange, String providerName) {
        Timer.Sample timer = Timer.start(meterRegistry);
        try {
            if (exchange == null || exchange.trim().isEmpty()) {
                throw new IllegalArgumentException("Exchange cannot be null or empty");
            }

            providerName = resolveProviderName(providerName);
            MarketDataProvider provider = providerFactory.getProvider(providerName);
            final MarketDataProvider finalProvider = provider;
            return retryOnFailure(() -> finalProvider.getSymbolsForExchange(exchange), "getSymbolsForExchange");
        } catch (Exception e) {
            log.error("Error getting symbols for exchange {}: {}", exchange, e.getMessage(), e);
            meterRegistry.counter("market.data.failure.count", "operation", "getSymbolsForExchange").increment();
            throw new RuntimeException("Failed to get symbols for exchange", e);
        } finally {
            timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "getSymbolsForExchange"));
        }
    }

    public Map<String, Object> logout(String providerName) {
        Timer.Sample timer = Timer.start(meterRegistry);
        try {
            providerName = resolveProviderName(providerName);
            MarketDataProvider provider = providerFactory.getProvider(providerName);
            final MarketDataProvider finalProvider = provider;
            boolean success = retryOnFailure(() -> finalProvider.logout(), "logout");

            Map<String, Object> response = new HashMap<>();
            response.put("success", success);
            response.put("provider", provider.getProviderName());

            return response;
        } catch (Exception e) {
            log.error("Error logging out: {}", e.getMessage(), e);
            meterRegistry.counter("market.data.failure.count", "operation", "logout").increment();
            throw new RuntimeException("Failed to logout", e);
        } finally {
            timer.stop(meterRegistry.timer("market.data.operation.time", "operation", "logout"));
        }
    }

    /**
     * Execute a supplier with retry logic
     * 
     * @param supplier      The supplier to execute
     * @param operationName The name of the operation (for logging)
     * @param <T>           The return type
     * @return The result of the supplier
     */
    private <T> T retryOnFailure(Supplier<T> supplier, String operationName) {
        try {
            // Convert Supplier to Callable for compatibility with MarketDataRetrievalUtil
            return marketDataRetrievalUtil.retryOnFailure(() -> supplier.get(), operationName);
        } catch (Exception e) {
            log.error("Error in operation {}: {}", operationName, e.getMessage(), e);
            throw new RuntimeException("Failed to execute operation: " + operationName, e);
        }
    }

    /**
     * Fetch live prices directly from the provider using instrument IDs
     * 
     * @param instrumentIds List of instrument IDs
     * @return List of equity prices
     */
    private List<EquityPrice> fetchLivePricesFromProvider(List<String> tradingSymbols, String providerName) {
        providerName = resolveProviderName(providerName);
        log.info("[DATA_SOURCE] Fetching live prices directly from PROVIDER: {} with {} instrument IDs", providerName,
                tradingSymbols.size());

        if (tradingSymbols == null || tradingSymbols.isEmpty()) {
            log.warn("No valid instrument IDs provided");
            return Collections.emptyList();
        }

        log.info("Fetching live prices for {} instruments", tradingSymbols.size());

        String[] symbols = tradingSymbols.stream()
                .map(id -> {
                    String str = id.toString();
                    return (str.startsWith("NSE:") || str.startsWith("BSE:") || str.contains("|")) ? str : "NSE:" + str;
                })
                .toArray(String[]::new);

        // Get OHLC data from provider with retry mechanism
        Map<String, LTPQuote> ltpData;
        try {
            MarketDataProvider provider = providerFactory.getProvider(providerName);
            final MarketDataProvider finalProvider = provider;
            ltpData = retryOnFailure(() -> finalProvider.getLTP(symbols), "getLTP");
        } catch (Exception e) {
            log.error("Error fetching OHLC data from provider: {}", e.getMessage(), e);
            return Collections.emptyList();
        }

        if (ltpData == null || ltpData.isEmpty()) {
            log.warn("Provider returned empty OHLC data");
            return Collections.emptyList();
        }

        // Map OHLC data to equity prices using the mapper
        // Map OHLC data to equity prices using the mapper
        List<EquityPrice> prices = genericMapper.mapLTPquoteToEquityPrices(ltpData);
        log.info("[DATA_SOURCE] Successfully mapped {} OHLC quotes to {} equity prices from PROVIDER",
                ltpData != null ? ltpData.size() : 0, prices.size());

        return prices;
    }

    public List<EquityPrice> getLivePrices(List<String> tradingSymbols, String providerName, boolean forceRefresh) {
        Timer.Sample timer = Timer.start(meterRegistry);
        try {
            log.info("Fetching live prices for {} instruments, forceRefresh: {}",
                    tradingSymbols != null ? tradingSymbols.size() : "all", forceRefresh);

            if (tradingSymbols == null || tradingSymbols.isEmpty()) {
                log.warn("No trading symbols provided");
                return Collections.emptyList();
            }

            Set<String> remainingSymbols = new HashSet<>(tradingSymbols);
            List<EquityPrice> result = new ArrayList<>();
            Map<String, OHLCQuote> cachedData = null;
            int cachePriceCount = 0;
            boolean marketOpen = false;
            try {
                marketOpen = marketHoursService != null && marketHoursService.isMarketOpen();
            } catch (Exception calendarException) {
                log.warn("Could not resolve market hours for live prices; using provider recovery: {}",
                        calendarException.getMessage());
            }

            // During an active session, the Redis latest-tick snapshot is the
            // only cache source allowed to satisfy a live-price request. The
            // daily OHLC/Influx cache may contain yesterday's close and must not
            // be promoted to the current card value.
            if (!forceRefresh && marketOpen) {
                Map<String, OHLCQuote> latestData = cacheService.getLatestPrices(new HashSet<>(tradingSymbols));
                if (latestData != null && !latestData.isEmpty()) {
                    for (Map.Entry<String, OHLCQuote> entry : latestData.entrySet()) {
                        OHLCQuote quote = entry.getValue();
                        if (quote == null || quote.getLastPrice() <= 0.0) {
                            continue;
                        }
                        result.add(toEquityPrice(entry.getKey(), quote, tradingSymbols));
                    }
                    cachePriceCount = result.size();
                    removeCachedHitsFromRemaining(remainingSymbols, latestData.keySet());
                }
                log.info("[LIVE_CACHE] {} valid current-session prices; {} symbols require provider recovery",
                        result.size(), remainingSymbols.size());
            }

            // Step 1: Try to get data from cache first if not forced refresh
            if (!forceRefresh && !marketOpen) {
                log.info("[CACHE] Attempting to fetch live prices from cache for {} symbols", tradingSymbols.size());
                cachedData = persistenceService.getOHLCData(tradingSymbols, TimeFrame.DAY, false);
            } else {
                log.info("[CACHE] Skipping historical cache lookup because forceRefresh={} marketOpen={}",
                        forceRefresh, marketOpen);
            }

            if (cachedData != null && !cachedData.isEmpty()) {
                log.info("[CACHE] Found {} candidate live prices in cache", cachedData.size());
                Map<String, OHLCQuote> validCachedData = new HashMap<>();

                // Map OHLC cache → EquityPrice (lastPrice + ohlcv). Day change for
                // live-ltp uses ohlcv.close as previousClose baseline — do not call
                // setPreviousClose/setChange (not on all published EquityPrice jars).
                for (Map.Entry<String, OHLCQuote> entry : cachedData.entrySet()) {
                    String key = entry.getKey();
                    OHLCQuote quote = entry.getValue();
                    if (quote == null || quote.getLastPrice() <= 0.0) {
                        // A zero cache entry is an ingestion/cache failure, not a quote.
                        // Keep this symbol pending so the provider fallback can recover it.
                        log.warn("[CACHE] Rejecting unusable latest-price cache entry symbol={} lastPrice={}",
                                key, quote != null ? quote.getLastPrice() : null);
                        continue;
                    }
                    String[] exchangeAndSymbol = resolveExchangeAndSymbol(key, tradingSymbols);
                    String exchange = exchangeAndSymbol[0];
                    String symbol = exchangeAndSymbol[1];
                    Double last = quote.getLastPrice();
                    EquityPrice price = new EquityPrice();
                    price.setSymbol(symbol);
                    price.setExchange(exchange);
                    price.setLastPrice(last);
                    if (quote.getOhlc() != null) {
                        // Prefer true previousClose when Redis has it; else day close.
                        double closeForChange = quote.getPreviousClose() > 0
                                ? quote.getPreviousClose()
                                : quote.getOhlc().getClose();
                        price.setOhlcv(com.am.common.investment.model.historical.OHLCVTPoint.builder()
                                .open(quote.getOhlc().getOpen())
                                .high(quote.getOhlc().getHigh())
                                .low(quote.getOhlc().getLow())
                                .close(closeForChange)
                                .build());
                    }
                    result.add(price);
                    validCachedData.put(key, quote);
                }

                // FO/BSE-safe remaining removal (never substring-replace "NSE:" — corrupts NSE_FO:)
                // Only a positive LTP satisfies this request. Removing a zero cache entry
                // here previously prevented the provider recovery attempt.
                removeCachedHitsFromRemaining(remainingSymbols, validCachedData.keySet());
                cachePriceCount += validCachedData.size();

                log.info("[CACHE] {} valid prices; {} symbols require provider recovery",
                        validCachedData.size(), remainingSymbols.size());
            } else if (!marketOpen) {
                log.info("[CACHE] No live prices found in cache");
            }

            // Step 2: Fetch remaining symbols from provider
            if (!remainingSymbols.isEmpty()) {
                log.info("[PROVIDER] Fetching {} remaining symbols from provider", remainingSymbols.size());
                List<EquityPrice> providerPrices = fetchLivePricesFromProvider(
                        new ArrayList<>(remainingSymbols), providerName);
                result.addAll(providerPrices);
            }

            log.info("Successfully retrieved {} total live prices ({} from cache, {} from provider)",
                    result.size(),
                    cachePriceCount,
                    Math.max(0, result.size() - cachePriceCount));

            return result;
        } catch (Exception e) {
            log.error("Error fetching live prices: {}", e.getMessage(), e);
            meterRegistry.counter("market.data.failure.count", "operation", "getLivePrices").increment();
            throw new RuntimeException("Failed to get live prices", e);
        } finally {
            timer.stop(meterRegistry.timer("market.data.request.time", "operation", "getLivePrices"));
        }
    }

    private EquityPrice toEquityPrice(String key, OHLCQuote quote, List<String> requestedSymbols) {
        String[] exchangeAndSymbol = resolveExchangeAndSymbol(key, requestedSymbols);
        EquityPrice price = new EquityPrice();
        price.setSymbol(exchangeAndSymbol[1]);
        price.setExchange(exchangeAndSymbol[0]);
        price.setLastPrice(quote.getLastPrice());
        if (quote.getOhlc() != null) {
            double closeForChange = quote.getPreviousClose() > 0.0
                    ? quote.getPreviousClose()
                    : quote.getOhlc().getClose();
            price.setOhlcv(OHLCVTPoint.builder()
                    .open(quote.getOhlc().getOpen())
                    .high(quote.getOhlc().getHigh())
                    .low(quote.getOhlc().getLow())
                    .close(closeForChange)
                    .build());
        }
        return price;
    }

    /**
     * Fetch a provider quote batch when cache/database reads have already missed.
     * The ticker is retained as the response identity while its ISIN helps the
     * provider resolve the correct instrument without changing public endpoints.
     */
    public Map<String, OHLCQuote> getOHLCForIdentities(List<InstrumentIdentity> instruments,
            String providerName) {
        if (instruments == null || instruments.isEmpty()) {
            return Collections.emptyMap();
        }
        String resolvedProviderName = resolveProviderName(providerName);
        MarketDataProvider provider = providerFactory.getProvider(resolvedProviderName);
        Map<String, OHLCQuote> providerQuotes = provider.getOHLCForIdentities(instruments, TimeFrame.DAY);
        if (providerQuotes == null || providerQuotes.isEmpty()) {
            log.warn("No provider OHLC quotes returned for {} resolved member identities", instruments.size());
            return Collections.emptyMap();
        }

        Map<String, InstrumentIdentity> identitiesBySymbol = instruments.stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(InstrumentIdentity::symbol, identity -> identity, (first, ignored) -> first));
        Map<String, OHLCQuote> quotes = new LinkedHashMap<>();
        providerQuotes.forEach((symbol, quote) -> {
            String cleanSymbol = canonicalTradingSymbol(symbol);
            InstrumentIdentity identity = identitiesBySymbol.get(cleanSymbol);
            if (identity == null || quote == null || !Double.isFinite(quote.getLastPrice())
                    || quote.getLastPrice() <= 0.0) {
                log.warn("Skipping provider OHLC with invalid price or unrequested identity symbol={}", symbol);
                return;
            }
            quotes.put(identity.symbol(), quote);
        });
        log.info("Identity-aware provider batch returned {}/{} valid quotes",
                quotes.size(), instruments.size());
        return quotes;
    }

    private String canonicalTradingSymbol(String value) {
        String symbol = value == null ? "" : value.trim().toUpperCase(java.util.Locale.ROOT);
        while (symbol.contains(":")) {
            String prefix = symbol.substring(0, symbol.indexOf(':'));
            if (!Set.of("NSE", "BSE", "NSE_EQ", "BSE_EQ").contains(prefix)) {
                break;
            }
            symbol = symbol.substring(symbol.indexOf(':') + 1).trim();
        }
        return symbol;
    }

    /** Segment prefixes for equity, F&O, and other Indian venues (prefix-anchored only). */
    private static final Pattern SEGMENT_PREFIX = Pattern.compile(
            "(?i)^(NSE_EQ|NSE_FO|BSE_EQ|BSE_FO|NSE|BSE|NFO|BFO|CDS|MCX):(.+)$");

    /**
     * Resolve exchange/segment + trading symbol from a cache key.
     * Prefixed keys win; bare Redis keys (NSE equity convention) inherit exchange from the matching request.
     */
    private static String[] resolveExchangeAndSymbol(String key, List<String> tradingSymbols) {
        if (key == null) {
            return new String[] { "NSE", "" };
        }
        String trimmed = key.trim();
        Matcher keyed = SEGMENT_PREFIX.matcher(trimmed);
        if (keyed.matches()) {
            return new String[] { normalizeExchangeSegment(keyed.group(1)), keyed.group(2) };
        }

        if (tradingSymbols != null) {
            for (String req : tradingSymbols) {
                if (req == null || req.isBlank()) {
                    continue;
                }
                String rq = req.trim();
                Matcher reqMatch = SEGMENT_PREFIX.matcher(rq);
                if (reqMatch.matches()) {
                    if (reqMatch.group(2).equalsIgnoreCase(trimmed)) {
                        return new String[] { normalizeExchangeSegment(reqMatch.group(1)), trimmed };
                    }
                } else if (rq.equalsIgnoreCase(trimmed)) {
                    return new String[] { "NSE", trimmed };
                }
            }
        }
        // Unprefixed Redis key with no matching request → NSE equity (main cache convention).
        return new String[] { "NSE", trimmed };
    }

    private static String normalizeExchangeSegment(String segment) {
        if (segment == null || segment.isBlank()) {
            return "NSE";
        }
        String seg = segment.trim().toUpperCase();
        if ("NSE_EQ".equals(seg)) {
            return "NSE";
        }
        if ("BSE_EQ".equals(seg)) {
            return "BSE";
        }
        return seg;
    }

    /**
     * Remove cache hits from remaining request symbols without substring-replacing "NSE:"
     * (which corrupts NSE_FO:...). Bare cache keys clear NSE equity only; BSE/FO stay segment-scoped.
     */
    private static void removeCachedHitsFromRemaining(Set<String> remainingSymbols, Set<String> cacheKeys) {
        if (remainingSymbols == null || remainingSymbols.isEmpty() || cacheKeys == null || cacheKeys.isEmpty()) {
            return;
        }

        for (String cacheKey : cacheKeys) {
            if (cacheKey == null || cacheKey.isBlank()) {
                continue;
            }
            String ck = cacheKey.trim();
            Matcher cacheMatch = SEGMENT_PREFIX.matcher(ck);
            final boolean cachePrefixed = cacheMatch.matches();
            final String cacheSeg = cachePrefixed ? cacheMatch.group(1).toUpperCase() : null;
            final String cacheSym = cachePrefixed ? cacheMatch.group(2) : ck;
            final boolean cacheIsFo = cachePrefixed
                    && (cacheSeg.contains("_FO") || "NFO".equals(cacheSeg) || "BFO".equals(cacheSeg));
            final boolean cacheIsBseEquity = cachePrefixed
                    && ("BSE".equals(cacheSeg) || "BSE_EQ".equals(cacheSeg));
            final boolean cacheIsNseEquity = !cachePrefixed
                    || "NSE".equals(cacheSeg) || "NSE_EQ".equals(cacheSeg);

            Iterator<String> iter = remainingSymbols.iterator();
            while (iter.hasNext()) {
                String req = iter.next();
                if (req == null || req.isBlank()) {
                    continue;
                }
                String rq = req.trim();
                if (rq.equalsIgnoreCase(ck)) {
                    iter.remove();
                    continue;
                }

                Matcher reqMatch = SEGMENT_PREFIX.matcher(rq);
                if (cacheIsFo) {
                    if (reqMatch.matches()
                            && reqMatch.group(1).equalsIgnoreCase(cacheSeg)
                            && reqMatch.group(2).equalsIgnoreCase(cacheSym)) {
                        iter.remove();
                    }
                } else if (cacheIsBseEquity) {
                    if (reqMatch.matches()) {
                        String reqSeg = reqMatch.group(1).toUpperCase();
                        if (("BSE".equals(reqSeg) || "BSE_EQ".equals(reqSeg))
                                && reqMatch.group(2).equalsIgnoreCase(cacheSym)) {
                            iter.remove();
                        }
                    }
                } else if (cacheIsNseEquity) {
                    if (!reqMatch.matches() && rq.equalsIgnoreCase(cacheSym)) {
                        iter.remove();
                    } else if (reqMatch.matches()) {
                        String reqSeg = reqMatch.group(1).toUpperCase();
                        if (("NSE".equals(reqSeg) || "NSE_EQ".equals(reqSeg))
                                && reqMatch.group(2).equalsIgnoreCase(cacheSym)) {
                            iter.remove();
                        }
                    }
                } else if (cachePrefixed && reqMatch.matches()
                        && reqMatch.group(1).equalsIgnoreCase(cacheSeg)
                        && reqMatch.group(2).equalsIgnoreCase(cacheSym)) {
                    iter.remove();
                }
            }
        }
    }

    public List<String> getIndexConstituents(String indexSymbol) {
        // "INDICES" is a special virtual index symbol used exclusively to fetch
        // historical data points for the "Market Heatmap (Indices)" dashboard section.
        if ("INDICES".equalsIgnoreCase(indexSymbol)) {
            return java.util.Arrays.asList("NIFTY 50", "NIFTY BANK", "NIFTY IT", "SENSEX", "NIFTY MIDCAP 50",
                    "NIFTY SMLCAP 50", "NIFTY 100", "NIFTY AUTO", "NIFTY PHARMA", "NIFTY FMCG", "NIFTY METAL",
                    "NIFTY REALTY", "NIFTY ENERGY", "NIFTY INFRA");
        }

        // Use StockIndicesService to fetch constituents (case-insensitive lookup)
        com.am.common.investment.model.stockindice.StockIndicesMarketData indexData = stockIndicesService
                .findByIndexSymbol(indexSymbol != null ? indexSymbol.trim().toUpperCase() : "");

        if (indexData != null && indexData.getData() != null) {
            return indexData.getData().stream()
                    .map(com.am.common.investment.model.stockindice.StockData::getSymbol)
                    .filter(sym -> !sym.equalsIgnoreCase(indexSymbol)) // Exclude parent index symbol
                    .collect(java.util.stream.Collectors.toList());
        }

        log.warn("No constituents found for index: {}", indexSymbol);
        return new java.util.ArrayList<>();
    }

    /**
     * Get Option Chain data for an underlying instrument.
     * Features:
     * 1. Cache-aside with dynamic TTL (60s live, 12h after-hours/holidays)
     * 2. Thundering-herd / Cache-stampede shield using distributed mutex lock
     * 3. Disaster recovery / Stale fallback if upstream provider fails
     */
    public Map<String, Object> getOptionChain(String underlyingSymbol, Date expiryDate, String providerName, boolean forceRefresh) {
        if (underlyingSymbol == null || underlyingSymbol.trim().isEmpty()) {
            return Collections.emptyMap();
        }

        String provider = (providerName != null && !providerName.isEmpty()) ? providerName : defaultProvider;
        String formattedExpiry = null;
        if (expiryDate != null) {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd");
            formattedExpiry = sdf.format(expiryDate);
        }

        // 1. Check Redis Cache first (unless forceRefresh is requested)
        if (!forceRefresh) {
            Map<String, Object> cached = cacheService.getOptionChainFromCache(underlyingSymbol, formattedExpiry);
            if (cached != null && !cached.isEmpty()) {
                return cached;
            }

            // Smart Market-Hours Strategy: If market is currently CLOSED, serve static closing data from cache / stale fallback directly without invoking Upstox API
            boolean isMarketOpen = marketHoursService != null && marketHoursService.isMarketOpen();
            if (!isMarketOpen) {
                log.info("Market is CLOSED for symbol={}. Serving static closing data from local cache without Upstox API call.", underlyingSymbol);
                Map<String, Object> staticClosingData = cacheService.getStaleOptionChain(underlyingSymbol, formattedExpiry);
                if (staticClosingData != null && !staticClosingData.isEmpty()) {
                    return staticClosingData;
                }
            }
        }

        // 2. Thundering Herd Shield: Acquire mutex lock so only 1 thread fetches from Upstox
        boolean lockAcquired = cacheService.acquireOptionChainLock(underlyingSymbol, formattedExpiry, 5);
        if (!lockAcquired) {
            // Another thread is already refreshing the cache; wait briefly and read from cache
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {}
            Map<String, Object> cachedAfterWait = cacheService.getOptionChainFromCache(underlyingSymbol, formattedExpiry);
            if (cachedAfterWait != null && !cachedAfterWait.isEmpty()) {
                return cachedAfterWait;
            }
        }

        try {
            MarketDataProvider dataProvider = providerFactory.getProvider(provider);
            if (dataProvider == null) {
                log.error("Provider {} not found for option chain", provider);
                // Try fallback stale cache
                Map<String, Object> stale = cacheService.getStaleOptionChain(underlyingSymbol, formattedExpiry);
                return stale != null ? stale : Collections.emptyMap();
            }

            log.info("Fetching fresh option chain via provider={} for symbol={} expiry={}", provider, underlyingSymbol, formattedExpiry);
            Map<String, Object> freshData = dataProvider.getOptionChain(underlyingSymbol, expiryDate);

            if (freshData != null && !freshData.isEmpty()) {
                // Determine market open status for dynamic TTL
                boolean isMarketOpen = marketHoursService != null && marketHoursService.isMarketOpen();

                // Failsafe: If marketHoursService reported closed, check if timestamp is fresh (< 5 min)
                if (!isMarketOpen && freshData.containsKey("timestamp")) {
                    try {
                        long ts = ((Number) freshData.get("timestamp")).longValue();
                        long currentTs = System.currentTimeMillis() / 1000;
                        if (Math.abs(currentTs - ts) < 300) {
                            log.info("Recent timestamp detected in option chain ({}s ago), treating market as active for TTL", Math.abs(currentTs - ts));
                            isMarketOpen = true;
                        }
                    } catch (Exception ignored) {}
                }

                // Cache the fresh result
                cacheService.cacheOptionChain(underlyingSymbol, formattedExpiry, freshData, isMarketOpen);
                return freshData;
            }

            // If empty response from provider, fall back to stale cache if available, then fno_market_1m
            Map<String, Object> stale = cacheService.getStaleOptionChain(underlyingSymbol, formattedExpiry);
            if (stale != null && !stale.isEmpty()) {
                return stale;
            }
            return getFnoMarket1mFallback(underlyingSymbol, formattedExpiry);

        } catch (Exception e) {
            log.error("Error fetching option chain from provider={}: {}", provider, e.getMessage());
            // Upstream failure resilience: Serve stale data tagged with isStale: true, then fno_market_1m
            Map<String, Object> stale = cacheService.getStaleOptionChain(underlyingSymbol, formattedExpiry);
            if (stale != null && !stale.isEmpty()) {
                log.warn("Serving stale fallback option chain for symbol={} due to upstream error", underlyingSymbol);
                return stale;
            }
            Map<String, Object> influxFallback = getFnoMarket1mFallback(underlyingSymbol, formattedExpiry);
            if (!influxFallback.isEmpty()) {
                log.warn("Serving fno_market_1m fallback option chain for symbol={} due to upstream error", underlyingSymbol);
                return influxFallback;
            }
            throw new RuntimeException("Failed to fetch option chain: " + e.getMessage(), e);
        } finally {
            if (lockAcquired) {
                cacheService.releaseOptionChainLock(underlyingSymbol, formattedExpiry);
            }
        }
    }

    private Map<String, Object> getFnoMarket1mFallback(String underlyingSymbol, String formattedExpiry) {
        if (stockDepthCheckpointService == null) {
            return Collections.emptyMap();
        }
        Map<String, Object> snapshot = stockDepthCheckpointService.getLatestOptionChainSnapshot(underlyingSymbol, formattedExpiry);
        return snapshot != null ? snapshot : Collections.emptyMap();
    }
}
