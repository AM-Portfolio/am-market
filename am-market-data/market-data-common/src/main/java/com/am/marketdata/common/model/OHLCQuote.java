package com.am.marketdata.common.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class OHLCQuote {

    private double lastPrice;

    private OHLC ohlc;

    private double previousClose;

    // Optional real-time details. Older providers and Redis entries may omit them.
    private Double change;
    private Double changePercent;
    private Long volume;
    private Double averagePrice;
    private Double totalBuyQuantity;
    private Double totalSellQuantity;
    private Double lowerCircuitLimit;
    private Double upperCircuitLimit;
    private Long oi;
    private Long oiDayHigh;
    private Long oiDayLow;
    private QuoteDepth marketDepth;
    private Instant marketDepthTimestamp;
    private Boolean marketDepthLive;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String depthInstrumentKey;
    private Instant quoteTimestamp;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.time.LocalDateTime barTime;
    private LocalDate quoteTradeDate;

    /** Optional derivative identity/metrics; absent for legacy equity/index quotes. */
    private String instrumentKey;
    private String segment;
    private String underlying;
    private String expiry;
    private Double strike;
    private String optionType;
    private Long previousOi;
    private Long lastTradedQuantity;
    private Map<String, Double> greeks;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OHLC {
        private double high;
        private double low;
        private double close;
        private double open;

    }

}
