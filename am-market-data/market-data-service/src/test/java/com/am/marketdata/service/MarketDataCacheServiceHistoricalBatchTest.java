package com.am.marketdata.service;

import com.am.common.investment.model.historical.HistoricalData;
import com.am.common.investment.model.historical.OHLCVTPoint;
import com.am.marketdata.common.model.TimeFrame;
import com.am.marketdata.common.model.OHLCQuote;
import com.marketdata.common.MarketDataProvider;
import com.am.marketdata.redis.model.StockBars;
import com.am.marketdata.redis.service.StockCacheService;
import com.am.marketdata.service.model.PreviousCloseDocument;
import com.am.marketdata.service.repo.PreviousCloseRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.DayOfWeek;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;

class MarketDataCacheServiceHistoricalBatchTest {

    private static LocalDate quoteSessionWithoutCalendar() {
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
        LocalDate date = now.toLocalDate();
        if (now.toLocalTime().isBefore(LocalTime.of(9, 15))) {
            date = date.minusDays(1);
        }
        while (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY) {
            date = date.minusDays(1);
        }
        return date;
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolvesSessionDatedClosesWithOneRedisReadAndMatchesScalarResults() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        String today = quoteSessionWithoutCalendar().toString();
        List<String> keys = List.of(
                "market:prev-close:NSE:TCS", "market:prev-close-date:NSE:TCS", "market:latest-price:NSE:TCS",
                "market:prev-close:BSE:TCS", "market:prev-close-date:BSE:TCS", "market:latest-price:BSE:TCS",
                "market:prev-close:TCS", "market:prev-close-date:TCS", "market:latest-price:TCS",
                "market:prev-close:NSE:INFY", "market:prev-close-date:NSE:INFY", "market:latest-price:NSE:INFY",
                "market:prev-close:BSE:INFY", "market:prev-close-date:BSE:INFY", "market:latest-price:BSE:INFY",
                "market:prev-close:INFY", "market:prev-close-date:INFY", "market:latest-price:INFY");
        when(values.multiGet(keys)).thenReturn(Arrays.asList(
                null, null, null,
                null, null, null,
                "2400", today, null,
                null, null, null,
                null, null, null,
                "1500", today, null));
        MarketDataCacheService cache = new MarketDataCacheService(
                mock(StockCacheService.class), new ObjectMapper(), redis, null, null, null);

        assertEquals(Map.of("NSE:TCS", 2400.0, "INFY", 1500.0),
                cache.getPreviousCloses(List.of("NSE:TCS", "INFY")));
        assertEquals(2400.0, cache.getPreviousClose("NSE:TCS"));
        assertEquals(1500.0, cache.getPreviousClose("INFY"));
        assertEquals(Map.of("NSE:TCS", 2400.0, "INFY", 1500.0),
                cache.getPreviousCloses(List.of("NSE:TCS", "INFY")));
        verify(values).multiGet(keys);
        verifyNoMoreInteractions(values);
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchesMongoFallbackWhenRedisFailsAndRejectsStaleDocuments() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.multiGet(anyList())).thenThrow(new IllegalStateException("Redis unavailable"));
        PreviousCloseRepository repository = mock(PreviousCloseRepository.class);
        LocalDate session = quoteSessionWithoutCalendar();
        when(repository.findAllById(List.of("TCS", "INFY"))).thenReturn(List.of(
                PreviousCloseDocument.builder().symbol("TCS").tradeDate(session.toString())
                        .previousClose(2400.0).build(),
                PreviousCloseDocument.builder().symbol("INFY").tradeDate(session.minusDays(1).toString())
                        .previousClose(1500.0).build()));
        MarketDataCacheService cache = new MarketDataCacheService(
                mock(StockCacheService.class), new ObjectMapper(), redis, repository, null, null);

        assertEquals(Map.of("TCS", 2400.0), cache.getPreviousCloses(List.of("TCS", "INFY")));
        verify(repository).findAllById(List.of("TCS", "INFY"));
        verifyNoMoreInteractions(repository);
    }

    @Test
    void usesOneDatedBaselineReadForIndexAliasesDuringAStreamBurst() {
        @SuppressWarnings("unchecked")
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        String today = quoteSessionWithoutCalendar().toString();
        when(values.multiGet(anyList())).thenReturn(Arrays.asList("24000.0", today));
        MarketDataCacheService cache = new MarketDataCacheService(
                mock(StockCacheService.class), new ObjectMapper(), redis, null, null, null);

        assertEquals(24000.0, cache.getPreviousClose("NSE_INDEX|Nifty 500"));
        assertEquals(24000.0, cache.getPreviousClose("NIFTY 500"));
        verify(values, times(1)).multiGet(anyList());
    }

    @Test
    void doesNotUseMongoBaselineFromBeforeExpectedSession() {
        @SuppressWarnings("unchecked")
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        PreviousCloseRepository repository = mock(PreviousCloseRepository.class);
        when(repository.findById("TCS")).thenReturn(Optional.of(PreviousCloseDocument.builder()
                .symbol("TCS")
                .previousClose(24000.0)
                .tradeDate(quoteSessionWithoutCalendar().minusDays(1).toString())
                .build()));
        MarketDataCacheService cache = new MarketDataCacheService(
                mock(StockCacheService.class), new ObjectMapper(), redis, repository, null, null);

        assertNull(cache.getPreviousClose("TCS"));
    }

    @Test
    void providerFallbackRunsOnceThenUsesTheHotSessionBaseline() {
        @SuppressWarnings("unchecked")
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.multiGet(anyList())).thenReturn(Arrays.asList(null, null));
        when(values.get(anyString())).thenReturn(null);
        MarketDataProvider provider = mock(MarketDataProvider.class);
        when(provider.getOHLC(anyList(), eq(TimeFrame.DAY))).thenReturn(Map.of(
                "TCS", OHLCQuote.builder().lastPrice(2450.0).previousClose(2400.0).build()));
        MarketDataCacheService cache = new MarketDataCacheService(
                mock(StockCacheService.class), new ObjectMapper(), redis, null, null, null);
        ReflectionTestUtils.setField(cache, "upstoxMarketDataProvider", provider);

        assertEquals(2400.0, cache.getPreviousClose("TCS"));
        assertEquals(2400.0, cache.getPreviousClose("TCS"));
        verify(provider, times(1)).getOHLC(anyList(), eq(TimeFrame.DAY));
    }

    @Test
    void convertsMultipleSymbolsAndSubmitsOneHistoricalRedisBatch() {
        StockCacheService stockCacheService = mock(StockCacheService.class);
        when(stockCacheService.cacheHistoricalDataBatch(anyList())).thenReturn(true);
        MarketDataCacheService cacheService = new MarketDataCacheService(
                stockCacheService, new ObjectMapper(), null, null, null, null);

        HistoricalData history = HistoricalData.builder()
                .dataPoints(List.of(OHLCVTPoint.builder()
                        .time(LocalDateTime.of(2026, 10, 21, 0, 0))
                        .open(100.0).high(105.0).low(99.0).close(103.0).volume(1000L)
                        .build()))
                .build();

        cacheService.cacheHistoricalDataBatch(Map.of("TCS", history, "INFY", history), TimeFrame.DAY);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<StockBars>> captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(stockCacheService, times(1)).cacheHistoricalDataBatch(captor.capture());
        List<StockBars> cached = captor.getValue();
        assertEquals(2, cached.size());
        assertEquals("1D", cached.get(0).getInterval());
        assertEquals(1, cached.get(0).getBars().size());
    }

    @Test
    void skipsEmptyHistoryWithoutCallingRedis() {
        StockCacheService stockCacheService = mock(StockCacheService.class);
        MarketDataCacheService cacheService = new MarketDataCacheService(
                stockCacheService, new ObjectMapper(), null, null, null, null);

        cacheService.cacheHistoricalDataBatch(Map.of("TCS", HistoricalData.builder().dataPoints(List.of()).build()),
                TimeFrame.DAY);

        verifyNoInteractions(stockCacheService);
    }

    @Test
    void splitsLargeHistoryResponsesIntoBoundedFiftySymbolPipelines() {
        StockCacheService stockCacheService = mock(StockCacheService.class);
        when(stockCacheService.cacheHistoricalDataBatch(anyList())).thenReturn(true);
        MarketDataCacheService cacheService = new MarketDataCacheService(
                stockCacheService, new ObjectMapper(), null, null, null, null);
        HistoricalData history = HistoricalData.builder()
                .dataPoints(List.of(OHLCVTPoint.builder()
                        .time(LocalDateTime.of(2026, 10, 21, 0, 0))
                        .open(100.0).high(105.0).low(99.0).close(103.0).volume(1000L)
                        .build()))
                .build();
        Map<String, HistoricalData> response = IntStream.range(0, 51)
                .boxed()
                .collect(Collectors.toMap(i -> "S" + i, i -> history));

        cacheService.cacheHistoricalDataBatch(response, TimeFrame.DAY);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<StockBars>> captor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(stockCacheService, times(2)).cacheHistoricalDataBatch(captor.capture());
        assertEquals(50, captor.getAllValues().get(0).size());
        assertEquals(1, captor.getAllValues().get(1).size());
    }
}
