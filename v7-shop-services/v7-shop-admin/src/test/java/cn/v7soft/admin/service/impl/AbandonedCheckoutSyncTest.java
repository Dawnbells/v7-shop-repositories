package cn.v7soft.admin.service.impl;

import cn.hutool.json.JSONUtil;
import cn.v7soft.admin.controller.req.EditTemporaryOrderRequest;
import cn.v7soft.admin.controller.req.SyncThirdPartyOrdersRequest;
import cn.v7soft.admin.service.ICurrencyService;
import cn.v7soft.admin.service.IShopifyOrderSyncService;
import cn.v7soft.admin.service.ITemporaryOrderService;
import cn.v7soft.admin.service.SyncMode;
import cn.v7soft.admin.service.dto.ThirdPartyWebsiteDto;
import cn.v7soft.dao.dto.SystemUserDto;
import cn.v7soft.dao.entities.primary.ThirdPartyWebsite;
import cn.v7soft.dao.enums.WebsiteTypeEnum;
import cn.v7soft.dao.repositories.primary.ThirdPartyWebsiteRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AbandonedCheckoutSyncTest {
    private static final LocalDateTime FROM = LocalDateTime.of(2026, 10, 1, 8, 0);
    private static final LocalDateTime UNTIL = FROM.plusDays(1);

    @Mock private ShopifyGraphqlClient graphqlClient;
    @Mock private ShopifyTokenService tokenService;
    @Mock private ThirdPartyWebsiteRepository repository;
    @Mock private ICurrencyService currencyService;
    @Mock private ITemporaryOrderService temporaryOrderService;
    @Mock private IShopifyOrderSyncService shopifyOrderSyncService;
    @Mock private RestTemplate restTemplate;

    @InjectMocks private ShopifyOrderSyncService shopify;
    @InjectMocks private ThirdPartyWebsiteService websites;

    @Test
    void shopifyImportsUnfinishedCheckoutWithAllItemsAndKeepsCursor() {
        var website = website(WebsiteTypeEnum.SHOPIFY, true);
        when(graphqlClient.execute(eq(website), contains("abandonedCheckouts("), anyMap())).thenReturn(graphql("""
                {"abandonedCheckouts": {
                  "pageInfo": {"hasNextPage": true, "endCursor": "next-checkout"},
                  "nodes": [
                    {
                      "id": "gid://shopify/AbandonedCheckout/123",
                      "createdAt": "2026-10-01T01:00:00Z",
                      "updatedAt": "2026-10-01T02:00:00Z",
                      "completedAt": null,
                      "customer": {"defaultEmailAddress": {"emailAddress": "buyer@example.test"}},
                      "lineItems": {
                        "pageInfo": {"hasNextPage": true, "endCursor": "next-item"},
                        "nodes": [{"id": "gid://shopify/AbandonedCheckoutLineItem/1", "title": "First", "quantity": 1}]
                      }
                    },
                    {"id": "gid://shopify/AbandonedCheckout/456", "completedAt": "2026-10-01T03:00:00Z"}
                  ]
                }}
                """));
        when(graphqlClient.execute(eq(website), contains("... on AbandonedCheckout"), anyMap())).thenReturn(graphql("""
                {"node": {"lineItems": {
                  "pageInfo": {"hasNextPage": false},
                  "nodes": [{"id": "gid://shopify/AbandonedCheckoutLineItem/2", "title": "Second", "quantity": 2}]
                }}}
                """));
        when(temporaryOrderService.synchronizeOrderFromExternalSystem(any(), eq(true))).thenReturn(true);

        var page = shopify.loadAbandonedCheckouts(website, FROM, UNTIL, SyncMode.MANUAL, "current");

        assertEquals(1, page.createdCount());
        assertEquals("next-checkout", page.nextCursor());
        var request = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
        verify(temporaryOrderService).synchronizeOrderFromExternalSystem(request.capture(), eq(true));
        assertEquals("abandoned:7:123", request.getValue().getOriginOrderId());
        assertTrue(request.getValue().getAbandonedCheckout());
        assertFalse(request.getValue().getCustomerCancelled());
        assertEquals("buyer@example.test", request.getValue().getDeliveryInfo().getEmail());
        assertEquals(2, request.getValue().getItemInfos().size());
        verify(graphqlClient).execute(eq(website), contains("abandonedCheckouts("),
                eq(Map.of("q", "recovery_state:not_recovered created_at:>='2026-10-01T00:00:00Z' created_at:<='2026-10-02T00:00:00Z'",
                        "cursor", "current", "sortKey", "CREATED_AT")));
    }

    @Test
    void shoplineManualSyncFollowsLinkAndUsesCheckoutFields() {
        useWebsite(website(WebsiteTypeEnum.SHOPLINE, true));
        var headers = new HttpHeaders();
        headers.add(HttpHeaders.LINK, "<https://test-shop.myshopline.com/admin/openapi/v20260901/orders/abandoned_orders.json?page_info=next%3D>; rel=\"next\"");
        when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok().headers(headers).body("""
                        {"abandoned_orders": [
                          {"id":"123","status":"open","email":"buyer@example.test","completed_at":null,
                           "created_at":"2026-10-01T01:00:00Z","updated_at":"2026-10-01T03:00:00Z","total_price":"12.30"},
                          {"id":"456","status":"open","completed_at":"2026-10-01T02:00:00Z"},
                          {"id":"789","status":"draft"}
                        ]}
                        """))
                .thenReturn(ResponseEntity.ok("{\"abandoned_orders\":[]}"));
        when(temporaryOrderService.synchronizeOrderFromExternalSystem(any(), eq(true))).thenReturn(true);

        assertEquals(1, websites.syncAbandonedCheckouts(request()));

        var uri = ArgumentCaptor.forClass(URI.class);
        verify(restTemplate, times(2)).exchange(uri.capture(), eq(HttpMethod.GET), any(), eq(String.class));
        assertTrue(uri.getAllValues().get(0).getRawQuery().contains("created_at_min=2026-10-01T00:00:00Z"));
        assertTrue(uri.getAllValues().get(0).getRawQuery().contains("status=open"));
        assertEquals("limit=100&page_info=next%3D", uri.getValue().getRawQuery());
        var saved = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
        verify(temporaryOrderService).synchronizeOrderFromExternalSystem(saved.capture(), eq(true));
        assertTrue(saved.getValue().getAbandonedCheckout());
        assertEquals("abandoned:7:123", saved.getValue().getOriginOrderId());
        assertEquals("buyer@example.test", saved.getValue().getDeliveryInfo().getEmail());
        assertEquals(FROM.plusHours(3), saved.getValue().getOriginUpdatedAt());
        assertEquals(new BigDecimal("12.30"), saved.getValue().getFinancialInfo().getTotalAmount());
    }

    @Test
    void disabledWebsiteSkipsCheckoutApi() {
        useWebsite(website(WebsiteTypeEnum.SHOPLINE, false));

        assertEquals(0, websites.syncAbandonedCheckouts(request()));
        verifyNoInteractions(restTemplate, shopifyOrderSyncService, temporaryOrderService);
    }

    @Test
    void automaticSyncKeepsCheckpointOnFailure() {
        var website = ThirdPartyWebsite.builder().id(7L).syncAbandonedCheckouts(true)
                .lastAbandonedCheckoutSyncTime(FROM).build();
        var dto = website(WebsiteTypeEnum.SHOPIFY, true);
        useWebsite(dto);
        when(shopifyOrderSyncService.loadAbandonedCheckouts(eq(dto), eq(FROM.minusMinutes(15)),
                any(LocalDateTime.class), eq(SyncMode.AUTO), isNull())).thenThrow(new IllegalStateException("unavailable"));

        assertThrows(IllegalStateException.class, () -> websites.syncAbandonedCheckoutsAutomatically(website));
        verify(repository, never()).updateLastAbandonedCheckoutSyncTime(anyLong(), any());
    }

    private void useWebsite(ThirdPartyWebsiteDto website) {
        ThirdPartyWebsiteService websiteLookup = mock(ThirdPartyWebsiteService.class);
        ReflectionTestUtils.setField(websites, "self", websiteLookup);
        ReflectionTestUtils.setField(websites, "shopifyOrderSyncService", shopifyOrderSyncService);
        when(websiteLookup.getThirdPartyWebsiteDtoById(7L)).thenReturn(website);
    }

    private static ThirdPartyWebsiteDto website(WebsiteTypeEnum type, boolean enabled) {
        return ThirdPartyWebsiteDto.builder().id("7").websiteType(type).handle("test-shop").nickName("Test")
                .token("test-token").syncAbandonedCheckouts(enabled)
                .owner(SystemUserDto.builder().id("10").companyId(20L).name("Owner").build())
                .build();
    }

    private static SyncThirdPartyOrdersRequest request() {
        var request = new SyncThirdPartyOrdersRequest();
        request.setId("7");
        request.setCreateAtMin(FROM);
        request.setCreateAtMax(UNTIL);
        return request;
    }

    private static ShopifyGraphqlClient.GraphqlResult graphql(String data) {
        return new ShopifyGraphqlClient.GraphqlResult(JSONUtil.parseObj(data), null, null);
    }
}
