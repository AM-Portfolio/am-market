package com.am.marketdata.common.model.events;

import com.am.marketdata.common.model.OHLCQuote;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DerivativePriceUpdateEvent {
    private String eventType;
    private LocalDateTime timestamp;
    private List<OHLCQuote> derivativePrices;
}
