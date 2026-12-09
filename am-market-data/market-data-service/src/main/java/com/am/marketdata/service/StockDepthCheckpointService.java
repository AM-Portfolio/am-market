package com.am.marketdata.service;

import com.am.common.investment.persistence.config.InfluxDBConfig;
import com.am.marketdata.common.model.OHLCQuote;
import com.am.marketdata.common.model.QuoteDepth;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.influxdb.client.InfluxDBClient;
import com.influxdb.client.domain.WritePrecision;
import com.influxdb.client.write.Point;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class StockDepthCheckpointService {
    private static final String MEASUREMENT = "stock_depth_snapshot";

    private final ObjectProvider<InfluxDBClient> influxClient;
    private final ObjectProvider<InfluxDBConfig> influxConfig;
    private final ObjectMapper objectMapper;
    private final Map<String, Snapshot> pending = new ConcurrentHashMap<>();
    private final Map<String, Snapshot> saved = new ConcurrentHashMap<>();

    public void capture(String symbol, OHLCQuote quote) {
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
}
