package com.am.marketdata.watchlist.service;

import com.am.marketdata.watchlist.dto.WatchlistCheckStatusDto;
import com.am.marketdata.watchlist.dto.WatchlistDto;
import com.am.marketdata.watchlist.dto.WatchlistItemDto;
import com.am.marketdata.watchlist.entity.Watchlist;
import com.am.marketdata.watchlist.entity.WatchlistItem;
import com.am.marketdata.watchlist.repository.WatchlistItemRepository;
import com.am.marketdata.watchlist.repository.WatchlistRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Unit tests for watchlist limits, canonical symbols, and default guards. */
@ExtendWith(MockitoExtension.class)
class WatchlistServiceTest {
    @Mock private WatchlistRepository watchlistRepository;
    @Mock private WatchlistItemRepository watchlistItemRepository;
    @Mock private MongoTemplate mongoTemplate;

    private WatchlistService watchlistService;
    private final String userId = "user-123";

    @BeforeEach
    void setUp() {
        watchlistService = new WatchlistService(watchlistRepository, watchlistItemRepository, mongoTemplate, null,
                "market:active-symbols", WatchlistService.DEFAULT_MAX_WATCHLISTS_PER_USER,
                WatchlistService.DEFAULT_MAX_STOCKS_PER_WATCHLIST, WatchlistService.DEFAULT_WATCHLIST_NAME);
    }

    @Test
    @DisplayName("Existing default is returned without another insert")
    void existingDefault() {
        Watchlist existing = defaultWatchlist("default-wl-id");
        when(watchlistRepository.findByUserIdAndIsDefaultTrueOrderByCreatedAtAsc(userId)).thenReturn(List.of(existing));
        assertSame(existing, watchlistService.getOrCreateDefaultWatchlist(userId));
        verifyNoInteractions(mongoTemplate);
    }

    @Test
    @DisplayName("Missing default is created with one atomic upsert")
    void atomicDefaultUpsert() {
        Watchlist created = defaultWatchlist("default-wl-id");
        when(watchlistRepository.findByUserIdAndIsDefaultTrueOrderByCreatedAtAsc(userId)).thenReturn(List.of());
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(Watchlist.class))).thenReturn(created);
        assertSame(created, watchlistService.getOrCreateDefaultWatchlist(userId));
        verify(mongoTemplate).findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(Watchlist.class));
    }

    @Test
    @DisplayName("Duplicate-key race is recovered by re-reading the winner")
    void duplicateKeyRaceRecovery() {
        Watchlist winner = defaultWatchlist("winner");
        when(watchlistRepository.findByUserIdAndIsDefaultTrueOrderByCreatedAtAsc(userId)).thenReturn(List.of(), List.of(winner));
        when(mongoTemplate.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(Watchlist.class))).thenThrow(new DuplicateKeyException("race"));
        assertSame(winner, watchlistService.getOrCreateDefaultWatchlist(userId));
    }

    @Test
    @DisplayName("Legacy duplicates select the default with the most items")
    void duplicateDefaultCanonicalSelection() {
        Watchlist empty = defaultWatchlist("empty");
        Watchlist populated = defaultWatchlist("populated");
        when(watchlistRepository.findByUserIdAndIsDefaultTrueOrderByCreatedAtAsc(userId)).thenReturn(List.of(empty, populated));
        when(watchlistItemRepository.countByWatchlistId("empty")).thenReturn(0L);
        when(watchlistItemRepository.countByWatchlistId("populated")).thenReturn(2L);
        assertSame(populated, watchlistService.getOrCreateDefaultWatchlist(userId));
    }

    @Test
    void createWatchlistWithinLimit() {
        when(watchlistRepository.countByUserId(userId)).thenReturn(2L);
        when(watchlistRepository.existsByUserIdAndName(userId, "IT Giants")).thenReturn(false);
        when(watchlistRepository.save(any(Watchlist.class))).thenAnswer(inv -> { Watchlist w = inv.getArgument(0); w.setId("wl-it"); return w; });
        WatchlistDto dto = watchlistService.createWatchlist(userId, "IT Giants");
        assertEquals("IT Giants", dto.getName());
        assertFalse(dto.getIsDefault());
    }

    @Test
    void createWatchlistExceedsLimit() {
        when(watchlistRepository.countByUserId(userId)).thenReturn(5L);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> watchlistService.createWatchlist(userId, "6th Watchlist"));
        assertTrue(ex.getMessage().contains("Maximum limit of 5 watchlists reached"));
        verify(watchlistRepository, never()).save(any(Watchlist.class));
    }

    @Test
    void addStockWithinCapacity() {
        Watchlist list = defaultWatchlist("wl-1");
        when(watchlistRepository.findByUserIdAndId(userId, "wl-1")).thenReturn(Optional.of(list));
        when(watchlistItemRepository.countByWatchlistId("wl-1")).thenReturn(10L);
        when(watchlistItemRepository.existsByWatchlistIdAndSymbolAndExchange("wl-1", "TCS", "NSE")).thenReturn(false);
        when(watchlistItemRepository.save(any(WatchlistItem.class))).thenAnswer(inv -> { WatchlistItem i = inv.getArgument(0); i.setId("item-1"); return i; });
        assertEquals("TCS", watchlistService.addStockToWatchlist(userId, "wl-1", "TCS").getSymbol());
    }

    @Test
    void addSameSymbolDifferentExchanges() {
        Watchlist list = defaultWatchlist("wl-1");
        when(watchlistRepository.findByUserIdAndId(userId, "wl-1")).thenReturn(Optional.of(list));
        when(watchlistItemRepository.countByWatchlistId("wl-1")).thenReturn(1L);
        when(watchlistItemRepository.existsByWatchlistIdAndSymbolAndExchange("wl-1", "RELIANCE", "BSE")).thenReturn(false);
        when(watchlistItemRepository.save(any(WatchlistItem.class))).thenAnswer(inv -> inv.getArgument(0));
        assertEquals("BSE", watchlistService.addStockToWatchlist(userId, "wl-1", "RELIANCE", "BSE").getExchange());
    }

    @Test
    void duplicateSymbolOnSameExchangeIsRejectedBeforeSave() {
        Watchlist list = defaultWatchlist("wl-1");
        when(watchlistRepository.findByUserIdAndId(userId, "wl-1")).thenReturn(Optional.of(list));
        when(watchlistItemRepository.countByWatchlistId("wl-1")).thenReturn(1L);
        when(watchlistItemRepository.existsByWatchlistIdAndSymbolAndExchange("wl-1", "TCS", "NSE"))
                .thenReturn(true);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> watchlistService.addStockToWatchlist(userId, "wl-1", "NSE:TCS"));

        assertTrue(error.getMessage().contains("already in this watchlist"));
        verify(watchlistItemRepository, never()).save(any(WatchlistItem.class));
    }

    @Test
    void repeatedNsePrefixIsCanonicalized() {
        Watchlist list = defaultWatchlist("wl-1");
        when(watchlistRepository.findByUserIdAndId(userId, "wl-1")).thenReturn(Optional.of(list));
        when(watchlistItemRepository.countByWatchlistId("wl-1")).thenReturn(0L);
        when(watchlistItemRepository.existsByWatchlistIdAndSymbolAndExchange("wl-1", "IDEA", "NSE")).thenReturn(false);
        when(watchlistItemRepository.save(any(WatchlistItem.class))).thenAnswer(inv -> inv.getArgument(0));
        WatchlistItemDto dto = watchlistService.addStockToWatchlist(userId, "wl-1", "NSE:NSE:IDEA");
        assertEquals("IDEA", dto.getSymbol());
        assertEquals("NSE", dto.getExchange());
    }

    @Test
    void conflictingExchangeIsRejected() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> watchlistService.addStockToWatchlist(userId, "wl-1", "NSE:IDEA", "BSE"));
        assertTrue(exception.getMessage().contains("conflicts"));
        verifyNoInteractions(watchlistRepository, watchlistItemRepository);
    }

    @Test
    void addStockExceedsCapacity() {
        Watchlist list = defaultWatchlist("wl-1");
        when(watchlistRepository.findByUserIdAndId(userId, "wl-1")).thenReturn(Optional.of(list));
        when(watchlistItemRepository.countByWatchlistId("wl-1")).thenReturn(50L);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> watchlistService.addStockToWatchlist(userId, "wl-1", "INFY"));
        assertTrue(ex.getMessage().contains("maximum capacity of 50"));
        verify(watchlistItemRepository, never()).save(any(WatchlistItem.class));
    }

    @Test
    void checkSymbolAcrossWatchlists() {
        Watchlist defaultWl = defaultWatchlist("wl-default");
        Watchlist customWl = Watchlist.builder().id("wl-it").userId(userId).name("IT Giants").isDefault(false).build();
        when(watchlistRepository.findByUserIdAndIsDefaultTrueOrderByCreatedAtAsc(userId)).thenReturn(List.of(defaultWl));
        when(watchlistRepository.findByUserIdOrderByDisplayOrderAsc(userId)).thenReturn(List.of(defaultWl, customWl));
        when(watchlistItemRepository.existsByWatchlistIdAndSymbolAndExchange("wl-default", "TCS", "NSE")).thenReturn(true);
        when(watchlistItemRepository.existsByWatchlistIdAndSymbolAndExchange("wl-it", "TCS", "NSE")).thenReturn(false);
        List<WatchlistCheckStatusDto> statuses = watchlistService.checkSymbolAcrossWatchlists(userId, "TCS");
        assertEquals(2, statuses.size());
        assertTrue(statuses.get(0).getContainsSymbol());
        assertFalse(statuses.get(1).getContainsSymbol());
    }

    private Watchlist defaultWatchlist(String id) {
        return Watchlist.builder().id(id).userId(userId).name(WatchlistService.DEFAULT_WATCHLIST_NAME)
                .isDefault(true).createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now()).build();
    }
}
