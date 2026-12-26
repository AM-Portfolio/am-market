package com.am.marketdata.service;

import com.am.common.investment.persistence.config.InfluxDBConfig;
import com.am.marketdata.common.model.OHLCQuote;
import com.am.marketdata.common.model.QuoteDepth;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.influxdb.client.InfluxDBClient;
import com.influxdb.client.domain.WritePrecision;
import com.influxdb.client.write.Point;
import com.influxdb.query.FluxRecord;
import com.influxdb.query.FluxTable;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class StockDepthCheckpointService {
    private static final String MEASUREMENT = "stock_depth_snapshot";
    private static final Pattern SAFE_FLUX_VALUE = Pattern.compile("^[A-Za-z0-9 _./-]+$");

    private final ObjectProvider<InfluxDBClient> influxClient;
    private final ObjectProvider<InfluxDBConfig> influxConfig;
    private final ObjectMapper objectMapper;
    private final Map<String, Snapshot> pending = new ConcurrentHashMap<>();
    private final Map<String, Snapshot> saved = new ConcurrentHashMap<>();
    private final Map<String, FnoSnapshot> fnoPending = new ConcurrentHashMap<>();
    private final Map<String, FnoSnapshot> fnoSaved = new ConcurrentHashMap<>();

    public void capture(String symbol, OHLCQuote quote) {
        if (quote == null) return;
        captureFno(symbol, quote);
        String key = quote.getDepthInstrumentKey();
        if (key == null || !key.contains("_EQ|")
                || quote.getMarketDepthTimestamp() == null || quote.getMarketDepth() == null) {
            return;
        }

        Snapshot candidate = new Snapshot(symbol, quote.getLastPrice(), quote.getQuoteTimestamp(),
                quote.getVolume(), quote.getMarketDepth(), quote.getMarketDepthTimestamp());
        pending.merge(key, candidate, (current, incoming) ->
                incoming.depthTime().isAfter(current.depthTime()) ? incoming : current);
    }

    /** Captures the newest derivative tick without changing the equity/index path. */
    public void captureFno(String symbol, OHLCQuote quote) {
        if (quote == null || quote.getInstrumentKey() == null
                || !quote.getInstrumentKey().contains("_FO|")
                || quote.getQuoteTimestamp() == null) {
            return;
        }
        String key = quote.getInstrumentKey();
        FnoSnapshot snapshot = new FnoSnapshot(symbol, quote, Instant.now());
        fnoPending.merge(key, snapshot, (current, incoming) ->
                incoming.providerTimestamp().isAfter(current.providerTimestamp()) ? incoming : current);
    }

    @Scheduled(cron = "0 */5 * * * MON-FRI", zone = "Asia/Kolkata")
    public void flush() {
        if (pending.isEmpty()) return;
        InfluxDBClient client = influxClient.getIfAvailable();
        InfluxDBConfig config = influxConfig.getIfAvailable();
        if (client == null || config == null) return;

        Map<String, Snapshot> batch = new java.util.HashMap<>(pending);
        batch.entrySet().removeIf(entry -> {
            Snapshot previous = saved.get(entry.getKey());
            if (previous == null || !previous.sameValues(entry.getValue())) {
                return false;
            }
            pending.remove(entry.getKey(), entry.getValue());
            return true;
        });
        if (batch.isEmpty()) return;
        try {
            var points = new ArrayList<Point>(batch.size());
            for (var entry : batch.entrySet()) {
                Snapshot snapshot = entry.getValue();
                Point point = Point.measurement(MEASUREMENT)
                        .addTag("instrument_key", entry.getKey())
                        .addTag("symbol", snapshot.symbol())
                        .addField("last_price", snapshot.lastPrice())
                        .addField("depth", objectMapper.writeValueAsString(snapshot.depth()))
                        .time(snapshot.depthTime(), WritePrecision.NS);
                if (snapshot.priceTime() != null) {
                    point.addField("price_timestamp_ms", snapshot.priceTime().toEpochMilli());
                }
                if (snapshot.volume() != null) point.addField("traded_volume", snapshot.volume());
                points.add(point);
            }
            client.getWriteApiBlocking().writePoints(config.getBucket(), config.getOrg(), points);
            saved.putAll(batch);
            batch.forEach(pending::remove);
        } catch (Exception e) {
            log.warn("Failed to checkpoint {} stock depth snapshots", batch.size(), e);
        }
    }

    /** Writes one latest point per derivative instrument and UTC minute. */
    @Scheduled(cron = "0 * * * * MON-FRI", zone = "Asia/Kolkata")
    public void flushFno() {
        if (fnoPending.isEmpty()) return;
        InfluxDBClient client = influxClient.getIfAvailable();
        InfluxDBConfig config = influxConfig.getIfAvailable();
        if (client == null || config == null) return;

        Map<String, FnoSnapshot> batch = new java.util.HashMap<>(fnoPending);
        batch.entrySet().removeIf(entry -> {
            FnoSnapshot previous = fnoSaved.get(entry.getKey());
            if (previous == null || !previous.providerTimestamp().equals(entry.getValue().providerTimestamp())) {
                return false;
            }
            fnoPending.remove(entry.getKey(), entry.getValue());
            return true;
        });
        if (batch.isEmpty()) return;

        try {
            var points = new ArrayList<Point>(batch.size());
            Instant persistedAt = Instant.now();
            for (var entry : batch.entrySet()) {
                FnoSnapshot snapshot = entry.getValue();
                OHLCQuote quote = snapshot.quote();
                Point point = Point.measurement("fno_market_1m")
                        .addTag("instrument_key", entry.getKey())
                        .addTag("symbol", snapshot.symbol())
                        .addTag("segment", valueOrUnknown(quote.getSegment()))
                        .addTag("underlying", valueOrUnknown(quote.getUnderlying()))
                        .addTag("expiry", valueOrUnknown(quote.getExpiry()))
                        .addTag("strike", quote.getStrike() != null ? String.valueOf(quote.getStrike()) : "UNKNOWN")
                        .addTag("option_type", valueOrUnknown(quote.getOptionType()))
                        .time(snapshot.providerTimestamp().truncatedTo(ChronoUnit.MINUTES), WritePrecision.NS)
                        .addField("last_price", quote.getLastPrice())
                        .addField("provider_timestamp_ms", snapshot.providerTimestamp().toEpochMilli())
                        .addField("received_at_ms", snapshot.receivedAt().toEpochMilli())
                        .addField("persisted_at_ms", persistedAt.toEpochMilli());
                if (quote.getVolume() != null) point.addField("volume", quote.getVolume());
                if (quote.getOi() != null) point.addField("oi", quote.getOi());
                if (quote.getPreviousOi() != null) point.addField("previous_oi", quote.getPreviousOi());
                if (quote.getAveragePrice() != null) point.addField("average_price", quote.getAveragePrice());
                if (quote.getTotalBuyQuantity() != null) point.addField("tbq", quote.getTotalBuyQuantity());
                if (quote.getTotalSellQuantity() != null) point.addField("tsq", quote.getTotalSellQuantity());
                if (quote.getLowerCircuitLimit() != null) point.addField("lower_circuit_limit", quote.getLowerCircuitLimit());
                if (quote.getUpperCircuitLimit() != null) point.addField("upper_circuit_limit", quote.getUpperCircuitLimit());
                if (quote.getPreviousClose() > 0) point.addField("previous_close", quote.getPreviousClose());
                if (quote.getOhlc() != null) {
                    point.addField("open", quote.getOhlc().getOpen())
                            .addField("high", quote.getOhlc().getHigh())
                            .addField("low", quote.getOhlc().getLow())
                            .addField("close", quote.getOhlc().getClose());
                }
                if (quote.getMarketDepth() != null) {
                    point.addField("depth", objectMapper.writeValueAsString(quote.getMarketDepth()));
                }
                if (quote.getGreeks() != null) {
                    point.addField("greeks", objectMapper.writeValueAsString(quote.getGreeks()));
                }
                points.add(point);
            }
            client.getWriteApiBlocking().writePoints(config.getBucket(), config.getOrg(), points);
            fnoSaved.putAll(batch);
            batch.forEach(fnoPending::remove);
        } catch (Exception e) {
            log.warn("Failed to checkpoint {} F&O snapshots", batch.size(), e);
        }
    }

    private static String valueOrUnknown(String value) {
        return value == null || value.isBlank() ? "UNKNOWN" : value;
    }

    public Map<String, Object> getLatestOptionChainSnapshot(String underlyingSymbol, String formattedExpiry) {
        // Reject blank or unexpected characters before interpolating values into Flux.
        if (underlyingSymbol == null || underlyingSymbol.isBlank()
                || !SAFE_FLUX_VALUE.matcher(underlyingSymbol).matches()) {
            return java.util.Collections.emptyMap();
        }
        if (formattedExpiry != null && !formattedExpiry.isBlank()
                && !SAFE_FLUX_VALUE.matcher(formattedExpiry).matches()) {
            return java.util.Collections.emptyMap();
        }
        InfluxDBClient client = influxClient.getIfAvailable();
        InfluxDBConfig config = influxConfig.getIfAvailable();
        if (client == null || config == null || config.getBucket() == null || config.getOrg() == null) {
            return java.util.Collections.emptyMap();
        }

        try {
            StringBuilder flux = new StringBuilder();
            flux.append("from(bucket: \"").append(config.getBucket()).append("\") ");
            flux.append("|> range(start: -7d) ");
            flux.append("|> filter(fn: (r) => r._measurement == \"fno_market_1m\" and r.underlying == \"")
                    .append(underlyingSymbol).append("\") ");
            if (formattedExpiry != null && !formattedExpiry.isBlank()) {
                flux.append("|> filter(fn: (r) => r.expiry == \"")
                        .append(formattedExpiry).append("\") ");
            }
            flux.append("|> last()");

            java.util.List<FluxTable> tables = client.getQueryApi().query(flux.toString(), config.getOrg());
            if (tables == null || tables.isEmpty()) {
                return java.util.Collections.emptyMap();
            }

            Map<String, Map<String, Object>> byInstrument = new java.util.LinkedHashMap<>();
            for (FluxTable table : tables) {
                for (FluxRecord record : table.getRecords()) {
                    Object keyObj = record.getValueByKey("instrument_key");
                    String instrumentKey = keyObj != null ? keyObj.toString() : null;
                    if (instrumentKey == null || instrumentKey.isBlank()) {
                        continue;
                    }
                    Map<String, Object> row = byInstrument.computeIfAbsent(instrumentKey, k -> {
                        Map<String, Object> map = new java.util.LinkedHashMap<>();
                        map.put("instrumentKey", k);
                        map.put("underlying", record.getValueByKey("underlying"));
                        map.put("expiry", record.getValueByKey("expiry"));
                        map.put("strike", record.getValueByKey("strike"));
                        map.put("optionType", record.getValueByKey("option_type"));
                        return map;
                    });
                    if (record.getField() != null && record.getValue() != null) {
                        row.put(record.getField(), record.getValue());
                    }
                }
            }

            if (byInstrument.isEmpty()) {
                return java.util.Collections.emptyMap();
            }

            Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("underlying", underlyingSymbol);
            if (formattedExpiry != null) {
                result.put("expiry", formattedExpiry);
            }
            result.put("source", "fno_market_1m");
            result.put("contracts", new ArrayList<>(byInstrument.values()));
            return result;
        } catch (Exception e) {
            log.warn("Failed to query fno_market_1m fallback for underlying={}: {}", underlyingSymbol, e.getMessage());
            return java.util.Collections.emptyMap();
        }
    }

    private record Snapshot(String symbol, double lastPrice, Instant priceTime,
            Long volume, QuoteDepth depth, Instant depthTime) {
        private boolean sameValues(Snapshot candidate) {
            return depthTime.atZone(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate()
                    .equals(candidate.depthTime.atZone(java.time.ZoneId.of("Asia/Kolkata")).toLocalDate())
                    && Double.compare(lastPrice, candidate.lastPrice) == 0
                    && java.util.Objects.equals(volume, candidate.volume)
                    && depth.equals(candidate.depth);
        }
    }

    private record FnoSnapshot(String symbol, OHLCQuote quote, Instant receivedAt) {
        private Instant providerTimestamp() {
            return quote.getQuoteTimestamp();
        }
    }
}
