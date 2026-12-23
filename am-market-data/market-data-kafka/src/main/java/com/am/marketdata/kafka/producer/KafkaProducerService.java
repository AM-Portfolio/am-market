package com.am.marketdata.kafka.producer;

import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Service;

import com.am.marketdata.common.model.OHLCQuote;
import com.am.marketdata.common.model.events.DerivativePriceUpdateEvent;
import com.am.common.investment.model.equity.EquityPrice;
import com.am.common.investment.model.equity.MarketIndexIndices;
import com.am.common.investment.model.events.StockInsidicesEventData;
import com.am.marketdata.kafka.config.KafkaProperties;
import com.am.common.investment.model.events.EquityPriceUpdateEvent;
import com.am.common.investment.model.events.MarketIndexIndicesPriceUpdateEvent;
import com.am.common.investment.model.events.StockIndicesPriceUpdateEvent;

@Service
@RequiredArgsConstructor
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = false)
public class KafkaProducerService {

        private static final Logger log = LoggerFactory.getLogger(KafkaProducerService.class);

        private final BaseKafkaProducer<EquityPriceUpdateEvent> equityProducer;
        private final BaseKafkaProducer<DerivativePriceUpdateEvent> derivativeProducer;
        private final BaseKafkaProducer<StockIndicesPriceUpdateEvent> stockIndicesProducer;
        private final BaseKafkaProducer<MarketIndexIndicesPriceUpdateEvent> indicesProducer;
        private final KafkaProperties kafkaProperties;

        public void sendEquityPriceUpdates(List<EquityPrice> equityPrices) {
                if (equityPrices == null || equityPrices.isEmpty()) {
                        log.debug("Skipping empty equity price update event");
                        return;
                }
                var event = EquityPriceUpdateEvent.builder()
                                .eventType("EQUITY_PRICE_UPDATE")
                                .timestamp(LocalDateTime.now())
                                .equityPrices(equityPrices)
                                .build();

                equityProducer.sendEvent(event, kafkaProperties.getTopics().getStockPrice(), event.getEventType(),
                                event.getTimestamp());
        }

        public void sendDerivativePriceUpdates(List<OHLCQuote> derivativePrices) {
                if (derivativePrices == null || derivativePrices.isEmpty()) {
                        log.debug("Skipping empty derivative price update event");
                        return;
                }
                var event = DerivativePriceUpdateEvent.builder()
                                .eventType("DERIVATIVE_PRICE_UPDATE")
                                .timestamp(LocalDateTime.now())
                                .derivativePrices(derivativePrices)
                                .build();

                String topic = kafkaProperties.getTopics().getDerivativePrice();
                if (topic == null || topic.isBlank()) {
                        // am-gateway's KafkaRelayService listens on am-stock-price-update (KafkaTopics.STOCK_UPDATE)
                        // and reads the separate `derivativePrices` JSON array, routing each item to /topic/fno/{instrumentKey}.
                        // Use stockPrice (or am-stock-price-update) when derivativePrice is not explicitly configured.
                        String stockTopic = kafkaProperties.getTopics().getStockPrice();
                        topic = (stockTopic != null && !stockTopic.isBlank()) ? stockTopic : "am-stock-price-update";
                        log.info("Derivative price topic not explicitly set; publishing {} derivative quotes to {} (derivativePrices envelope)",
                                        derivativePrices.size(), topic);
                }
                derivativeProducer.sendEvent(event, topic, event.getEventType(), event.getTimestamp());
        }

        public void sendStockIndicesUpdate(StockInsidicesEventData stockIndice) {
                var event = StockIndicesPriceUpdateEvent.builder()
                                .eventType("STOCK_INDICES_PRICE_UPDATE")
                                .timestamp(LocalDateTime.now())
                                .stockIndices(stockIndice)
                                .build();

                stockIndicesProducer.sendEvent(event, kafkaProperties.getTopics().getStockIndices(),
                                event.getEventType(),
                                event.getTimestamp());
        }

        public void sendIndicesUpdate(List<MarketIndexIndices> marketIndexIndices) {
                var event = MarketIndexIndicesPriceUpdateEvent.builder()
                                .eventType("MARKET_INDICES_PRICE_UPDATE")
                                .timestamp(LocalDateTime.now())
                                .marketIndices(marketIndexIndices)
                                .build();

                indicesProducer.sendEvent(event, kafkaProperties.getTopics().getNseIndices(), event.getEventType(),
                                event.getTimestamp());
        }
}
