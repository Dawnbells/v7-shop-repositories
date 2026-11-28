package cn.v7soft.admin.service.impl;

import cn.hutool.json.JSONUtil;
import cn.v7soft.admin.controller.req.EditTemporaryOrderRequest;
import cn.v7soft.admin.controller.req.SyncThirdPartyOrdersRequest;
import cn.v7soft.admin.service.ICurrencyService;
import cn.v7soft.admin.service.IProductSKUService;
import cn.v7soft.admin.service.IShopifyOrderSyncService;
import cn.v7soft.admin.service.ITemporaryOrderService;
import cn.v7soft.admin.service.SyncMode;
import cn.v7soft.admin.service.dto.ThirdPartyWebsiteDto;
import cn.v7soft.dao.dto.SystemUserDto;
import cn.v7soft.dao.entities.primary.ProductSKU;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AbandonedCheckoutSyncTest {
    private static final LocalDateTime FROM = LocalDateTime.of(2026, 10, 1, 8, 0);
    private static final LocalDateTime UNTIL = FROM.plusDays(1);

    @Mock private ShopifyGraphqlClient graphqlClient;
    @Mock private ShopifyTokenService tokenService;
    @Mock private ShopifyWebsiteStore websiteStore;
    @Mock private ThirdPartyWebsiteRepository repository;
    @Mock private ICurrencyService currencyService;
    @Mock private IProductSKUService productSKUService;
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
                        "nodes": [{"id": "gid://shopify/AbandonedCheckoutLineItem/1", "title": "First", "quantity": 1,
                          "sku": "old-platform-sku", "product": {"legacyResourceId": "100"},
                          "variant": {"legacyResourceId": "901"}}]
                      }
                    },
                    {"id": "gid://shopify/AbandonedCheckout/456", "completedAt": "2026-10-01T03:00:00Z"}
                  ]
                }}
                """));
        when(graphqlClient.execute(eq(website), contains("... on AbandonedCheckout"), anyMap())).thenReturn(graphql("""
                {"node": {"lineItems": {
                  "pageInfo": {"hasNextPage": false},
                  "nodes": [{"id": "gid://shopify/AbandonedCheckoutLineItem/2", "title": "Second", "quantity": 2,
                    "sku": "902", "product": {"legacyResourceId": "100"}}]
                }}}
                """));
        when(graphqlClient.execute(eq(website), contains("ShopifyAbandonedProductVariants"), anyMap()))
                .thenReturn(graphql("""
                        {"product":{"variants":{"pageInfo":{"hasNextPage":true,"endCursor":"next-variant"},
                          "nodes":[{"legacyResourceId":"902","sku":"OTHER"},{"legacyResourceId":"903","sku":"902"}]}}}
                        """), graphql("""
                        {"product":{"variants":{"pageInfo":{"hasNextPage":false},
                          "nodes":[{"legacyResourceId":"901","sku":"SHOP-1"}]}}}
                        """));
        when(graphqlClient.execute(eq(website), eq(ShopifyOrderSyncService.PRODUCT_METAFIELDS_QUERY), anyMap()))
                .thenReturn(graphql("""
                        {"nodes":[{"legacyResourceId":"100","metafields":{"nodes":[
                          {"namespace":"xyz","key":"sku_code_high","value":"OVERRIDE"}]}}]}
                        """));
        when(productSKUService.listBySkuCodes(List.of("SHOP-1", "902"), 10L))
                .thenReturn(List.of(sku(11L, "SHOP-1", "款式一"), sku(12L, "902", "款式二")));
        when(temporaryOrderService.synchronizeOrderFromExternalSystem(any(), eq(true))).thenReturn(true);

        var page = shopify.loadAbandonedCheckouts(website, FROM, UNTIL, SyncMode.MANUAL, "current");

        assertEquals(1, page.createdCount());
        assertEquals("next-checkout", page.nextCursor());
        var request = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
        verify(temporaryOrderService).synchronizeOrderFromExternalSystem(request.capture(), eq(true));
        assertEquals("gid://shopify/AbandonedCheckout/123", request.getValue().getOriginOrderId());
        assertTrue(request.getValue().getAbandonedCheckout());
        assertTrue(request.getValue().isManualAbandonedCheckoutSync());
        assertFalse(request.getValue().getCustomerCancelled());
        assertEquals("buyer@example.test", request.getValue().getDeliveryInfo().getEmail());
        assertEquals(2, request.getValue().getItemInfos().size());
        assertEquals("SHOP-1", request.getValue().getItemInfos().get(0).getSkuCode());
        assertEquals(11L, request.getValue().getItemInfos().get(0).getSkuId());
        assertEquals("款式一", request.getValue().getItemInfos().get(0).getSkuName());
        assertEquals("902", request.getValue().getItemInfos().get(1).getSkuCode());
        verify(graphqlClient, times(2)).execute(eq(website), contains("ShopifyAbandonedProductVariants"), anyMap());
        verify(graphqlClient).execute(eq(website), contains("abandonedCheckouts("),
                eq(Map.of("q", "recovery_state:not_recovered created_at:>='2026-10-01T00:00:00Z' created_at:<='2026-10-02T00:00:00Z'",
                        "cursor", "current", "sortKey", "CREATED_AT")));
    }

    @Test
    void shoplineManualSyncFollowsLinkAndUsesCheckoutFields() {
        useWebsite(website(WebsiteTypeEnum.SHOPLINE, true));
        var headers = new HttpHeaders();
        headers.add(HttpHeaders.LINK, "<https://test-shop.myshopline.com/admin/openapi/v20260901/orders/abandoned_orders.json?page_info=next%3D>; rel=\"next\"");
        when(restTemplate.exchange(argThat((URI url) -> pathEndsWith(url, "/abandoned_orders.json")),
                eq(HttpMethod.GET), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok().headers(headers).body("""
                        {"abandoned_orders": [
                          {"id":"123","status":"open","email":"buyer@example.test","completed_at":null,
                           "created_at":"2026-10-01T01:00:00Z","updated_at":"2026-10-01T03:00:00Z","total_price":"12.30",
                           "line_items":[{"product_id":"100","sku":"18051197729580850196772413","quantity":1},
                                         {"product_id":"100","sku":"AMBIGUOUS","quantity":1}]},
                          {"id":"456","status":"open","completed_at":"2026-10-01T02:00:00Z"},
                          {"id":"789","status":"draft"}
                        ]}
                        """))
                .thenReturn(ResponseEntity.ok("{\"abandoned_orders\":[]}"));
        var variantHeaders = new HttpHeaders();
        variantHeaders.add(HttpHeaders.LINK, "<https://test-shop.myshopline.com/admin/openapi/v20260901/products/100/variants.json?page_info=variant%3D>; rel=\"next\"");
        when(restTemplate.exchange(argThat((URI url) -> pathEndsWith(url, "/products/100/variants.json")),
                eq(HttpMethod.GET), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok().headers(variantHeaders).body("""
                        {"variants":[{"id":"301","sku":"AMBIGUOUS"}]}
                        """), ResponseEntity.ok("""
                        {"variants":[{"id":"18051197729580850196772413","sku":"SL-1"},{"id":"302","sku":"AMBIGUOUS"}]}
                        """));
        when(restTemplate.exchange(argThat((URI url) -> pathEndsWith(url, "/products/100/metafields.json")),
                eq(HttpMethod.GET), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok("""
                        {"metafields":[{"key":"sku_code_high","value":"OVERRIDE"}]}
                        """));
        when(productSKUService.listBySkuCodes(List.of("SL-1"), 10L))
                .thenReturn(List.of(sku(13L, "SL-1", "红色款")));
        when(temporaryOrderService.synchronizeOrderFromExternalSystem(any(), eq(true))).thenReturn(true);

        assertEquals(1, websites.syncAbandonedCheckouts(request()));

        var uri = ArgumentCaptor.forClass(URI.class);
        verify(restTemplate, times(5)).exchange(uri.capture(), eq(HttpMethod.GET), any(), eq(String.class));
        List<URI> checkoutUrls = uri.getAllValues().stream().filter(url -> pathEndsWith(url, "/abandoned_orders.json")).toList();
        List<URI> variantUrls = uri.getAllValues().stream().filter(url -> pathEndsWith(url, "/products/100/variants.json")).toList();
        assertTrue(checkoutUrls.get(0).getRawQuery().contains("created_at_min=2026-10-01T00:00:00Z"));
        assertTrue(checkoutUrls.get(0).getRawQuery().contains("status=open"));
        assertEquals("limit=100&page_info=next%3D", checkoutUrls.get(1).getRawQuery());
        assertEquals("limit=250&page_info=variant%3D", variantUrls.get(1).getRawQuery());
        var saved = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
        verify(temporaryOrderService).synchronizeOrderFromExternalSystem(saved.capture(), eq(true));
        assertTrue(saved.getValue().getAbandonedCheckout());
        assertTrue(saved.getValue().isManualAbandonedCheckoutSync());
        assertEquals("123", saved.getValue().getOriginOrderId());
        assertEquals("buyer@example.test", saved.getValue().getDeliveryInfo().getEmail());
        assertEquals(FROM.plusHours(3), saved.getValue().getOriginUpdatedAt());
        assertEquals(new BigDecimal("12.30"), saved.getValue().getFinancialInfo().getTotalAmount());
        assertEquals("SL-1", saved.getValue().getItemInfos().get(0).getSkuCode());
        assertEquals("红色款", saved.getValue().getItemInfos().get(0).getSkuName());
        assertEquals("", saved.getValue().getItemInfos().get(1).getSkuCode());
    }

    @Test
    void shoplineAutomaticSyncImportsAllPagesWhenTokenCannotReadVariants() {
        useWebsite(website(WebsiteTypeEnum.SHOPLINE, true));
        var boundWebsite = ThirdPartyWebsite.builder().id(7L).syncAbandonedCheckouts(true)
                .lastAbandonedCheckoutSyncTime(FROM).build();
        var headers = new HttpHeaders();
        headers.add(HttpHeaders.LINK, "<https://test-shop.myshopline.com/admin/openapi/v20260901/orders/abandoned_orders.json?page_info=next>; rel=\"next\"");
        String checkout = """
                {"abandoned_orders":[{"id":"%s","status":"open","total_price":"12.30",
                  "line_items":[{"product_id":"%s","sku":"987654321","quantity":1,"title":"Item"}]}]}
                """;
        when(restTemplate.exchange(argThat((URI url) -> pathEndsWith(url, "/abandoned_orders.json")),
                eq(HttpMethod.GET), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok().headers(headers).body(checkout.formatted("123", "100")),
                        ResponseEntity.ok(checkout.formatted("456", "200")));
        when(restTemplate.exchange(argThat((URI url) -> pathEndsWith(url, "/variants.json")),
                eq(HttpMethod.GET), any(), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", new HttpHeaders(),
                        "{\"errors\":\"ACCESS_TOKEN is no permission!\"}".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));
        when(restTemplate.exchange(argThat((URI url) -> pathEndsWith(url, "/metafields.json")),
                eq(HttpMethod.GET), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"metafields\":[]}"));
        when(temporaryOrderService.synchronizeOrderFromExternalSystem(any(), eq(true))).thenReturn(true);

        websites.syncAbandonedCheckoutsAutomatically(boundWebsite);

        var saved = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
        verify(temporaryOrderService, times(2)).synchronizeOrderFromExternalSystem(saved.capture(), eq(true));
        assertEquals("123", saved.getAllValues().get(0).getOriginOrderId());
        assertEquals("456", saved.getAllValues().get(1).getOriginOrderId());
        for (EditTemporaryOrderRequest request : saved.getAllValues()) {
            assertFalse(request.isManualAbandonedCheckoutSync());
            assertEquals(new BigDecimal("12.30"), request.getFinancialInfo().getTotalAmount());
            assertEquals("Item", request.getItemInfos().get(0).getTitle());
            assertEquals("", request.getItemInfos().get(0).getSkuCode());
        }
        verify(restTemplate).exchange(argThat((URI url) -> pathEndsWith(url, "/variants.json")),
                eq(HttpMethod.GET), any(), eq(String.class));
        verify(repository).updateLastAbandonedCheckoutSyncTime(eq(7L), any(LocalDateTime.class));
        verifyNoInteractions(productSKUService);
    }

    @Test
    void shopifyCountsUnrecoveredCheckoutsInManualSyncRange() {
        var website = ThirdPartyWebsite.builder().id(7L).syncAbandonedCheckouts(true).build();
        var dto = website(WebsiteTypeEnum.SHOPIFY, true);
        when(websiteStore.getDtoById(7L)).thenReturn(dto);
        when(graphqlClient.execute(eq(dto), eq(ShopifyOrderSyncService.ORDERS_COUNT_QUERY), anyMap()))
                .thenReturn(graphql("{\"ordersCount\":{\"count\":8}}"));
        when(graphqlClient.execute(eq(dto), contains("abandonedCheckoutsCount(query: $q, limit: null)"), anyMap()))
                .thenReturn(graphql("{\"abandonedCheckoutsCount\":{\"count\":3,\"precision\":\"EXACT\"}}"));

        var result = shopify.countOrders(website, request());

        assertEquals(8, result.getCount());
        assertTrue(result.isSyncAbandonedCheckouts());
        assertEquals(3L, result.getAbandonedCount());
        verify(graphqlClient).execute(eq(dto), contains("abandonedCheckoutsCount("),
                eq(Map.of("q", "recovery_state:not_recovered created_at:>='2026-10-01T00:00:00Z' created_at:<='2026-10-02T00:00:00Z'")));
        verifyNoInteractions(temporaryOrderService);
    }

    @Test
    void shoplineCountsOpenCheckoutsAndReturnsZeroWhenNoneMatch() {
        useShoplineCountWebsite(true);
        when(restTemplate.exchange(argThat((URI url) -> pathEndsWith(url, "/abandoned_orders/count.json")),
                eq(HttpMethod.GET), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"count\":0}"));

        var result = websites.countOrders(request());

        assertEquals(8, result.getCount());
        assertTrue(result.isSyncAbandonedCheckouts());
        assertEquals(0L, result.getAbandonedCount());
        verify(restTemplate).exchange(argThat((URI url) -> pathEndsWith(url, "/abandoned_orders/count.json")
                        && "status=open&created_at_min=2026-10-01T00:00:00Z&created_at_max=2026-10-02T00:00:00Z".equals(url.getRawQuery())),
                eq(HttpMethod.GET), any(), eq(String.class));
        verifyNoInteractions(temporaryOrderService);
    }

    @Test
    void shoplineReturnsOrderCountWhenCheckoutCountFails() {
        useShoplineCountWebsite(true);
        when(restTemplate.exchange(argThat((URI url) -> pathEndsWith(url, "/abandoned_orders/count.json")),
                eq(HttpMethod.GET), any(), eq(String.class)))
                .thenThrow(new HttpClientErrorException(HttpStatus.FORBIDDEN));

        var result = websites.countOrders(request());

        assertEquals(8, result.getCount());
        assertTrue(result.isSyncAbandonedCheckouts());
        assertNull(result.getAbandonedCount());
    }

    @Test
    void shoplineSkipsCheckoutCountWhenSyncIsDisabled() {
        useShoplineCountWebsite(false);

        var result = websites.countOrders(request());

        assertEquals(8, result.getCount());
        assertFalse(result.isSyncAbandonedCheckouts());
        assertNull(result.getAbandonedCount());
        verify(restTemplate, never()).exchange(argThat((URI url) -> pathEndsWith(url, "/abandoned_orders/count.json")),
                eq(HttpMethod.GET), any(), eq(String.class));
    }

    private void useShoplineCountWebsite(boolean enabled) {
        var website = ThirdPartyWebsite.builder().id(7L).handle("test-shop").token("test-token")
                .websiteType(WebsiteTypeEnum.SHOPLINE).syncAbandonedCheckouts(enabled).build();
        when(repository.findById(7L)).thenReturn(Optional.of(website));
        when(restTemplate.exchange(argThat((URI url) -> pathEndsWith(url, "/orders/count.json")),
                eq(HttpMethod.GET), any(), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"count\":8}"));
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

    private static boolean pathEndsWith(URI uri, String path) {
        return uri != null && uri.getPath().endsWith(path);
    }

    private static ProductSKU sku(long id, String code, String name) {
        var sku = ProductSKU.builder().skuCode(code).name(name).build();
        ReflectionTestUtils.setField(sku, "id", id);
        return sku;
    }
}
