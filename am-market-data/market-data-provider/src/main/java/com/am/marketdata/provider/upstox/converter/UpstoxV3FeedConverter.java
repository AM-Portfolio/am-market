package com.am.marketdata.provider.upstox.converter;

import com.am.marketdata.common.model.OHLCQuote;
import com.am.marketdata.common.model.QuoteDepth;
import com.am.marketdata.common.model.QuoteDepthLevel;
import com.upstox.feeder.MarketUpdateV3;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.time.Instant;

/**
 * Converter to transform Upstox V3 messages to organization-level common model
 * (OHLCQuote).
 * Extracts LTP and OHLC from MarketUpdateV3.Feed objects.
 * 
 * IMPORTANT: Service layer should ONLY receive Map<String, OHLCQuote>, never
 * provider-specific models.
 */
@Slf4j
@Component
public class UpstoxV3FeedConverter {

    /**
     * Convert Upstox V3 message to common OHLCQuote map (organization-level model)
     * 
     * @param updateV3 Upstox V3 message
     * @return Map of instrumentKey -> OHLCQuote (common model)
     */
    public Map<String, OHLCQuote> convert(MarketUpdateV3 updateV3) {
        Map<String, OHLCQuote> results = new HashMap<>();

        if (updateV3 == null) {
            return results;
        }

        try {
            Map<String, MarketUpdateV3.Feed> feeds = updateV3.getFeeds();

            if (feeds == null || feeds.isEmpty()) {
                log.debug("No feeds in V3 message (might be market_info or heartbeat)");
                return results;
            }

            log.debug("Processing {} feeds from MarketUpdateV3", feeds.size());
            long currentTs = updateV3.getCurrentTs();
            Instant feedTimestamp = currentTs > 0 ? Instant.ofEpochMilli(currentTs) : null;

            // Extract data from each feed
            feeds.forEach((instrumentKey, feed) -> {
                try {
                    OHLCQuote quote = extractQuote(feed, instrumentKey, feedTimestamp);
                    if (quote != null && quote.getLastPrice() > 0) {
                        if (quote.getMarketDepthTimestamp() != null) quote.setDepthInstrumentKey(instrumentKey);
                        results.put(instrumentKey, quote);
                        log.debug("Extracted quote for {}: LTP={}", instrumentKey, quote.getLastPrice());
                    }
                } catch (Exception e) {
                    log.error("Error processing feed for key {}: {}", instrumentKey, e.getMessage());
                }
            });

        } catch (Exception e) {
            log.error("Error converting V3 to common OHLCQuote", e);
        }

        return results;
    }

    /**
     * Extract OHLCQuote from MarketUpdateV3.Feed
     * Structure: Feed -> fullFeed -> marketFF/indexFF -> ltpc -> ltp
     */
    private OHLCQuote extractQuote(MarketUpdateV3.Feed feed, String instrumentKey, Instant feedTimestamp) {
        if (feed == null) {
            return null;
        }

        OHLCQuote quote = new OHLCQuote();
        // Keep the provider instrument identity on the normalized quote.  The
        // display symbol is not unique for derivatives (multiple expiries and
        // strikes can share it), so downstream caches/relays must key by this
        // exact Upstox instrument key when it is available.
        quote.setInstrumentKey(instrumentKey);
        if (instrumentKey != null) {
            int separator = instrumentKey.indexOf('|');
            quote.setSegment(separator > 0 ? instrumentKey.substring(0, separator) : null);
        }

        try {
            // Upstox uses marketFF for equities and indexFF for indices. Both
            // expose the same LTPC/OHLC shape, so normalize them into one
            // organization-level quote before the provider-specific layer ends.
            MarketUpdateV3.FullFeed fullFeed = feed.getFullFeed();
            if (fullFeed == null) {
                return null;
            }

            MarketUpdateV3.LTPC ltpc = null;
            MarketUpdateV3.MarketOHLC marketOHLC = null;
            MarketUpdateV3.MarketLevel marketLevel = null;
            if (fullFeed.getMarketFF() != null) {
                MarketUpdateV3.MarketFullFeed marketFF = fullFeed.getMarketFF();
                ltpc = marketFF.getLtpc();
                marketOHLC = marketFF.getMarketOHLC();
                quote.setVolume(marketFF.getVtt());
                if (marketFF.getAtp() > 0) {
                    quote.setAveragePrice(marketFF.getAtp());
                }
                if (marketFF.getOi() > 0) {
                    quote.setOi(Math.round(marketFF.getOi()));
                }
                if (marketFF.getTbq() > 0) {
                    quote.setTotalBuyQuantity(marketFF.getTbq());
                }
                if (marketFF.getTsq() > 0) {
                    quote.setTotalSellQuantity(marketFF.getTsq());
                }
                MarketUpdateV3.OptionGreeks optionGreeks = marketFF.getOptionGreeks();
                if (optionGreeks != null) {
                    Map<String, Double> greeks = new HashMap<>();
                    greeks.put("delta", optionGreeks.getDelta());
                    greeks.put("theta", optionGreeks.getTheta());
                    greeks.put("gamma", optionGreeks.getGamma());
                    greeks.put("vega", optionGreeks.getVega());
                    greeks.put("rho", optionGreeks.getRho());
                    if (marketFF.getIv() > 0) {
                        greeks.put("iv", marketFF.getIv());
                    }
                    quote.setGreeks(greeks);
                }
                marketLevel = marketFF.getMarketLevel();
                if (feedTimestamp != null && marketLevel != null) {
                    QuoteDepth depth = readDepth(marketLevel.getBidAskQuote());
                    if (depth != null) {
                        quote.setMarketDepth(depth);
                        quote.setMarketDepthTimestamp(feedTimestamp);
                    }
                }
            } else if (fullFeed.getIndexFF() != null) {
                ltpc = fullFeed.getIndexFF().getLtpc();
                marketOHLC = fullFeed.getIndexFF().getMarketOHLC();
            }

            if (ltpc == null) {
                return null;
            }

            double ltp = ltpc.getLtp();
            if (ltp <= 0) {
                return null;
            }
            quote.setLastPrice(ltp);

            double cp = ltpc.getCp();
            if (cp > 0) {
                quote.setPreviousClose(cp);
            }
            if (ltpc.getLtt() > 0) {
                quote.setQuoteTimestamp(Instant.ofEpochMilli(ltpc.getLtt()));
            }

            if (marketLevel != null && marketLevel.getBidAskQuote() != null && !marketLevel.getBidAskQuote().isEmpty()) {
                List<QuoteDepthLevel> buy = new ArrayList<>();
                List<QuoteDepthLevel> sell = new ArrayList<>();
                for (MarketUpdateV3.Quote level : marketLevel.getBidAskQuote()) {
                    if (level == null) {
                        continue;
                    }
                    // A missing side is represented by zero values; never
                    // publish a synthetic zero-price order-book level.
                    if (level.getBidP() > 0) {
                        buy.add(QuoteDepthLevel.builder()
                                .price(level.getBidP())
                                .quantity(level.getBidQ())
                                .build());
                    }
                    if (level.getAskP() > 0) {
                        sell.add(QuoteDepthLevel.builder()
                                .price(level.getAskP())
                                .quantity(level.getAskQ())
                                .build());
                    }
                }
                if (!buy.isEmpty() || !sell.isEmpty()) {
                    quote.setMarketDepth(QuoteDepth.builder().buy(buy).sell(sell).build());
                    quote.setMarketDepthTimestamp(feedTimestamp);
                    quote.setDepthInstrumentKey(instrumentKey);
                }
            }

            // OHLC is optional in some LTPC/index updates. Keep the LTP quote
            // rather than dropping the entire update when OHLC is absent.
            if (marketOHLC != null && marketOHLC.getOhlc() != null && !marketOHLC.getOhlc().isEmpty()) {
                MarketUpdateV3.OHLC ohlc = marketOHLC.getOhlc().get(0);
                OHLCQuote.OHLC ohlcData = OHLCQuote.OHLC.builder()
                        .open(ohlc.getOpen())
                        .high(ohlc.getHigh())
                        .low(ohlc.getLow())
                        .close(ohlc.getClose())
                        .build();
                quote.setOhlc(ohlcData);
            }

        } catch (Exception e) {
            log.debug("Error extracting quote fields: {}", e.getMessage());
        }

        return quote;
    }

    private QuoteDepth readDepth(List<MarketUpdateV3.Quote> levels) {
        if (levels == null || levels.isEmpty()) {
            return null;
        }
        List<QuoteDepthLevel> bids = new ArrayList<>(5);
        List<QuoteDepthLevel> asks = new ArrayList<>(5);
        for (var level : levels) {
            if (level == null) {
                continue;
            }
            if (bids.size() < 5 && level.getBidQ() > 0 && validPrice(level.getBidP())) {
                bids.add(QuoteDepthLevel.builder().price(level.getBidP()).quantity(level.getBidQ()).build());
            }
            if (asks.size() < 5 && level.getAskQ() > 0 && validPrice(level.getAskP())) {
                asks.add(QuoteDepthLevel.builder().price(level.getAskP()).quantity(level.getAskQ()).build());
            }
        }
        return QuoteDepth.builder().buy(bids).sell(asks).build();
    }

    private boolean validPrice(double price) {
        return Double.isFinite(price) && price > 0;
    }
}
