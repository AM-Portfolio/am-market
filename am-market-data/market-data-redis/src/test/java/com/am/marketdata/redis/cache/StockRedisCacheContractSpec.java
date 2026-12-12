package com.am.marketdata.redis.cache;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StockRedisCacheContractSpec {

    @Test
    void rejectsInvalidSetExArgumentsBeforePipelineQueueing() {
        assertFalse(StockRedisCache.isValidSetExCommand(null, new byte[] {1}, 60));
        assertFalse(StockRedisCache.isValidSetExCommand(new byte[] {1}, new byte[] {1}, 0));
        assertFalse(StockRedisCache.isValidSetExCommand(new byte[] {1}, new byte[0], 60));
    }

    @Test
    void acceptsOnlyNonEmptyKeyValueAndPositiveTtl() {
        assertTrue(StockRedisCache.isValidSetExCommand(
                "stock:intraday:TCS:1D:2026-12-12".getBytes(),
                "[]".getBytes(),
                3600));
    }
}
