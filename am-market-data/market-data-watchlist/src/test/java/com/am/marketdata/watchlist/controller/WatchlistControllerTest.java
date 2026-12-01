package com.am.marketdata.watchlist.controller;

import com.am.marketdata.watchlist.dto.AddToWatchlistRequest;
import com.am.marketdata.watchlist.dto.CreateWatchlistRequest;
import com.am.marketdata.watchlist.dto.WatchlistCheckStatusDto;
import com.am.marketdata.watchlist.dto.WatchlistDto;
import com.am.marketdata.watchlist.dto.WatchlistItemDto;
import com.am.marketdata.watchlist.service.WatchlistService;
import com.am.observability.flow.FlowLogger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Method;
import java.security.Principal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WatchlistControllerTest {

    private WatchlistService watchlistService;
    private WatchlistController controller;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        watchlistService = mock(WatchlistService.class);
        controller = new WatchlistController(new FlowLogger(null, "watchlist-test"), watchlistService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void allEightOperationsDelegateUsingAuthenticatedPrincipalName() {
        String userId = "portfolio-user-123";
        Principal principal = () -> userId;

        when(watchlistService.getUserWatchlists(userId)).thenReturn(List.of());
        when(watchlistService.createWatchlist(userId, "Growth"))
                .thenReturn(WatchlistDto.builder().id("wl-1").userId(userId).name("Growth").build());
        when(watchlistService.renameWatchlist(userId, "wl-1", "Renamed"))
                .thenReturn(WatchlistDto.builder().id("wl-1").userId(userId).name("Renamed").build());
        when(watchlistService.getWatchlistItems(userId, "wl-1")).thenReturn(List.of());
        when(watchlistService.addStockToWatchlist(userId, "wl-1", "TCS", "NSE"))
                .thenReturn(WatchlistItemDto.builder().id("item-1").symbol("TCS").exchange("NSE").build());
        when(watchlistService.checkSymbolAcrossWatchlists(userId, "TCS", "NSE"))
                .thenReturn(List.of(WatchlistCheckStatusDto.builder().watchlistId("wl-1").containsSymbol(true).build()));

        CreateWatchlistRequest createReq = CreateWatchlistRequest.builder().name("Growth").build();
        CreateWatchlistRequest renameReq = CreateWatchlistRequest.builder().name("Renamed").build();
        AddToWatchlistRequest addReq = new AddToWatchlistRequest();
        addReq.setSymbol("TCS");
        addReq.setExchange("NSE");

        controller.getUserWatchlists(principal);
        controller.createWatchlist(principal, createReq);
        controller.renameWatchlist(principal, "wl-1", renameReq);
        controller.deleteWatchlist(principal, "wl-1");
        controller.getWatchlistItems(principal, "wl-1");
        controller.addStockToWatchlist(principal, "wl-1", addReq);
        controller.removeStockFromWatchlist(principal, "wl-1", "TCS", "NSE");
        controller.checkSymbolAcrossWatchlists(principal, "TCS", "NSE");

        verify(watchlistService).getUserWatchlists(userId);
        verify(watchlistService).createWatchlist(userId, "Growth");
        verify(watchlistService).renameWatchlist(userId, "wl-1", "Renamed");
        verify(watchlistService).deleteWatchlist(userId, "wl-1");
        verify(watchlistService).getWatchlistItems(userId, "wl-1");
        verify(watchlistService).addStockToWatchlist(userId, "wl-1", "TCS", "NSE");
        verify(watchlistService).removeStockFromWatchlist(userId, "wl-1", "TCS", "NSE");
        verify(watchlistService).checkSymbolAcrossWatchlists(userId, "TCS", "NSE");
        verifyNoMoreInteractions(watchlistService);
    }

    @Test
    void spoofedUserIdHeaderCannotOverrideAuthenticatedPrincipalAcrossHttpRoutes() throws Exception {
        String realUser = "portfolio-user-a";
        Principal principal = () -> realUser;

        when(watchlistService.getUserWatchlists(realUser)).thenReturn(List.of());
        when(watchlistService.createWatchlist(realUser, "Swing"))
                .thenReturn(WatchlistDto.builder().id("wl-2").userId(realUser).name("Swing").build());
        when(watchlistService.renameWatchlist(realUser, "wl-2", "Core"))
                .thenReturn(WatchlistDto.builder().id("wl-2").userId(realUser).name("Core").build());
        when(watchlistService.getWatchlistItems(realUser, "wl-2")).thenReturn(List.of());
        when(watchlistService.addStockToWatchlist(realUser, "wl-2", "INFY", "NSE"))
                .thenReturn(WatchlistItemDto.builder().id("item-2").symbol("INFY").exchange("NSE").build());
        when(watchlistService.checkSymbolAcrossWatchlists(realUser, "INFY", "NSE")).thenReturn(List.of());

        mockMvc.perform(get("/v1/watchlists").principal(principal).header("X-User-Id", "demo-user"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/v1/watchlists")
                        .principal(principal)
                        .header("X-User-Id", "other-user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Swing\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(put("/v1/watchlists/wl-2")
                        .principal(principal)
                        .header("X-User-Id", "other-user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Core\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/v1/watchlists/wl-2/items")
                        .principal(principal)
                        .header("X-User-Id", "other-user"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/v1/watchlists/wl-2/items")
                        .principal(principal)
                        .header("X-User-Id", "other-user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\":\"INFY\",\"exchange\":\"NSE\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(delete("/v1/watchlists/wl-2/items/INFY")
                        .principal(principal)
                        .header("X-User-Id", "other-user")
                        .param("exchange", "NSE"))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/v1/watchlists/check/INFY")
                        .principal(principal)
                        .header("X-User-Id", "other-user")
                        .param("exchange", "NSE"))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/v1/watchlists/wl-2")
                        .principal(principal)
                        .header("X-User-Id", "other-user"))
                .andExpect(status().isNoContent());

        verify(watchlistService).getUserWatchlists(realUser);
        verify(watchlistService).createWatchlist(realUser, "Swing");
        verify(watchlistService).renameWatchlist(realUser, "wl-2", "Core");
        verify(watchlistService).getWatchlistItems(realUser, "wl-2");
        verify(watchlistService).addStockToWatchlist(realUser, "wl-2", "INFY", "NSE");
        verify(watchlistService).removeStockFromWatchlist(realUser, "wl-2", "INFY", "NSE");
        verify(watchlistService).checkSymbolAcrossWatchlists(realUser, "INFY", "NSE");
        verify(watchlistService).deleteWatchlist(realUser, "wl-2");
        verifyNoMoreInteractions(watchlistService);
    }

    @Test
    void rejectsMissingOrBlankAuthenticationInsteadOfFallingBackToDemoUser() throws Exception {
        assertThatThrownBy(() -> controller.getUserWatchlists(null))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode().value())
                        .isEqualTo(401));

        Principal blankPrincipal = () -> "   ";
        assertThatThrownBy(() -> controller.createWatchlist(blankPrincipal, CreateWatchlistRequest.builder().name("A").build()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode().value())
                        .isEqualTo(401));

        mockMvc.perform(get("/v1/watchlists").header("X-User-Id", "demo-user"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(watchlistService);
    }

    @Test
    void noWatchlistOperationAcceptsUserIdFromRequestHeader() {
        for (Method method : WatchlistController.class.getDeclaredMethods()) {
            if (!java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            boolean hasUserHeader = java.util.Arrays.stream(method.getParameters())
                    .map(parameter -> parameter.getAnnotation(RequestHeader.class))
                    .filter(java.util.Objects::nonNull)
                    .anyMatch(header -> "X-User-Id".equalsIgnoreCase(header.value()));

            assertThat(hasUserHeader)
                    .as("%s must not trust X-User-Id", method.getName())
                    .isFalse();
        }
    }
}
