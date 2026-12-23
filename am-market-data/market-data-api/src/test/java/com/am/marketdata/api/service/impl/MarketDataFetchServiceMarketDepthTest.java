package com.am.marketdata.api.service.impl;

import com.am.common.investment.service.StockIndicesMarketDataService;
import com.am.marketdata.api.util.InstrumentUtils;
import com.am.marketdata.common.model.OHLCQuote;
import com.am.marketdata.common.model.QuoteDepth;
import com.am.marketdata.service.MarketDataService;
import com.am.marketdata.service.MarketHoursService;
import com.am.marketdata.service.calendar.MarketCalendarService;
import com.am.observability.flow.FlowLogger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketDataFetchServiceMarketDepthTest {

    private MarketHoursService marketHoursService;
    private MarketDataFetchServiceImpl service;

    @BeforeEach
    void setUp() {
        marketHoursService = mock(MarketHoursService.class);
        service = new MarketDataFetchServiceImpl(
                mock(FlowLogger.class),
                mock(MarketDataService.class),
                mock(StockIndicesMarketDataService.class),
                mock(InstrumentUtils.class),
                marketHoursService,
                mock(MarketCalendarService.class)
        );
    }

    @Test
    void keepsLastDepthSnapshotAfterMarketCloseAndMarksItNonLive() throws Exception {
        when(marketHoursService.isMarketOpen()).thenReturn(false);
        OHLCQuote quote = quoteWithDepth(null);
        quote.setQuoteTimestamp(Instant.now().minusSeconds(3600));

        removeStaleMarketDepth(Map.of("NSE:TCS", quote));

        assertNotNull(quote.getMarketDepth(), "last known depth must remain available off-hours");
        assertFalse(quote.getMarketDepthLive(), "off-hours depth must not be advertised as live");
    }

    @Test
    void removesUnstampedStaleDepthDuringMarketHours() throws Exception {
        when(marketHoursService.isMarketOpen()).thenReturn(true);
        OHLCQuote quote = quoteWithDepth(null);
        quote.setQuoteTimestamp(Instant.now().minusSeconds(3600));

        removeStaleMarketDepth(Map.of("NSE:TCS", quote));

        assertNull(quote.getMarketDepth());
        assertNull(quote.getMarketDepthLive());
    }

    private OHLCQuote quoteWithDepth(Instant timestamp) {
        return OHLCQuote.builder()
                .marketDepth(QuoteDepth.builder().buy(List.of()).sell(List.of()).build())
                .marketDepthTimestamp(timestamp)
                .quoteTimestamp(timestamp)
                .build();
    }

    @SuppressWarnings("unchecked")
    private void removeStaleMarketDepth(Map<String, OHLCQuote> quotes) throws Exception {
        Method method = MarketDataFetchServiceImpl.class
                .getDeclaredMethod("removeStaleMarketDepth", Map.class);
        method.setAccessible(true);
        method.invoke(service, quotes);
    }
}
