package com.am.marketdata.provider.upstox;

import com.am.marketdata.common.model.OHLCQuote;
import com.am.marketdata.common.model.TimeFrame;
import com.am.marketdata.common.model.InstrumentIdentity;
import com.am.marketdata.common.model.QuoteDepth;
import com.am.marketdata.common.model.QuoteDepthLevel;
import com.am.marketdata.provider.upstox.model.HistoricalDataResponse;
import com.am.marketdata.provider.upstox.model.OHLCResponse;
import com.marketdata.common.MarketDataProvider;
import com.upstox.api.GetMarketQuoteLastTradedPriceResponseV3;
import com.upstox.api.MarketQuoteSymbolLtpV3;

import com.am.common.investment.model.historical.HistoricalData;
import com.am.common.investment.model.historical.OHLCVTPoint;
import com.zerodhatech.models.Instrument;
import com.zerodhatech.models.LTPQuote;
import lombok.extern.slf4j.Slf4j;

import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;

import java.util.stream.Collectors;

import com.am.marketdata.common.log.AppLogger;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import com.am.observability.trace.IgnoreTracing;

@Service("upstoxMarketDataProvider")
@IgnoreTracing
public class UpstoxMarketDataProvider implements MarketDataProvider {

    private final AppLogger log = AppLogger.getLogger();

    private final UpstoxApiService upstoxApiService;
    private final UpstoxSdkService upstoxSdkService;
    private final com.am.marketdata.provider.upstox.resolver.UpstoxSymbolResolver symbolResolver;

    // Upstox API restricts the number of instrument keys per request to 500.
    // Adding batching logic to prevent HTTP 400 Bad Request errors when fetching for many symbols.
    private static final int BATCH_SIZE = 500;
    // Delay between batch requests to prevent triggering HTTP 429 Rate Limits.
    private static final int BATCH_DELAY_MS = 150;

    // ---------------------------------------------------------------------------
    // DynamicJsonMapper configuration for Upstox option-chain responses
    // ---------------------------------------------------------------------------

    /**
     * Maps Upstox-specific snake_case keys to our standard camelCase contract keys.
     * Any key NOT in this map will be converted automatically via snake→camelCase.
     */
    private static final java.util.Map<String, String> UPSTOX_OPTION_ALIASES;

    /**
     * Upstox fields that are internal/redundant and must be dropped from the response.
     */
    private static final java.util.Set<String> UPSTOX_OPTION_EXCLUDES;

    /**
     * Contract keys that MUST always be stored as Double for type-safety.
     * Prevents a broker sending an integer 0 for a price field from being stored as Long.
     */
    private static final java.util.Set<String> UPSTOX_CORE_DOUBLE_TYPES;

    static {
        java.util.Map<String, String> aliases = new java.util.HashMap<>();
        // Market-data sub-object
        aliases.put("ltp",            "ltp");           // keep as-is (explicit)
        aliases.put("close_price",    "closePrice");
        aliases.put("prev_oi",        "prevOi");
        aliases.put("bid_price",      "bidPrice");
        aliases.put("bid_qty",        "bidQty");
        aliases.put("ask_price",      "askPrice");
        aliases.put("ask_qty",        "askQty");
        // Greeks sub-object
        aliases.put("vega",   "vega");
        aliases.put("theta",  "theta");
        aliases.put("gamma",  "gamma");
        aliases.put("delta",  "delta");
        aliases.put("iv",     "iv");
        aliases.put("pop",    "pop");
        UPSTOX_OPTION_ALIASES = java.util.Collections.unmodifiableMap(aliases);

        java.util.Set<String> excludes = new java.util.HashSet<>();
        // Drop Upstox internal fields that pollute the payload
        excludes.add("short_name");
        excludes.add("company_name");
        excludes.add("freeze_qty");
        excludes.add("lot_size");    // exposed separately at the strike level if needed
        UPSTOX_OPTION_EXCLUDES = java.util.Collections.unmodifiableSet(excludes);

        java.util.Set<String> coreDoubles = new java.util.HashSet<>();
        coreDoubles.add("ltp");
        coreDoubles.add("closePrice");
        coreDoubles.add("bidPrice");
        coreDoubles.add("askPrice");
        coreDoubles.add("oi");
        coreDoubles.add("prevOi");
        coreDoubles.add("vega");
        coreDoubles.add("theta");
        coreDoubles.add("gamma");
        coreDoubles.add("delta");
        coreDoubles.add("iv");
        coreDoubles.add("pop");
        UPSTOX_CORE_DOUBLE_TYPES = java.util.Collections.unmodifiableSet(coreDoubles);
    }

    public UpstoxMarketDataProvider(
            UpstoxApiService upstoxApiService,
            UpstoxSdkService upstoxSdkService,
            com.am.marketdata.provider.upstox.resolver.UpstoxSymbolResolver symbolResolver) {
        this.upstoxApiService = upstoxApiService;
        this.upstoxSdkService = upstoxSdkService;
        this.symbolResolver = symbolResolver;
    }

    // ... (initialize, cleanup, setAccessToken, getLoginUrl, generateSession,
    // getQuotes methods remain unchanged)

    @Override
    public void initialize() {
        upstoxApiService.initialize();
    }

    @Override
    public void cleanup() {
        // Cleanup logic
    }

    @Override
    public void setAccessToken(String accessToken) {
        upstoxApiService.setAccessToken(accessToken);
    }

    @Override
    public String getLoginUrl() {
        return upstoxApiService.getLoginUrl();
    }

    @Override
    public Object generateSession(String requestToken) {
        return upstoxApiService.generateSession(requestToken);
    }

    @Override
    public Map<String, Object> getQuotes(String[] symbols) {
        return new HashMap<>();
    }

    @Override
    public Map<String, OHLCQuote> getOHLC(List<String> symbols, TimeFrame timeFrame) {
        if (symbols == null || symbols.isEmpty()) {
            return new HashMap<>();
        }
        return fetchOhlc(symbolResolver.resolveContext(symbols), timeFrame);
    }

    @Override
    public Map<String, OHLCQuote> getOHLCForIdentities(List<InstrumentIdentity> instruments, TimeFrame timeFrame) {
        if (instruments == null || instruments.isEmpty()) {
            return new HashMap<>();
        }
        return fetchOhlc(symbolResolver.resolveContextForIdentities(instruments), timeFrame);
    }

    private Map<String, OHLCQuote> fetchOhlc(
            com.am.marketdata.provider.common.InstrumentContext context, TimeFrame timeFrame) {
        try {
            log.info("getOHLC",
                    String.format("Resolved %d instruments for batched OHLC lookup", context.instrumentKeys.size()));
            if (context.getInstrumentKeys().isEmpty()) {
                log.warn("getOHLC", "No valid provider instrument keys were resolved for the requested batch");
                return new HashMap<>();
            }

            log.info("getOHLC", "Fetching OHLC from Upstox API for keys: " + context.instrumentKeys);

            // Upstox requires interval for HOhlc. Defaulting to 1 day as it's common for
            // general OHLC quote
            String upstoxInterval = timeFrame.getUpStockValue();

            log.debug("getOHLC", "Fetching OHLC using interval: " + upstoxInterval);

            Map<String, OHLCQuote> result = new HashMap<>();
            List<String> allKeys = context.instrumentKeys;

            log.info("getOHLC", String.format("Fetching OHLC quotes in batches of %d to comply with API limits", BATCH_SIZE));
            
            for (int i = 0; i < allKeys.size(); i += BATCH_SIZE) {
                int end = Math.min(i + BATCH_SIZE, allKeys.size());
                List<String> batchKeys = allKeys.subList(i, end);
                
                log.info("getOHLC", String.format("Fetching OHLC batch: %d to %d", i, end));

                // For daily timeframe (standard quotes, watchlist, movers, heatmap):
                // Query Upstox /market-quote/quotes (via upstoxApiService.getLtp) which provides
                // complete session quote snapshots in a single upstream call:
                // - 'last_price': current traded price
                // - 'net_change': session change (allowing dynamic derivation of previous_close)
                // - 'ohlc': intraday open, high, low, close
                // NOTE: Upstox /market-quote/ohlc returns 'prev_ohlc: null' during market hours and
                // omits net_change, which previously caused previous_close to stay null/0.0.
                if (timeFrame == null || timeFrame == TimeFrame.DAY) {
                    try {
                        com.am.marketdata.provider.upstox.model.MarketQuoteResponse apiQuotesResponse =
                                upstoxApiService.getLtp(batchKeys);
                        if (apiQuotesResponse != null && apiQuotesResponse.getData() != null && !apiQuotesResponse.getData().isEmpty()) {
                            Set<String> returnedKeys = new HashSet<>();
                            for (Map.Entry<String, com.am.marketdata.provider.upstox.model.common.StockQuote> qEntry : apiQuotesResponse.getData().entrySet()) {
                                String instrumentKey = qEntry.getKey();
                                com.am.marketdata.provider.upstox.model.common.StockQuote data = qEntry.getValue();
                                if (data == null || data.getLastPrice() == null
                                        || !Double.isFinite(data.getLastPrice()) || data.getLastPrice() <= 0.0) {
                                    log.warn("getOHLC", "Ignoring unusable Upstox quote for instrumentKey={}", instrumentKey);
                                    continue;
                                }

                                String normalizedKey = instrumentKey.replace(":", "|");
                                String symbol = null;
                                if (data.getInstrument_token() != null) {
                                    symbol = context.getSymbol(data.getInstrument_token());
                                }
                                if (symbol == null) {
                                    symbol = context.getSymbol(instrumentKey);
                                }
                                if (symbol == null) {
                                    symbol = context.getSymbol(normalizedKey);
                                }
                                if (symbol == null && instrumentKey.contains(":")) {
                                    symbol = context.getSymbol(instrumentKey.substring(instrumentKey.indexOf(":") + 1));
                                }
                                if (symbol == null) {
                                    log.warn("getOHLC", "Upstox returned an instrument that could not be mapped to a requested symbol: {}", instrumentKey);
                                    continue;
                                }

                                // Build unified OHLCQuote populated with session baseline:
                                OHLCQuote quote = new OHLCQuote();
                                quote.setLastPrice(data.getLastPrice());
                                quote.setChange(finiteOrNull(data.getChange()));
                                quote.setChangePercent(finiteOrNull(data.getChangePercent()));
                                quote.setVolume(data.getVolume() != null && data.getVolume() >= 0 ? data.getVolume() : null);
                                quote.setOi(data.getOi() != null && data.getOi() >= 0 ? data.getOi() : null);
                                quote.setPreviousOi(data.getPreviousOi() != null && data.getPreviousOi() >= 0
                                        ? data.getPreviousOi() : null);
                                quote.setOiDayHigh(data.getOiDayHigh() != null && data.getOiDayHigh() >= 0
                                        ? data.getOiDayHigh() : null);
                                quote.setOiDayLow(data.getOiDayLow() != null && data.getOiDayLow() >= 0
                                        ? data.getOiDayLow() : null);
                                quote.setAveragePrice(finiteOrNull(data.getAveragePrice()));
                                quote.setTotalBuyQuantity(finiteOrNull(data.getTotalBuyQuantity()));
                                quote.setTotalSellQuantity(finiteOrNull(data.getTotalSellQuantity()));
                                quote.setLowerCircuitLimit(finiteOrNull(data.getLowerCircuitLimit()));
                                quote.setUpperCircuitLimit(finiteOrNull(data.getUpperCircuitLimit()));
                                Instant quoteTime = resolveQuoteTimestamp(data);
                                if (quoteTime != null) {
                                    quote.setQuoteTimestamp(quoteTime);
                                    quote.setQuoteTradeDate(quoteTime.atZone(ZoneId.of("Asia/Kolkata")).toLocalDate());
                                }
                                quote.setMarketDepth(toProviderNeutralDepth(data.getMarketDepth()));
                                if (data.getOhlc() != null) {
                                    OHLCQuote.OHLC ohlc = new OHLCQuote.OHLC();
                                    ohlc.setOpen(data.getOhlc().getOpen());
                                    ohlc.setHigh(data.getOhlc().getHigh());
                                    ohlc.setLow(data.getOhlc().getLow());
                                    ohlc.setClose(data.getOhlc().getClose());
                                    quote.setOhlc(ohlc);
                                }
                                // Use dynamically derived previousClose from data.getPreviousClose() (lastPrice - change)
                                if (data.getPreviousClose() != null && data.getPreviousClose() > 0.0) {
                                    quote.setPreviousClose(data.getPreviousClose());
                                }
                                result.put(symbol, quote);
                                returnedKeys.add(normalizedKey);
                                returnedKeys.add(instrumentKey);
                                if (data.getInstrument_token() != null) {
                                    returnedKeys.add(data.getInstrument_token().replace(":", "|"));
                                }
                                for (String bKey : batchKeys) {
                                    String bSym = context.getSymbol(bKey);
                                    if (symbol.equals(bSym)) {
                                        returnedKeys.add(bKey.replace(":", "|"));
                                    }
                                }
                            }

                            List<String> missingKeys = batchKeys.stream()
                                    .filter(key -> !returnedKeys.contains(key.replace(":", "|")))
                                    .toList();
                            if (missingKeys.isEmpty()) {
                                continue;
                            }
                            // Keep valid provider rows and fall back only for the missing members.
                            log.warn("getOHLC", "Upstox quote response missed {} of {} instruments; using OHLC fallback for missing keys only",
                                    missingKeys.size(), batchKeys.size());
                            batchKeys = missingKeys;
                        }
                    } catch (Exception qEx) {
                        log.warn("getOHLC", "Failed to fetch quotes via market-quote API, falling back to OHLC: " + qEx.getMessage());
                    }
                }

                if (timeFrame == TimeFrame.FIVE_MINUTE) {
                    fetchLatestFiveMinuteBars(batchKeys, context, result);
                    continue;
                }

                OHLCResponse response = null;

                // Try SDK Service first
                try {
                    com.am.marketdata.provider.upstox.model.OHLCResponse sdkResponse = upstoxSdkService
                            .getOhlc(batchKeys, upstoxInterval);
                    if (sdkResponse != null && sdkResponse.getData() != null && !sdkResponse.getData().isEmpty()) {
                        // Map SDK response to OHLCResponse model structure used below
                        response = sdkResponse;
                    }
                } catch (Exception e) {
                    log.warn("getOHLC",
                            "Failed to fetch OHLC batch via SDK Service, falling back to API Service: " + e.getMessage());
                }

                // Fallback to API Service if SDK failed or returned empty
                if (response == null || response.getData() == null || response.getData().isEmpty()) {
                    response = upstoxApiService.getOhlc(batchKeys, upstoxInterval);
                }

                if (response != null && response.getData() != null) {
                    for (Map.Entry<String, OHLCResponse.OHLCData> entry : response.getData().entrySet()) {
                        String instrumentKey = entry.getKey();
                        OHLCResponse.OHLCData data = entry.getValue();

                        // Upstox API responses sometimes return keys with ':' instead of '|' 
                        String normalizedKey = instrumentKey.replace(":", "|");

                        // Map back to symbol using token, full key, or stripped key
                        String symbol = null;
                        if (data.getInstrument_token() != null) {
                            symbol = context.getSymbol(data.getInstrument_token());
                        }
                        if (symbol == null) {
                            symbol = context.getSymbol(instrumentKey);
                        }
                        if (symbol == null) {
                            symbol = context.getSymbol(normalizedKey);
                        }
                        if (symbol == null && instrumentKey.contains(":")) {
                            symbol = context.getSymbol(instrumentKey.substring(instrumentKey.indexOf(":") + 1));
                        }
                        if (symbol == null) {
                            symbol = instrumentKey;
                        }

                        OHLCQuote quote = new OHLCQuote();
                        // Use getters as fields might be mapped differently or computed
                        quote.setLastPrice(data.getLast_price() != null ? data.getLast_price() : 0.0);

                        if (data.getOhlc() != null) {
                            OHLCQuote.OHLC ohlc = new OHLCQuote.OHLC();
                            ohlc.setOpen(data.getOhlc().getOpen());
                            ohlc.setHigh(data.getOhlc().getHigh());
                            ohlc.setLow(data.getOhlc().getLow());
                            ohlc.setClose(data.getOhlc().getClose());
                            quote.setOhlc(ohlc);
                        }

                        // Also set previous close if available in data
                        if (data.getPrevious_close() != null) {
                            log.debug("getOHLC",
                                    String.format("Setting Previous Close for %s: %s", symbol, data.getPrevious_close()));
                            quote.setPreviousClose(data.getPrevious_close());
                        } else {
                            log.debug("getOHLC", "No Previous Close found in mapped data for " + symbol);
                        }

                        // InstrumentContext already maps the provider response back to the
                        // caller's requested symbol. Keep one map entry per requested quote;
                        // do not overwrite if an earlier market-quote call already populated valid baseline data.
                        if (!result.containsKey(symbol) || result.get(symbol).getPreviousClose() == 0.0) {
                            result.put(symbol, quote);
                        }
                    }
                }
                
                // Add a delay between batches to respect rate limits, but not after the final batch
                if (end < allKeys.size()) {
                    try {
                        Thread.sleep(BATCH_DELAY_MS);
                    } catch (InterruptedException ie) {
                        log.error("getOHLC", "Batching sleep interrupted", ie);
                        Thread.currentThread().interrupt();
                    }
                }
            }

            // Backfill previousClose for any symbol where Upstox OHLC API returned prevOhlc=null.
            // This happens outside market hours (after 3:30 PM IST) or on weekends.
            // We fetch the last 2 days of historical candles and use the penultimate candle's close.
            backfillPreviousClose(result, context);
            return result;
            
        } catch (Exception e) {
            log.error("getOHLC", "Error fetching Upstox OHLC", e);
            return new HashMap<>();
        }
    }

    private void fetchLatestFiveMinuteBars(List<String> keys,
            com.am.marketdata.provider.common.InstrumentContext context, Map<String, OHLCQuote> result) {
        var marketZone = java.time.ZoneId.of("Asia/Kolkata");
        var session = java.time.LocalDate.now(marketZone);
        while (session.getDayOfWeek() == java.time.DayOfWeek.SATURDAY
                || session.getDayOfWeek() == java.time.DayOfWeek.SUNDAY) {
            session = session.minusDays(1);
        }
        var date = Date.from(session.atTime(12, 0).atZone(marketZone).toInstant());
        for (String key : keys) {
            String symbol = context.getSymbol(key);
            if (symbol == null || symbol.isBlank()) {
                continue;
            }
            HistoricalData history = getHistoricalData(key, date, date, TimeFrame.FIVE_MINUTE, false, Map.of());
            if (history == null || history.getDataPoints() == null || history.getDataPoints().isEmpty()) {
                continue;
            }
            OHLCVTPoint bar = history.getDataPoints().get(history.getDataPoints().size() - 1);
            if (bar.getTime() == null || !Double.isFinite(bar.getClose()) || bar.getClose() <= 0) {
                continue;
            }
            result.put(symbol, OHLCQuote.builder()
                    .lastPrice(bar.getClose())
                    .ohlc(OHLCQuote.OHLC.builder()
                            .open(bar.getOpen()).high(bar.getHigh()).low(bar.getLow()).close(bar.getClose())
                            .build())
                    .volume(bar.getVolume())
                    .barTime(bar.getTime())
                    .build());
        }
    }

    private QuoteDepth toProviderNeutralDepth(
            com.am.marketdata.provider.upstox.model.common.MarketDepth providerDepth) {
        if (providerDepth == null) {
            return null;
        }
        List<QuoteDepthLevel> buy = toProviderNeutralDepthLevels(providerDepth.getBuyOrders());
        List<QuoteDepthLevel> sell = toProviderNeutralDepthLevels(providerDepth.getSellOrders());
        if (buy.isEmpty() && sell.isEmpty()) {
            return null;
        }
        return QuoteDepth.builder().buy(buy).sell(sell).build();
    }

    private static Double finiteOrNull(Double value) {
        return value != null && Double.isFinite(value) ? value : null;
    }

    private Instant resolveQuoteTimestamp(
            com.am.marketdata.provider.upstox.model.common.StockQuote quote) {
        String lastTradeTime = quote.getLastTradeTime();
        if (lastTradeTime != null && !lastTradeTime.isBlank()) {
            try {
                // Upstox sends last_trade_time as epoch milliseconds, unlike timestamp which is ISO-8601.
                return Instant.ofEpochMilli(Long.parseLong(lastTradeTime));
            } catch (NumberFormatException ignored) {
                try {
                    return java.time.OffsetDateTime.parse(lastTradeTime).toInstant();
                } catch (java.time.format.DateTimeParseException parseException) {
                    log.warn("getOHLC", "Ignoring unsupported Upstox quote timestamp format");
                }
            }
        }
        return quote.getLastUpdateTime() != null ? quote.getLastUpdateTime().toInstant() : null;
    }

    private List<QuoteDepthLevel> toProviderNeutralDepthLevels(
            List<com.am.marketdata.provider.upstox.model.common.MarketDepth.DepthEntry> providerLevels) {
        if (providerLevels == null || providerLevels.isEmpty()) {
            return List.of();
        }
        return providerLevels.stream()
                .filter(level -> level != null && level.getPrice() != null
                        && Double.isFinite(level.getPrice()) && level.getPrice() > 0.0
                        && level.getQuantity() != null && level.getQuantity() > 0)
                .map(level -> QuoteDepthLevel.builder()
                        .price(level.getPrice())
                        .quantity(level.getQuantity())
                        .orders(level.getOrders() != null && level.getOrders() >= 0 ? level.getOrders() : null)
                        .build())
                .limit(5)
                .toList();
    }

    /**
     * Backfills previousClose for any symbol where the Upstox OHLC market-quote API
     * returned prevOhlc=null. This happens outside market hours (after 3:30 PM IST).
     * Fetches 2 days of daily historical candles and uses the prior day's close.
     */
    private void backfillPreviousClose(
            Map<String, OHLCQuote> result,
            com.am.marketdata.provider.common.InstrumentContext context) {
        try {
            // Find symbols that still have previousClose == 0.0
            List<String> symbolsNeedingPrevClose = result.entrySet().stream()
                    .filter(e -> e.getValue().getPreviousClose() == 0.0)
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toList());

            if (symbolsNeedingPrevClose.isEmpty()) {
                return;
            }

            log.info("backfillPreviousClose",
                    "Triggering background async backfill for {} symbols without blocking HTTP response",
                    symbolsNeedingPrevClose.size());

            final List<String> snapshotSymbols = new ArrayList<>(symbolsNeedingPrevClose);
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    Set<String> resolvedSymbols = new HashSet<>();
                    // 1. Try to load previousClose from local database in batch via EquityLatestPriceService (-5d window)
                    try {
                        com.am.common.investment.service.EquityLatestPriceService equityLatestPriceService =
                                com.am.marketdata.common.util.ApplicationContextProvider.getBean(com.am.common.investment.service.EquityLatestPriceService.class);
                        if (equityLatestPriceService != null) {
                            List<com.am.common.investment.model.equity.EquityPrice> dbPrices =
                                    equityLatestPriceService.getLatestPricesByTradingSymbols(snapshotSymbols);
                            if (dbPrices != null) {
                                for (com.am.common.investment.model.equity.EquityPrice dbPrice : dbPrices) {
                                    if (dbPrice.getPreviousClose() != null && dbPrice.getPreviousClose() > 0) {
                                        String symbol = dbPrice.getSymbol();
                                        if (snapshotSymbols.contains(symbol)) {
                                            resolvedSymbols.add(symbol);
                                            log.debug("backfillPreviousClose", "Verified DB previousClose for " + symbol + ": " + dbPrice.getPreviousClose());
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Exception dbEx) {
                        log.warn("backfillPreviousClose", "Failed to retrieve previousClose from EquityLatestPriceService: " + dbEx.getMessage());
                    }

                    // 2. Filter remaining symbols that still have previousClose == 0.0 for API fallback
                    List<String> remainingSymbols = snapshotSymbols.stream()
                            .filter(s -> !resolvedSymbols.contains(s))
                            .collect(Collectors.toList());

                    if (remainingSymbols.isEmpty()) {
                        return;
                    }


                    java.time.LocalDate today = java.time.LocalDate.now();
                    String toDate = today.format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE);
                    String fromDate = today.minusDays(5).format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE);

                    for (int batchIdx = 0; batchIdx < remainingSymbols.size(); batchIdx += BATCH_SIZE) {
                        int endIdx = Math.min(batchIdx + BATCH_SIZE, remainingSymbols.size());
                        List<String> batchSymbols = remainingSymbols.subList(batchIdx, endIdx);
                        int callCount = 0;
                        for (String symbol : batchSymbols) {
                            try {
                                if (callCount > 0) {
                                    try {
                                        Thread.sleep(250); // Respect Upstox rate limits safely in background thread
                                    } catch (InterruptedException ie) {
                                        Thread.currentThread().interrupt();
                                        log.warn("backfillPreviousClose", "Interrupted during backfill rate-limit sleep");
                                        break;
                                    }
                                }
                                callCount++;

                                String cleanSymbol = symbol.replaceAll("(?i)^(NSE_EQ:|NSE:|BSE_EQ:|BSE:)", "").trim();
                                String instrumentKey = context.keyToSymbolMap.entrySet().stream()
                                        .filter(e -> e.getValue().equals(cleanSymbol) || e.getValue().equals(symbol))
                                        .map(Map.Entry::getKey)
                                        .findFirst()
                                        .orElse(null);

                                if (instrumentKey == null) {
                                    try {
                                        com.am.marketdata.provider.common.InstrumentContext resolvedContext =
                                                symbolResolver.resolveContext(java.util.Collections.singletonList(cleanSymbol));
                                        if (resolvedContext != null && resolvedContext.instrumentKeys != null && !resolvedContext.instrumentKeys.isEmpty()) {
                                            instrumentKey = resolvedContext.instrumentKeys.get(0);
                                        }
                                    } catch (Exception ignore) {}
                                }

                                if (instrumentKey == null) {
                                    log.warn("backfillPreviousClose",
                                            "Could not find instrument key for symbol: {} (cleaned: {}), skipping", symbol, cleanSymbol);
                                    continue;
                                }

                                com.am.marketdata.provider.upstox.model.HistoricalDataResponse histResponse =
                                        upstoxSdkService.getHistoricalCandleData(instrumentKey, "days", 1, toDate, fromDate);

                                if (histResponse != null && histResponse.getData() != null
                                        && histResponse.getData().getCandles() != null
                                        && !histResponse.getData().getCandles().isEmpty()) {

                                    java.util.List<java.util.List<Object>> candles = histResponse.getData().getCandles();
                                    double prevClose = 0.0;
                                    if (!candles.isEmpty()) {
                                        java.util.List<Object> newestCandle = candles.get(0);
                                        String candleDateStr = newestCandle.get(0) != null ? newestCandle.get(0).toString() : "";
                                        
                                        java.time.LocalDate todayKolkata = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));
                                        String todayStr = todayKolkata.format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE);
                                        boolean isTodayCandle = !candleDateStr.isEmpty() && candleDateStr.startsWith(todayStr);
                                        
                                        boolean matchesNewestCandle = false;
                                        OHLCQuote liveQuote = result.get(symbol);
                                        if (liveQuote != null && liveQuote.getOhlc() != null && newestCandle.size() >= 5) {
                                            double liveOpen = liveQuote.getOhlc().getOpen();
                                            double liveClose = liveQuote.getOhlc().getClose();
                                            double candleOpen = parseDouble(newestCandle.get(1));
                                            double candleClose = parseDouble(newestCandle.get(4));
                                            if (liveOpen == candleOpen && liveClose == candleClose) {
                                                matchesNewestCandle = true;
                                            }
                                        }

                                        if ((isTodayCandle || matchesNewestCandle) && candles.size() >= 2) {
                                            java.util.List<Object> prevCandle = candles.get(1);
                                            if (prevCandle != null && prevCandle.size() >= 5) {
                                                Object closeObj = prevCandle.get(4);
                                                if (closeObj instanceof Number) {
                                                    prevClose = ((Number) closeObj).doubleValue();
                                                }
                                            }
                                        } else {
                                            if (newestCandle.size() >= 5) {
                                                Object closeObj = newestCandle.get(4);
                                                if (closeObj instanceof Number) {
                                                    prevClose = ((Number) closeObj).doubleValue();
                                                }
                                            }
                                        }
                                    }

                                    if (prevClose > 0) {
                                        log.info("backfillPreviousClose",
                                                "Backfilled previousClose for {}: {}", symbol, prevClose);
                                    } else {
                                        log.warn("backfillPreviousClose",
                                                "Could not extract valid previousClose from historical candles for {}", symbol);
                                    }
                                } else {
                                    log.warn("backfillPreviousClose",
                                            "No historical candle data returned for symbol: {}", symbol);
                                }
                            } catch (Exception ex) {
                                log.error("backfillPreviousClose",
                                        "Failed to backfill previousClose for symbol {}: {}", symbol, ex.getMessage());
                            }
                        }

                        if (endIdx < remainingSymbols.size()) {
                            try {
                                Thread.sleep(BATCH_DELAY_MS);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                } catch (Exception e) {
                    log.error("backfillPreviousClose", "Error in backfillPreviousClose: {}", e.getMessage());
                }
            });
        } catch (Exception e) {
            log.error("backfillPreviousClose", "Error in backfillPreviousClose outer wrapper: {}", e.getMessage());
        }
    }

    @Override
    public Map<String, LTPQuote> getLTP(String[] symbols) {
        if (symbols == null || symbols.length == 0) {
            return new HashMap<>();
        }
        return fetchLtp(symbolResolver.resolveContext(Arrays.asList(symbols)));
    }

    private Map<String, LTPQuote> fetchLtp(com.am.marketdata.provider.common.InstrumentContext context) {
        try {
            if (context.instrumentKeys.isEmpty()) {
                log.warn("getLTP", "No valid Upstox instrument keys resolved for the requested symbols");
                return new HashMap<>();
            }

            // Log for debugging
            log.info("getLTP", "Fetching LTP for keys: " + context.instrumentKeys);

            Map<String, LTPQuote> result = new HashMap<>();
            List<String> allKeys = context.instrumentKeys;
            
            log.info("getLTP", String.format("Fetching LTP quotes in batches of %d to comply with API limits", BATCH_SIZE));
            
            for (int i = 0; i < allKeys.size(); i += BATCH_SIZE) {
                int end = Math.min(i + BATCH_SIZE, allKeys.size());
                List<String> batchKeys = allKeys.subList(i, end);
                
                log.info("getLTP", String.format("Fetching LTP batch: %d to %d", i, end));

                GetMarketQuoteLastTradedPriceResponseV3 response = null;
                try {
                    response = upstoxSdkService.getLtp(batchKeys);
                } catch (Exception e) {
                    log.warn("getLTP", "Failed to fetch LTP batch via SDK Service, falling back to API Service: " + e.getMessage());
                }

                if (response != null && response.getData() != null && !response.getData().isEmpty()) {
                    for (Map.Entry<String, MarketQuoteSymbolLtpV3> entry : response.getData().entrySet()) {
                        String instrumentKey = entry.getKey();
                        MarketQuoteSymbolLtpV3 data = entry.getValue();

                        // Upstox API responses sometimes return keys with ':' instead of '|' 
                        String normalizedKey = instrumentKey.replace(":", "|");

                        // Map back to symbol using instrument token, normalized key, full key, or stripped key
                        String symbol = null;
                        if (data.getInstrumentToken() != null) {
                            symbol = context.getSymbol(data.getInstrumentToken());
                        }
                        if (symbol == null) {
                            symbol = context.getSymbol(instrumentKey);
                        }
                        if (symbol == null) {
                            symbol = context.getSymbol(normalizedKey);
                        }
                        if (symbol == null && instrumentKey.contains(":")) {
                            symbol = context.getSymbol(instrumentKey.substring(instrumentKey.indexOf(":") + 1));
                        }
                        if (symbol == null) {
                            symbol = instrumentKey;
                        }

                        LTPQuote quote = new LTPQuote();
                        quote.lastPrice = data.getLastPrice() != null ? data.getLastPrice() : 0.0;
                        quote.instrumentToken = 0;

                        // Preserve the requested key only so one instrument cannot appear
                        // twice when a consumer converts map values into a list.
                        result.put(symbol, quote);
                    }
                } else {
                    com.am.marketdata.provider.upstox.model.MarketQuoteResponse apiResponse = upstoxApiService.getLtp(batchKeys);
                    if (apiResponse != null && apiResponse.getData() != null) {
                        for (Map.Entry<String, com.am.marketdata.provider.upstox.model.common.StockQuote> entry : apiResponse.getData().entrySet()) {
                            String instrumentKey = entry.getKey();
                            com.am.marketdata.provider.upstox.model.common.StockQuote data = entry.getValue();

                            // Upstox API responses sometimes return keys with ':' instead of '|' 
                            String normalizedKey = instrumentKey.replace(":", "|");

                            // Map back to symbol using token, normalized key, full key, or stripped key
                            String symbol = null;
                            if (data.getInstrument_token() != null) {
                                symbol = context.getSymbol(data.getInstrument_token());
                            }
                            if (symbol == null) {
                                symbol = context.getSymbol(instrumentKey);
                            }
                            if (symbol == null) {
                                symbol = context.getSymbol(normalizedKey);
                            }
                            if (symbol == null && instrumentKey.contains(":")) {
                                symbol = context.getSymbol(instrumentKey.substring(instrumentKey.indexOf(":") + 1));
                            }
                            if (symbol == null) {
                                symbol = instrumentKey;
                            }

                            LTPQuote quote = new LTPQuote();
                            quote.lastPrice = data.getLastPrice() != null ? data.getLastPrice() : 0.0;
                            quote.instrumentToken = 0;

                            // Preserve the requested key only so one instrument cannot appear
                            // twice when a consumer converts map values into a list.
                            result.put(symbol, quote);
                        }
                    }
                }
                
                // Add a delay between batches to respect rate limits, but not after the final batch
                if (end < allKeys.size()) {
                    try {
                        Thread.sleep(BATCH_DELAY_MS);
                    } catch (InterruptedException ie) {
                        log.error("getLTP", "Batching sleep interrupted", ie);
                        Thread.currentThread().interrupt();
                    }
                }
            }
            return result;
        } catch (Exception e) {
            log.error("getLTP", "Error fetching Upstox LTP", e);
            return new HashMap<>();
        }
    }

    @Override
    public HistoricalData getHistoricalData(String symbol, Date from, Date to, TimeFrame interval, boolean continuous,
            Map<String, Object> additionalParams) {
        // Validation 1: Symbol must not be empty
        if (symbol == null || symbol.trim().isEmpty()) {
            log.warn("getHistoricalData", "Symbol cannot be null or empty");
            return new HistoricalData();
        }

        // Validation 2: From date must be less than To date
        if (from != null && to != null && from.after(to)) {
            log.warn("getHistoricalData", "From date (" + from + ") cannot be after To date (" + to + ")");
            return new HistoricalData();
        }

        try {
            // Resolve instrument key first as SDK works with keys
            List<String> symbolsList = Collections.singletonList(symbol);
            com.am.marketdata.provider.common.InstrumentContext context = symbolResolver.resolveContext(symbolsList);
            String instrumentKey = context.instrumentKeys.stream()
                    .filter(key -> key != null && !key.isBlank() && key.contains("|"))
                    .findFirst()
                    .orElse(null);
            if (instrumentKey == null) {
                // Upstox rejects bare tickers such as RELIANCE / PWL. Treat an unresolved
                // identity as a recoverable no-data result instead of issuing UDAPI1021.
                log.warn("getHistoricalData", "Historical data skipped because no Upstox instrument key resolved for symbol: "
                        + symbol + " (keys=" + context.instrumentKeys + ")");
                return new HistoricalData();
            }

            SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
            boolean isGlobalIndex = instrumentKey != null && instrumentKey.startsWith("GLOBAL_INDEX|");
            if (isGlobalIndex) {
                // Date-only V3 path parameters must not shift when the backend host timezone differs.
                dateFormat.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            }
            String fromDateStr = dateFormat.format(from);
            String toDateStr = dateFormat.format(to);

            boolean requiresAggregation = false;
            int targetMinutes = 1;

            if (interval == TimeFrame.FIVE_MINUTE) {
                requiresAggregation = true;
                targetMinutes = 5;
            } else if (interval == TimeFrame.TEN_MINUTE) {
                requiresAggregation = true;
                targetMinutes = 10;
            } else if (interval == TimeFrame.FIFTEEN_MINUTE) {
                requiresAggregation = true;
                targetMinutes = 15;
            } else if (interval == TimeFrame.HOUR) {
                requiresAggregation = true;
                targetMinutes = 60;
            }

            String v3Unit = requiresAggregation ? "minutes" : mapToUpstoxV3Unit(interval);
            int intervalValue = requiresAggregation ? 1 : getUpstoxIntervalValue(interval);

            // The Upstox SDK handles path parameter encoding internally.
            // Do not URL-encode instrumentKey here to avoid double-encoding (e.g. '|' escaping to '%7C' then '%257C' in HTTP call).
            String cleanKey = instrumentKey;

            HistoricalDataResponse response;
            try {
                log.info("getHistoricalData",
                        "Fetching historical data via SDK for instrument key: " + instrumentKey + ", unit: " + v3Unit
                                + ", interval: " + intervalValue + ", from: " + fromDateStr + ", to: " + toDateStr);

                response = upstoxSdkService.getHistoricalCandleData(
                        cleanKey, v3Unit, intervalValue, toDateStr, fromDateStr);
            } catch (Exception e) {
                log.error("getHistoricalData", "Failed to fetch historical data via SDK: " + e.getMessage(), e);
                return new HistoricalData();
            }

            // Map to Common HistoricalData model
            HistoricalData historicalData = new HistoricalData();
            if (response != null && response.getData() != null && response.getData().getCandles() != null) {
                List<OHLCVTPoint> dataPoints = new ArrayList<>();
                for (List<Object> rawCandle : response.getData().getCandles()) {
                    // candle structure: [timestamp, open, high, low, close, vol, oi]
                    if (rawCandle == null || rawCandle.size() < 5)
                        continue;

                    OHLCVTPoint point = new OHLCVTPoint();
                    try {
                        // Index 0: Timestamp (String)
                        String timestamp = (String) rawCandle.get(0);
                        if (timestamp != null) {
                            // Upstox sample: "2024-04-12T00:00:00+05:30"
                            // Using Instant parser for ISO 8601 strings
                            java.time.Instant instant = java.time.Instant
                                    .parse(timestamp.replace("+0530", "+05:30"));
                            point.setTime(java.time.LocalDateTime.ofInstant(instant,
                                    isGlobalIndex ? java.time.ZoneOffset.UTC : java.time.ZoneId.systemDefault()));
                        } else {
                            if (isGlobalIndex) {
                                log.warn("getHistoricalData", "Skipping global candle without provider timestamp for key: " + instrumentKey);
                                continue;
                            }
                            point.setTime(java.time.LocalDateTime.now());
                        }
                    } catch (Exception e) {
                        log.warn("getHistoricalData", "Error parsing candle timestamp: " + e.getMessage());
                        if (isGlobalIndex) {
                            continue;
                        }
                        point.setTime(java.time.LocalDateTime.now());
                    }

                    try {
                        // Parse values safely handling potential Integer/Double types from JSON
                        point.setOpen(parseDouble(rawCandle.get(1)));
                        point.setHigh(parseDouble(rawCandle.get(2)));
                        point.setLow(parseDouble(rawCandle.get(3)));
                        point.setClose(parseDouble(rawCandle.get(4)));

                        if (rawCandle.size() > 5) {
                            point.setVolume(parseLong(rawCandle.get(5)));
                        } else {
                            point.setVolume(0L);
                        }
                    } catch (Exception e) {
                        log.warn("getHistoricalData", "Error parsing candle data points: " + e.getMessage());
                        continue;
                    }

                    dataPoints.add(point);
                }

                if (requiresAggregation) {
                    List<OHLCVTPoint> aggregatedPoints = aggregateCandles(dataPoints, targetMinutes);
                    historicalData.setDataPoints(aggregatedPoints);
                    log.info("getHistoricalData", "Aggregated " + dataPoints.size() + " 1m candles into "
                            + aggregatedPoints.size() + " " + interval.getApiValue() + " candles.");
                } else {
                    historicalData.setDataPoints(dataPoints);
                }
            }
            return historicalData;
        } catch (Exception e) {
            log.error("getHistoricalData", "Error fetching Upstox historical data", e);
            return new HistoricalData();
        }
    }

    private List<OHLCVTPoint> aggregateCandles(List<OHLCVTPoint> oneMinCandles, int targetMinutes) {
        if (oneMinCandles == null || oneMinCandles.isEmpty()) {
            return Collections.emptyList();
        }

        // Sort candles by timestamp ascending to ensure correct aggregation order
        oneMinCandles.sort(Comparator.comparing(OHLCVTPoint::getTime));

        List<OHLCVTPoint> aggregated = new ArrayList<>();
        int i = 0;
        int n = oneMinCandles.size();

        while (i < n) {
            OHLCVTPoint first = oneMinCandles.get(i);
            java.time.LocalDateTime bucketStart = first.getTime();

            double open = first.getOpen();
            double high = first.getHigh();
            double low = first.getLow();
            double close = first.getClose();
            long volume = first.getVolume();

            int count = 1;
            i++;
            while (i < n && count < targetMinutes) {
                OHLCVTPoint next = oneMinCandles.get(i);
                long diffMinutes = java.time.Duration.between(bucketStart, next.getTime()).toMinutes();
                if (diffMinutes >= targetMinutes) {
                    break;
                }

                high = Math.max(high, next.getHigh());
                low = Math.min(low, next.getLow());
                close = next.getClose();
                volume += next.getVolume();

                i++;
                count++;
            }

            OHLCVTPoint aggregatedPoint = new OHLCVTPoint();
            aggregatedPoint.setTime(bucketStart);
            aggregatedPoint.setOpen(open);
            aggregatedPoint.setHigh(high);
            aggregatedPoint.setLow(low);
            aggregatedPoint.setClose(close);
            aggregatedPoint.setVolume(volume);

            aggregated.add(aggregatedPoint);
        }

        return aggregated;
    }

    private int getUpstoxIntervalValue(TimeFrame interval) {
        if (interval == null)
            return 1;
        switch (interval) {
            case MINUTE:
                return 1;
            case FIVE_MINUTE:
                return 5;
            case TEN_MINUTE:
                return 10;
            case FIFTEEN_MINUTE:
                return 15;
            case THIRTY_MINUTE:
                return 30;
            case HOUR:
                return 1;
            case DAY:
                return 1;
            case WEEK:
                return 1;
            case MONTH:
                return 1;
            default:
                return 1;
        }
    }

    /**
     * V3 historical candle path unit ({@code days}, {@code minutes}, ...).
     * See https://upstox.com/developer/api-documentation/v3/get-historical-candle-data/
     */
    private String mapToUpstoxV3Unit(TimeFrame interval) {
        if (interval == null) {
            return "days";
        }
        switch (interval) {
            case MINUTE:
            case FIVE_MINUTE:
            case TEN_MINUTE:
            case FIFTEEN_MINUTE:
            case THIRTY_MINUTE:
                return "minutes";
            case HOUR:
                return "hours";
            case DAY:
                return "days";
            case WEEK:
                return "weeks";
            case MONTH:
                return "months";
            default:
                return "days";
        }
    }

    @Override
    public Object initializeTicker(List<String> symbolIds, Object tickListener) {
        return null; // Not implemented for Upstox yet
    }

    @Override
    public boolean isTickerConnected() {
        return false;
    }

    @Override
    public List<Instrument> getAllInstruments() {
        return new ArrayList<>(); // Return empty list of Zerodha Instruments
    }

    @Override
    public List<Object> getSymbolsForExchange(String exchange) {
        return new ArrayList<>();
    }

    @Override
    public <T> CompletableFuture<T> executeAsync(ProviderOperation<T> operation) {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public boolean logout() {
        return true;
    }

    private Double parseDouble(Object value) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        } else if (value instanceof String) {
            return Double.parseDouble((String) value);
        }
        return 0.0;
    }

    private Long parseLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        } else if (value instanceof String) {
            return Long.parseLong((String) value);
        }
        return 0L;
    }

    /**
     * Fetches option chain for an underlying symbol (e.g., NIFTY, BANKNIFTY, RELIANCE).
     * 
     * PURPOSE & LATENCY OPTIMIZATIONS:
     * 1. Decoupled Provider: Loose coupling ensures provider switching (Upstox -> Zerodha) works seamlessly.
     * 2. Parallel Async Execution: Uses CompletableFuture to execute Upstox API calls (option contracts 
     *    and option chain) concurrently in parallel, reducing overall API response latency to milliseconds.
     * 3. Dynamic Expiry & Lot Size Resolution: Automatically extracts valid expiries list and dynamic 
     *    lot size for indices and equity stocks.
     */
    @Override
    public Map<String, Object> getOptionChain(String underlyingSymbol, Date expiryDate) {
        if (underlyingSymbol == null || underlyingSymbol.trim().isEmpty()) {
            return Collections.emptyMap();
        }

        try {
            // Step 1: Resolve provider-agnostic symbol to Upstox instrument key (e.g., NSE_INDEX|Nifty Bank)
            com.am.marketdata.provider.common.InstrumentContext context =
                    symbolResolver.resolveContext(Collections.singletonList(underlyingSymbol));
            String instrumentKey = null;
            if (context != null && !context.getInstrumentKeys().isEmpty()) {
                instrumentKey = context.getInstrumentKeys().get(0);
            }

            if (instrumentKey == null) {
                // Fallback direct heuristic if resolver did not match
                String clean = underlyingSymbol.toUpperCase().trim();
                if (clean.equals("NIFTY") || clean.equals("NIFTY 50") || clean.equals("NIFTY50")) {
                    instrumentKey = "NSE_INDEX|Nifty 50";
                } else if (clean.equals("BANKNIFTY") || clean.equals("NIFTY BANK") || clean.equals("NIFTYBANK")) {
                    instrumentKey = "NSE_INDEX|Nifty Bank";
                } else if (clean.equals("FINNIFTY") || clean.equals("NIFTY FIN SERVICE") || clean.equals("NIFTY FIN SERVICES")) {
                    instrumentKey = "NSE_INDEX|Nifty Fin Service";
                } else if (clean.equals("MIDCPNIFTY") || clean.equals("NIFTY MID SELECT") || clean.equals("NIFTY MIDCAP 50")) {
                    instrumentKey = "NSE_INDEX|NIFTY MID SELECT";
                } else if (clean.equals("SENSEX") || clean.equals("BSE:SENSEX") || clean.equals("BSESENSEX")) {
                    instrumentKey = "BSE_INDEX|SENSEX";
                } else if (clean.equals("BANKEX") || clean.equals("BSE:BANKEX") || clean.equals("BSEBANKEX")) {
                    instrumentKey = "BSE_INDEX|BANKEX";
                } else {
                    instrumentKey = "NSE_EQ|" + clean;
                }
            }

            String formattedExpiry = null;
            if (expiryDate != null) {
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd");
                formattedExpiry = sdf.format(expiryDate);
            }

            java.util.TreeSet<String> expiries = new java.util.TreeSet<>();
            Double resolvedLotSize = null;

            final String initialExpiry = formattedExpiry;
            final String targetKey = instrumentKey;

            // Step 2: Parallel Async Execution — Fetch Option Contracts (expiries & lot size) concurrently
            java.util.concurrent.CompletableFuture<String> contractFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return upstoxApiService.getOptionContracts(targetKey);
                } catch (Exception ex) {
                    log.warn("getOptionChain", "Failed to fetch option contract expiries: " + ex.getMessage());
                    return null;
                }
            });

            // Step 3: Parallel Async Execution — Fetch Option Chain concurrently if target expiry is known
            java.util.concurrent.CompletableFuture<String> chainFuture = (initialExpiry != null)
                    ? java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return upstoxApiService.getOptionChain(targetKey, initialExpiry);
                        } catch (Exception ex) {
                            log.warn("getOptionChain", "Failed to fetch option chain: " + ex.getMessage());
                            return null;
                        }
                    })
                    : null;

            String contractJson = contractFuture.join();
            if (contractJson != null && !contractJson.isEmpty()) {
                try {
                    com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                    com.fasterxml.jackson.databind.JsonNode cRoot = mapper.readTree(contractJson);
                    com.fasterxml.jackson.databind.JsonNode cData = cRoot.get("data");
                    if (cData != null && cData.isArray()) {
                        for (com.fasterxml.jackson.databind.JsonNode cn : cData) {
                            if (cn.has("expiry") && !cn.get("expiry").isNull()) {
                                expiries.add(cn.get("expiry").asText());
                            }
                            if (resolvedLotSize == null && cn.has("lot_size") && !cn.get("lot_size").isNull()) {
                                resolvedLotSize = cn.get("lot_size").asDouble();
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.warn("getOptionChain", "Failed to parse option contract expiries: " + ex.getMessage());
                }
            }

            if (formattedExpiry == null && !expiries.isEmpty()) {
                formattedExpiry = expiries.first();
                log.info("getOptionChain", "Auto-resolved nearest expiry date: " + formattedExpiry + " for symbol: " + underlyingSymbol);
            }

            // Fallback for Equity stocks if primary instrument key (e.g., ISIN-based) returned no contract expiries
            if (formattedExpiry == null && instrumentKey != null && !instrumentKey.startsWith("NSE_INDEX")) {
                List<String> altKeys = List.of(
                    "NSE_FO|" + underlyingSymbol.toUpperCase().trim(),
                    "NSE_EQ|" + underlyingSymbol.toUpperCase().trim()
                );
                for (String altKey : altKeys) {
                    if (!altKey.equals(instrumentKey)) {
                        log.info("getOptionChain", "Attempting fallback contract lookup using alt key: " + altKey);
                        try {
                            String altContractJson = upstoxApiService.getOptionContracts(altKey);
                            if (altContractJson != null && !altContractJson.isEmpty()) {
                                com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                                com.fasterxml.jackson.databind.JsonNode cRoot = mapper.readTree(altContractJson);
                                com.fasterxml.jackson.databind.JsonNode cData = cRoot.get("data");
                                if (cData != null && cData.isArray()) {
                                    for (com.fasterxml.jackson.databind.JsonNode cn : cData) {
                                        if (cn.has("expiry") && !cn.get("expiry").isNull()) {
                                            expiries.add(cn.get("expiry").asText());
                                        }
                                        if (resolvedLotSize == null && cn.has("lot_size") && !cn.get("lot_size").isNull()) {
                                            resolvedLotSize = cn.get("lot_size").asDouble();
                                        }
                                    }
                                }
                            }
                        } catch (Exception ex) {
                            log.warn("getOptionChain", "Fallback contract lookup failed for alt key: " + altKey + ", error: " + ex.getMessage());
                        }
                        if (!expiries.isEmpty()) {
                            formattedExpiry = expiries.first();
                            instrumentKey = altKey;
                            log.info("getOptionChain", "Resolved expiry date via alt key: " + altKey + " -> " + formattedExpiry);
                            break;
                        }
                    }
                }
            }

            // Guard: If no valid expiry date could be resolved, return an empty mutable map cleanly instead of throwing 400/500
            if (formattedExpiry == null) {
                log.warn("getOptionChain", "No active option contract expiries found for symbol: " + underlyingSymbol);
                return new HashMap<>();
            }

            String rawJson = null;
            if (chainFuture != null && formattedExpiry.equals(initialExpiry)) {
                rawJson = chainFuture.join();
            } else {
                rawJson = upstoxApiService.getOptionChain(instrumentKey, formattedExpiry);
            }
            if (rawJson == null || rawJson.trim().isEmpty()) {
                return new HashMap<>();
            }

            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode rootNode = mapper.readTree(rawJson);
            com.fasterxml.jackson.databind.JsonNode dataArray = rootNode.get("data");

            if (dataArray == null || !dataArray.isArray() || dataArray.isEmpty()) {
                log.warn("getOptionChain", "Empty data array in Upstox option chain response for symbol: " + underlyingSymbol);
                return new HashMap<>();
            }

            String resolvedExpiry = formattedExpiry;
            Double spotPrice = null;
            List<Map<String, Object>> strikesList = new ArrayList<>();

            for (com.fasterxml.jackson.databind.JsonNode node : dataArray) {
                if (resolvedExpiry == null && node.has("expiry")) {
                    resolvedExpiry = node.get("expiry").asText();
                }
                if (spotPrice == null && node.has("underlying_spot_price")) {
                    spotPrice = node.get("underlying_spot_price").asDouble();
                }

                Map<String, Object> strikeMap = new HashMap<>();
                double strikePrice = node.has("strike_price") ? node.get("strike_price").asDouble() : 0.0;
                strikeMap.put("strikePrice", strikePrice);

                if (node.has("pcr")) {
                    strikeMap.put("pcr", node.get("pcr").asDouble());
                }

                // Map Call Option — dynamic extraction via DynamicJsonMapper
                if (node.has("call_options") && !node.get("call_options").isNull()) {
                    com.fasterxml.jackson.databind.JsonNode callNode = node.get("call_options");
                    Map<String, Object> callMap = new HashMap<>();
                    if (callNode.has("instrument_key")) {
                        callMap.put("instrumentKey", callNode.get("instrument_key").asText());
                    }
                    if (callNode.has("market_data")) {
                        com.am.marketdata.provider.common.DynamicJsonMapper.extractToMap(
                                callNode.get("market_data"), callMap,
                                UPSTOX_OPTION_ALIASES, UPSTOX_OPTION_EXCLUDES, UPSTOX_CORE_DOUBLE_TYPES);
                    }
                    if (callNode.has("option_greeks")) {
                        Map<String, Object> greeksMap = new HashMap<>();
                        com.am.marketdata.provider.common.DynamicJsonMapper.extractToMap(
                                callNode.get("option_greeks"), greeksMap,
                                UPSTOX_OPTION_ALIASES, UPSTOX_OPTION_EXCLUDES, UPSTOX_CORE_DOUBLE_TYPES);
                        callMap.put("greeks", greeksMap);
                    }
                    strikeMap.put("call", callMap);
                }

                // Map Put Option — dynamic extraction via DynamicJsonMapper
                if (node.has("put_options") && !node.get("put_options").isNull()) {
                    com.fasterxml.jackson.databind.JsonNode putNode = node.get("put_options");
                    Map<String, Object> putMap = new HashMap<>();
                    if (putNode.has("instrument_key")) {
                        putMap.put("instrumentKey", putNode.get("instrument_key").asText());
                    }
                    if (putNode.has("market_data")) {
                        com.am.marketdata.provider.common.DynamicJsonMapper.extractToMap(
                                putNode.get("market_data"), putMap,
                                UPSTOX_OPTION_ALIASES, UPSTOX_OPTION_EXCLUDES, UPSTOX_CORE_DOUBLE_TYPES);
                    }
                    if (putNode.has("option_greeks")) {
                        Map<String, Object> greeksMap = new HashMap<>();
                        com.am.marketdata.provider.common.DynamicJsonMapper.extractToMap(
                                putNode.get("option_greeks"), greeksMap,
                                UPSTOX_OPTION_ALIASES, UPSTOX_OPTION_EXCLUDES, UPSTOX_CORE_DOUBLE_TYPES);
                        putMap.put("greeks", greeksMap);
                    }
                    strikeMap.put("put", putMap);
                }

                strikesList.add(strikeMap);
            }

            Map<String, Object> response = new HashMap<>();
            response.put("underlying", underlyingSymbol.toUpperCase());
            response.put("underlyingKey", instrumentKey);
            response.put("lotSize", resolvedLotSize);
            // Preserve null instead of silently defaulting to 0.0 — consumers must handle
            // null gracefully (shows 'price unavailable' instead of a misleading ₹0.00).
            response.put("underlyingLtp", spotPrice);
            response.put("expiry", resolvedExpiry);
            response.put("expiries", new ArrayList<>(expiries));
            response.put("timestamp", System.currentTimeMillis() / 1000);
            response.put("isStale", false);
            response.put("strikes", strikesList);

            return response;
        } catch (Exception e) {
            log.error("getOptionChain", "Failed to fetch/parse option chain for symbol: " + underlyingSymbol + ", error: " + e.getMessage(), e);
            throw new RuntimeException("Failed to fetch option chain: " + e.getMessage(), e);
        }
    }

    @Override
    public String getProviderName() {
        return "upstox";
    }
}
