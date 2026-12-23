package com.am.marketdata.service.util;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HistoricalDataRetrieverBoundaryTest {

    @Test
    void acceptsNextTradingDayWhenRequestedStartIsNonTradingBoundary() {
        assertFalse(HistoricalDataRetriever.isMissingDailyStart(
                LocalDate.of(2023, 12, 26), LocalDate.of(2023, 12, 25)));
    }

    @Test
    void rejectsDailyCacheWhenFirstCandleIsBeyondBoundaryTolerance() {
        assertTrue(HistoricalDataRetriever.isMissingDailyStart(
                LocalDate.of(2024, 1, 5), LocalDate.of(2023, 12, 25)));
    }
}
