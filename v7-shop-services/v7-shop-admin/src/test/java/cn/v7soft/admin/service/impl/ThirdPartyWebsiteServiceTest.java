package cn.v7soft.admin.service.impl;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.v7soft.admin.controller.req.CountThirdPartyOrdersRequest;
import cn.v7soft.admin.controller.req.EditTemporaryOrderRequest;
import cn.v7soft.admin.controller.req.SyncThirdPartyOrdersRequest;
import cn.v7soft.admin.controller.req.TemporaryOrderContextInfoRequest;
import cn.v7soft.admin.controller.req.TemporaryOrderItemInfoRequest;
import cn.v7soft.admin.service.*;
import cn.v7soft.admin.service.dto.ShoplineOrderLoadResult;
import cn.v7soft.admin.service.dto.ThirdPartyWebsiteDto;
import cn.v7soft.dao.dto.SystemUserDto;
import cn.v7soft.dao.entities.primary.Country;
import cn.v7soft.dao.entities.primary.Currency;
import cn.v7soft.dao.entities.primary.Language;
import cn.v7soft.dao.entities.primary.ProductSKU;
import cn.v7soft.dao.entities.primary.ThirdPartyWebsite;
import cn.v7soft.core.enums.ServiceResponseEnum;
import cn.v7soft.core.enums.StatusEnum;
import cn.v7soft.core.exception.BaseException;
import cn.v7soft.dao.enums.*;
import cn.v7soft.dao.repositories.primary.AsyncTaskRepository;
import cn.v7soft.dao.repositories.primary.CountryRepository;
import cn.v7soft.dao.repositories.primary.SystemUserRepository;
import cn.v7soft.dao.repositories.primary.ThirdPartyWebsiteRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ThirdPartyWebsiteServiceTest {

    @Mock private ThirdPartyWebsiteRepository repository;
    @Mock private RestTemplate restTemplate;
    @Mock private AsyncTaskRepository asyncTaskRepository;
    @Mock private ITaskExecutorService taskExecutorService;
    @Mock private ICurrencyService currencyService;
    @Mock private ILanguageService languageService;
    @Mock private ICountryService countryService;
    @Mock private ITemporaryOrderService temporaryOrderService;
    @Mock private IProductSKUService productSKUService;
    @Mock private SystemUserRepository systemUserRepository;

    @InjectMocks
    private ThirdPartyWebsiteService service;

    private SystemUserDto buildOwner() {
        return SystemUserDto.builder()
                .id("1")
                .companyId(100L)
                .name("张三")
                .departmentId(10L)
                .departmentName("COD一部")
                .build();
    }

    private ThirdPartyWebsiteDto buildWebsiteDto() {
        return ThirdPartyWebsiteDto.builder()
                .id("1")
                .nickName("TestShop")
                .handle("test-shop")
                .token("valid-token")
                .authStatus(ThirdPartyAuthStatusEnum.AUTHED)
                .websiteType(WebsiteTypeEnum.SHOPLINE)
                .owner(buildOwner())
                .build();
    }

    private JSONObject buildShoplineOrder() {
        JSONObject order = new JSONObject();
        order.set("id", "SL-ORDER-001");
        order.set("created_at", "2025-06-01T10:30:00+08:00");
        order.set("landing_site", "https://test-shop.myshopline.com/product");
        order.set("currency", "USD");
        order.set("customer_locale", "en_US");
        order.set("current_total_price", "99.99");
        order.set("current_total_discounts", "10.00");
        order.set("current_total_tax", "5.00");
        order.set("financial_status", "paid");
        order.set("buyer_note", "请尽快发货");

        JSONObject shippingAddress = new JSONObject();
        shippingAddress.set("first_name", "John");
        shippingAddress.set("last_name", "Doe");
        shippingAddress.set("phone", "+1234567890");
        shippingAddress.set("province", "California");
        shippingAddress.set("city", "Los Angeles");
        shippingAddress.set("address1", "123 Main St");
        shippingAddress.set("address2", "Apt 4B");
        shippingAddress.set("zip", "90001");
        shippingAddress.set("country_code", "US");
        order.set("shipping_address", shippingAddress);

        JSONObject customer = new JSONObject();
        customer.set("email", "john@example.com");
        customer.set("first_name", "John");
        customer.set("last_name", "Doe");
        order.set("customer", customer);

        JSONObject clientDetails = new JSONObject();
        clientDetails.set("browser_ip", "192.168.1.1");
        clientDetails.set("user_agent", "Mozilla/5.0");
        order.set("client_details", clientDetails);

        JSONArray shippingLines = new JSONArray();
        JSONObject shippingLine = new JSONObject();
        shippingLine.set("price", "5.99");
        shippingLines.add(shippingLine);
        order.set("shipping_lines", shippingLines);

        JSONArray lineItems = new JSONArray();
        JSONObject item = new JSONObject();
        item.set("title", "Test Product");
        item.set("attribute", "Color: Red");
        item.set("price", "49.99");
        item.set("quantity", "2");
        item.set("sku", "SKU-001");
        item.set("variant_id", "VAR-001");
        lineItems.add(item);
        order.set("line_items", lineItems);

        return order;
    }

    // ==================== 验证逻辑测试 ====================

    @Nested
    @DisplayName("verifyAndUpdateAuthStatus")
    class VerifyAuthStatus {

        @Test
        @DisplayName("Token有效时应设置AUTHED")
        void shouldSetAuthedWhenTokenValid() {
            ThirdPartyWebsite website = ThirdPartyWebsite.builder()
                    .handle("test-shop")
                    .token("valid-token")
                    .websiteType(WebsiteTypeEnum.SHOPLINE)
                    .build();

            ResponseEntity<String> successResponse = new ResponseEntity<>(
                    "{\"count\": 5}", HttpStatus.OK);
            when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                    .thenReturn(successResponse);

            service.verifyAndUpdateAuthStatus(website);

            assertEquals(ThirdPartyAuthStatusEnum.AUTHED, website.getAuthStatus());
            assertNull(website.getAuthMessage());
        }

        @Test
        @DisplayName("Token无效(401)时应设置ERROR")
        void shouldSetErrorWhenUnauthorized() {
            ThirdPartyWebsite website = ThirdPartyWebsite.builder()
                    .handle("test-shop")
                    .token("bad-token")
                    .websiteType(WebsiteTypeEnum.SHOPLINE)
                    .build();

            when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                    .thenThrow(HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized", HttpHeaders.EMPTY, new byte[0], null));

            service.verifyAndUpdateAuthStatus(website);

            assertEquals(ThirdPartyAuthStatusEnum.ERROR, website.getAuthStatus());
            assertEquals("Token无效或已过期", website.getAuthMessage());
        }

        @Test
        @DisplayName("店铺已封号(402 Store is frozen)时应设置FROZEN并禁用店铺")
        void shouldSetFrozenAndDisableWhenStoreFrozen() {
            ThirdPartyWebsite website = ThirdPartyWebsite.builder()
                    .handle("frozen-shop")
                    .token("token")
                    .websiteType(WebsiteTypeEnum.SHOPLINE)
                    .authStatus(ThirdPartyAuthStatusEnum.AUTHED)
                    .status(StatusEnum.VALID)
                    .build();

            when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                    .thenThrow(storeFrozenException());

            service.verifyAndUpdateAuthStatus(website);

            assertEquals(ThirdPartyAuthStatusEnum.FROZEN, website.getAuthStatus());
            assertEquals("店铺已封号", website.getAuthMessage());
            assertEquals(StatusEnum.INVALID, website.getStatus());
        }

        @Test
        @DisplayName("网络不可达时应设置ERROR并提示检查Handle")
        void shouldSetErrorWhenNetworkFails() {
            ThirdPartyWebsite website = ThirdPartyWebsite.builder()
                    .handle("bad-handle")
                    .token("token")
                    .websiteType(WebsiteTypeEnum.SHOPLINE)
                    .build();

            when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                    .thenThrow(new ResourceAccessException("Connection refused"));

            service.verifyAndUpdateAuthStatus(website);

            assertEquals(ThirdPartyAuthStatusEnum.ERROR, website.getAuthStatus());
            assertTrue(website.getAuthMessage().contains("无法连接到Shopline"));
        }

        @Test
        @DisplayName("非SHOPLINE类型应跳过验证")
        void shouldSkipNonShoplineWebsite() {
            ThirdPartyWebsite website = ThirdPartyWebsite.builder()
                    .handle("test")
                    .token("token")
                    .websiteType(WebsiteTypeEnum.V7_SHOP)
                    .authStatus(ThirdPartyAuthStatusEnum.INIT)
                    .build();

            service.verifyAndUpdateAuthStatus(website);

            assertEquals(ThirdPartyAuthStatusEnum.INIT, website.getAuthStatus());
            verifyNoInteractions(restTemplate);
        }
    }

    // ==================== 订单转换测试 ====================

    @Nested
    @DisplayName("convertShoplineOrderToTemporary")
    class ConvertOrder {

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void shouldUseValidCountryLookupAndKeepCodeFallback(boolean hasValidCountry) {
            CountryRepository countries = mock(CountryRepository.class);
            ReflectionTestUtils.setField(service, "countryService", new CountryService(countries));
            Country validCountry = Country.builder().id(12L).code("US")
                    .name("United States").status(StatusEnum.VALID).build();
            when(countries.findFirstByCodeAndStatusOrderByIdAsc("US", StatusEnum.VALID))
                    .thenReturn(hasValidCountry ? Optional.of(validCountry) : Optional.empty());
            JSONArray orders = new JSONArray();
            orders.add(buildShoplineOrder());
            ArgumentCaptor<EditTemporaryOrderRequest> captor = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(captor.capture(), eq(true)))
                    .thenReturn(true);

            invokeConvertAndSaveOrders(buildWebsiteDto(), orders);

            verify(temporaryOrderService).synchronizeOrderFromExternalSystem(any(), eq(true));
            TemporaryOrderContextInfoRequest context = captor.getValue().getContextInfo();
            assertEquals("US", context.getCountryCode());
            assertEquals(hasValidCountry ? 12L : null, context.getCountryId());
            assertEquals(hasValidCountry ? "United States" : "US", context.getCountry());
            verify(countries, never()).getByCode(anyString());
        }

        @Test
        @DisplayName("完整订单应正确映射所有字段写入临时表")
        void shouldConvertFullOrderToTemporary() {
            ThirdPartyWebsiteDto websiteDto = buildWebsiteDto();
            JSONObject order = buildShoplineOrder();

            Currency usd = Currency.builder().code("USD").symbol("$").name("美元").build();
            setId(usd, 1L);
            when(currencyService.getByCode("USD")).thenReturn(Optional.of(usd));

            Language en = Language.builder().code("en").name("English").build();
            setId(en, 1L);
            when(languageService.getByCode("en")).thenReturn(Optional.of(en));

            Country us = Country.builder().code("US").name("United States").build();
            setId(us, 1L);
            when(countryService.getValidByCode("US")).thenReturn(Optional.of(us));

            ProductSKU sku001 = ProductSKU.builder().skuCode("SKU-001").name("SKU-001").build();
            setId(sku001, 10L);
            when(productSKUService.listBySkuCodes(anyList(), anyLong())).thenReturn(List.of(sku001));

            JSONArray orders = new JSONArray();
            orders.add(order);

            ArgumentCaptor<EditTemporaryOrderRequest> captor = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(captor.capture(), anyBoolean())).thenReturn(true);

            invokeConvertAndSaveOrders(websiteDto, orders);

            EditTemporaryOrderRequest req = captor.getValue();

            assertEquals(100L, req.getCompanyId());
            assertEquals("TestShop-SHOPLINE", req.getFrom());
            assertEquals(WebsiteTypeEnum.SHOPLINE, req.getPlatform());
            assertEquals("SL-ORDER-001", req.getOriginOrderId());
            assertNotNull(req.getOrderTime());

            // deliveryInfo
            assertNotNull(req.getDeliveryInfo());
            assertEquals("John", req.getDeliveryInfo().getFirstName());
            assertEquals("Doe", req.getDeliveryInfo().getLastName());
            assertEquals("+1234567890", req.getDeliveryInfo().getPhone());
            assertEquals("California", req.getDeliveryInfo().getProvince());
            assertEquals("Los Angeles", req.getDeliveryInfo().getCity());
            assertEquals("123 Main St /Apt 4B", req.getDeliveryInfo().getAddress());
            assertEquals("90001", req.getDeliveryInfo().getPostalCode());
            assertEquals("john@example.com", req.getDeliveryInfo().getEmail());
            assertEquals("请尽快发货", req.getDeliveryInfo().getRemark());

            // financialInfo
            assertNotNull(req.getFinancialInfo());
            assertEquals(new BigDecimal("99.99"), req.getFinancialInfo().getTotalAmount());
            assertEquals(new BigDecimal("5.99"), req.getFinancialInfo().getShippingFee());
            assertEquals(new BigDecimal("10.00"), req.getFinancialInfo().getDiscountAmount());
            assertEquals(new BigDecimal("5.00"), req.getFinancialInfo().getTaxAmount());

            // paymentInfo
            assertNotNull(req.getPaymentInfo());
            assertEquals(PaymentMethod.COD, req.getPaymentInfo().getPaymentMethod());
            assertEquals(PaymentStatus.PAID, req.getPaymentInfo().getPaymentStatus());

            // contextInfo
            TemporaryOrderContextInfoRequest ctx = req.getContextInfo();
            assertNotNull(ctx);
            assertEquals(1L, ctx.getSalesUid());
            assertEquals("张三", ctx.getSalesPerson());
            assertEquals("COD一部", ctx.getDepartment());
            assertEquals(1L, ctx.getWebsiteId());
            assertEquals("TestShop", ctx.getWebsiteName());
            assertEquals("USD", ctx.getCurrencyCode());
            assertEquals("$", ctx.getCurrencySymbol());
            assertEquals("en", ctx.getLanguageCode());
            assertEquals("US", ctx.getCountryCode());

            // riskInfo
            assertNotNull(req.getRiskInfo());
            assertEquals("192.168.1.1", req.getRiskInfo().getRemoteIp());
            assertEquals("Mozilla/5.0", req.getRiskInfo().getUa());

            // itemInfos
            assertNotNull(req.getItemInfos());
            assertEquals(1, req.getItemInfos().size());
            assertEquals("Test Product", req.getItemInfos().get(0).getTitle());
            assertEquals(new BigDecimal("49.99"), req.getItemInfos().get(0).getSellPrice());
            assertEquals(2, req.getItemInfos().get(0).getQuantity());
            assertEquals("SKU-001", req.getItemInfos().get(0).getSkuName());
        }

        @ParameterizedTest
        @EnumSource(SyncMode.class)
        void excludesFreeCustomizationFeeBeforeLookingUpProducts(SyncMode mode) {
            JSONObject order = buildShoplineOrder();
            order.set("current_total_price", "550.00");
            JSONObject product = order.getJSONArray("line_items").getJSONObject(0)
                    .set("title", "Seat covers").set("product_id", "seat-covers")
                    .set("sku", "CST70905ZDM9P").set("quantity", 1).set("price", "550.00");
            JSONObject fee = new JSONObject().set("title", "Customize fee").set("product_id", "customization")
                    .set("sku", "CUSTOM-FEE").set("quantity", 1).set("price", "0.00")
                    .set("price_set", new JSONObject().set("shop_money", new JSONObject().set("amount", "0.00")));
            order.set("line_items", List.of(fee, product));
            URI productMetafields = URI.create("https://test-shop.myshopline.com/admin/openapi/v20260901/"
                    + "products/seat-covers/metafields.json?namespace=xyz");
            when(restTemplate.exchange(eq(productMetafields), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                    .thenReturn(ResponseEntity.ok("{\"metafields\":[]}"));
            ArgumentCaptor<EditTemporaryOrderRequest> request = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(request.capture(), eq(mode == SyncMode.MANUAL)))
                    .thenReturn(true);

            ShoplineOrderLoadResult result = ReflectionTestUtils.invokeMethod(
                    service, "convertAndSaveOrders", buildWebsiteDto(), new JSONArray(List.of(order)), mode, null);

            assertEquals(1, result.getCreatedCount());
            assertEquals(1, request.getValue().getItemInfos().size());
            TemporaryOrderItemInfoRequest item = request.getValue().getItemInfos().get(0);
            assertEquals("Seat covers", item.getTitle());
            assertEquals("CST70905ZDM9P", item.getSkuCode());
            assertEquals(1, item.getQuantity());
            assertEquals(new BigDecimal("550.00"), item.getSellPrice());
            assertEquals(new BigDecimal("550.00"), request.getValue().getFinancialInfo().getTotalAmount());
            verify(productSKUService).listBySkuCodes(List.of("CST70905ZDM9P"), 1L);
            verify(restTemplate).exchange(eq(productMetafields), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class));
            verifyNoMoreInteractions(restTemplate);
        }

        @Test
        void keepsPaidCustomizationOtherFreeProductsAndCustomizationWithUnknownPrice() {
            JSONObject order = buildShoplineOrder();
            order.set("line_items", List.of(
                    new JSONObject().set("name", " customize fee ").set("price", "0").set("quantity", 1),
                    new JSONObject().set("title", "Customize fee").set("sku", "FREE-FEE").set("quantity", 1)
                            .set("price_set", new JSONObject().set("presentment_money", new JSONObject().set("amount", "0.00"))),
                    new JSONObject().set("title", "Customize fee").set("sku", "PAID-FEE").set("quantity", 1)
                            .set("price_set", new JSONObject().set("presentment_money", new JSONObject().set("amount", "5.50"))),
                    new JSONObject().set("title", "Gift").set("sku", "GIFT").set("price", "0.00").set("quantity", 1),
                    new JSONObject().set("title", "Customize fee").set("sku", "UNKNOWN-FEE").set("quantity", 1)));
            ThirdPartyWebsiteDto website = buildWebsiteDto();
            website.setCurrencyMode(CurrencyMode.PRESENTMENT_MONEY);
            ArgumentCaptor<EditTemporaryOrderRequest> request = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(request.capture(), eq(true))).thenReturn(true);

            invokeConvertAndSaveOrders(website, new JSONArray(List.of(order)));

            List<TemporaryOrderItemInfoRequest> items = request.getValue().getItemInfos();
            assertEquals(List.of("PAID-FEE", "GIFT", "UNKNOWN-FEE"),
                    items.stream().map(TemporaryOrderItemInfoRequest::getSkuCode).toList());
            assertEquals(new BigDecimal("5.50"), items.get(0).getSellPrice());
            assertEquals(new BigDecimal("0.00"), items.get(1).getSellPrice());
        }

        @Test
        @DisplayName("重复订单应跳过不抛异常")
        void shouldSkipDuplicateOrder() {
            ThirdPartyWebsiteDto websiteDto = buildWebsiteDto();
            JSONObject order = buildShoplineOrder();
            JSONArray orders = new JSONArray();
            orders.add(order);

            doThrow(new RuntimeException("已存在相同的原始订单ID：SL-ORDER-001"))
                    .when(temporaryOrderService).synchronizeOrderFromExternalSystem(any(), anyBoolean());

            assertDoesNotThrow(() -> invokeConvertAndSaveOrders(websiteDto, orders));
        }

        @Test
        @DisplayName("没有shipping_address时应从customer获取信息")
        void shouldFallbackToCustomerWhenNoShippingAddress() {
            ThirdPartyWebsiteDto websiteDto = buildWebsiteDto();
            JSONObject order = buildShoplineOrder();
            order.remove("shipping_address");
            order.remove("customer_locale");
            JSONArray orders = new JSONArray();
            orders.add(order);

            lenient().when(currencyService.getByCode(anyString())).thenReturn(Optional.empty());

            ArgumentCaptor<EditTemporaryOrderRequest> captor = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(captor.capture(), anyBoolean())).thenReturn(true);

            invokeConvertAndSaveOrders(websiteDto, orders);

            EditTemporaryOrderRequest req = captor.getValue();
            assertEquals("John", req.getDeliveryInfo().getFirstName());
            assertEquals("Doe", req.getDeliveryInfo().getLastName());
            assertEquals("john@example.com", req.getDeliveryInfo().getEmail());
        }

        @Test
        @DisplayName("没有line_items时itemInfos应为空列表")
        void shouldReturnEmptyItemsWhenNoLineItems() {
            ThirdPartyWebsiteDto websiteDto = buildWebsiteDto();
            JSONObject order = buildShoplineOrder();
            order.remove("line_items");
            order.remove("customer_locale");
            JSONArray orders = new JSONArray();
            orders.add(order);

            lenient().when(currencyService.getByCode(anyString())).thenReturn(Optional.empty());
            lenient().when(countryService.getValidByCode(anyString())).thenReturn(Optional.empty());

            ArgumentCaptor<EditTemporaryOrderRequest> captor = ArgumentCaptor.forClass(EditTemporaryOrderRequest.class);
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(captor.capture(), anyBoolean())).thenReturn(true);

            invokeConvertAndSaveOrders(websiteDto, orders);

            assertTrue(captor.getValue().getItemInfos().isEmpty());
        }
    }

    // ==================== link header 解析测试 ====================

    @Nested
    @DisplayName("extractNextPageInfo")
    class ExtractPageInfo {

        @Test
        @DisplayName("有next link时应正确提取page_info")
        void shouldExtractPageInfoFromLinkHeader() throws Exception {
            HttpHeaders headers = new HttpHeaders();
            headers.add("link", "<https://test.myshopline.com/orders.json?page_info=abc123&limit=100>; rel=\"next\"");

            var method = ThirdPartyWebsiteService.class.getDeclaredMethod("extractNextPageInfo", HttpHeaders.class);
            method.setAccessible(true);
            String result = (String) method.invoke(service, headers);

            assertEquals("abc123", result);
        }

        @Test
        @DisplayName("没有link header时应返回null")
        void shouldReturnNullWhenNoLinkHeader() throws Exception {
            HttpHeaders headers = new HttpHeaders();

            var method = ThirdPartyWebsiteService.class.getDeclaredMethod("extractNextPageInfo", HttpHeaders.class);
            method.setAccessible(true);
            String result = (String) method.invoke(service, headers);

            assertNull(result);
        }

        @Test
        @DisplayName("只有previous没有next时应返回null")
        void shouldReturnNullWhenOnlyPrevious() throws Exception {
            HttpHeaders headers = new HttpHeaders();
            headers.add("link", "<https://test.myshopline.com/orders.json?page_info=prev123>; rel=\"previous\"");

            var method = ThirdPartyWebsiteService.class.getDeclaredMethod("extractNextPageInfo", HttpHeaders.class);
            method.setAccessible(true);
            String result = (String) method.invoke(service, headers);

            assertNull(result);
        }
    }

    // ==================== 时间解析测试 ====================

    @Nested
    @DisplayName("parseShoplineDateTime")
    class ParseDateTime {

        @Test
        @DisplayName("ISO8601带时区应正确解析")
        void shouldParseIso8601WithTimezone() throws Exception {
            var method = ThirdPartyWebsiteService.class.getDeclaredMethod("parseShoplineDateTime", String.class);
            method.setAccessible(true);
            var result = method.invoke(service, "2025-06-01T10:30:00+08:00");

            assertNotNull(result);
        }

        @Test
        @DisplayName("空字符串应返回 null（由调用方做 fallback）")
        void shouldReturnNullForBlankString() throws Exception {
            var method = ThirdPartyWebsiteService.class.getDeclaredMethod("parseShoplineDateTime", String.class);
            method.setAccessible(true);
            var result = method.invoke(service, "");

            assertNull(result);
        }
    }

    // ==================== 查询同步商城测试 ====================

    @Test
    @DisplayName("findActiveWebsites应查询AUTHED且VALID状态的商城")
    void shouldFindOnlyAuthedAndValidWebsites() {
        ThirdPartyWebsite website = ThirdPartyWebsite.builder()
                .nickName("TestShop")
                .handle("test")
                .authStatus(ThirdPartyAuthStatusEnum.AUTHED)
                .build();
        when(repository.findByStatusAndAuthStatus(StatusEnum.VALID, ThirdPartyAuthStatusEnum.AUTHED))
                .thenReturn(List.of(website));

        List<ThirdPartyWebsite> result = service.findActiveWebsites();

        assertEquals(1, result.size());
        assertEquals("TestShop", result.get(0).getNickName());
    }

    // ==================== updateLastSyncInfo 测试 ====================

    @Nested
    @DisplayName("updateLastSyncInfo")
    class UpdateLastSyncInfo {

        @Test
        @DisplayName("createdCount > 0 时 hasNewOrders 为 true，cursor 直接从 result 取")
        void shouldWriteCursorFromResult() {
            ShoplineOrderLoadResult result = ShoplineOrderLoadResult.builder()
                    .createdCount(2)
                    .cursorOrderId("ORDER-002")
                    .cursorOrderTime(LocalDateTime.of(2025, 6, 1, 12, 0))
                    .build();

            service.updateLastSyncInfo(100L, result);

            verify(repository).updateSyncInfo(
                    eq(100L),
                    any(LocalDateTime.class),
                    eq(true),
                    eq(LocalDateTime.of(2025, 6, 1, 12, 0)),
                    eq("ORDER-002")
            );
        }

        @Test
        @DisplayName("createdCount == 0 但有 cursor（全 skipped）时 hasNewOrders=false 但 cursor 推进")
        void shouldAdvanceCursorEvenWhenCreatedCountZero() {
            ShoplineOrderLoadResult result = ShoplineOrderLoadResult.builder()
                    .createdCount(0)
                    .skippedCount(2)
                    .cursorOrderId("ORDER-100")
                    .cursorOrderTime(LocalDateTime.of(2025, 6, 1, 13, 0))
                    .build();

            service.updateLastSyncInfo(100L, result);

            verify(repository).updateSyncInfo(
                    eq(100L),
                    any(LocalDateTime.class),
                    eq(false),
                    eq(LocalDateTime.of(2025, 6, 1, 13, 0)),
                    eq("ORDER-100")
            );
        }

        @Test
        @DisplayName("result 为 null 时 hasNewOrders=false 且 cursor 为 null")
        void shouldHandleNullResult() {
            service.updateLastSyncInfo(100L, null);

            verify(repository).updateSyncInfo(
                    eq(100L),
                    any(LocalDateTime.class),
                    eq(false),
                    isNull(),
                    isNull()
            );
        }

        @Test
        @DisplayName("result 中 cursor 为 null 时应传递 null（由 repository 的 COALESCE 保留旧值）")
        void shouldPassNullCursorWhenResultHasNoCursor() {
            ShoplineOrderLoadResult result = ShoplineOrderLoadResult.builder()
                    .createdCount(0)
                    .build();

            service.updateLastSyncInfo(100L, result);

            verify(repository).updateSyncInfo(
                    eq(100L),
                    any(LocalDateTime.class),
                    eq(false),
                    isNull(),
                    isNull()
            );
        }
    }

    // ==================== convertAndSaveOrders 游标策略测试 ====================

    @Nested
    @DisplayName("convertAndSaveOrders 游标策略")
    class ConvertCursor {

        private JSONObject buildBareOrder(String id, String createdAt) {
            JSONObject order = new JSONObject();
            order.set("id", id);
            order.set("created_at", createdAt);
            JSONObject clientDetails = new JSONObject();
            clientDetails.set("user_agent", "Mozilla/5.0");
            order.set("client_details", clientDetails);
            return order;
        }

        @Test
        @DisplayName("全部 created：游标推进到最大 id 与最大 created_at")
        void shouldAdvanceCursorWhenAllCreated() {
            ThirdPartyWebsiteDto websiteDto = buildWebsiteDto();
            JSONArray orders = new JSONArray();
            orders.add(buildBareOrder("10", "2026-01-01T10:00:00+08:00"));
            orders.add(buildBareOrder("30", "2026-01-01T12:00:00+08:00"));
            orders.add(buildBareOrder("20", "2026-01-01T11:00:00+08:00"));

            when(temporaryOrderService.findByOriginOrderId(anyString())).thenReturn(Optional.empty());
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(any(), anyBoolean())).thenReturn(true);

            ShoplineOrderLoadResult result = invokeConvertAndSaveOrdersAuto(websiteDto, orders);

            assertEquals("30", result.getCursorOrderId());
            assertNotNull(result.getCursorOrderTime());
            assertEquals(12, result.getCursorOrderTime().getHour());
            assertEquals(3, result.getCreatedCount());
            assertEquals(0, result.getFailedCount());
        }

        @Test
        @DisplayName("全部 skipped：游标仍推进（避免反复拉同一批）")
        void shouldAdvanceCursorWhenAllSkipped() {
            ThirdPartyWebsiteDto websiteDto = buildWebsiteDto();
            JSONArray orders = new JSONArray();
            orders.add(buildBareOrder("10", "2026-01-01T10:00:00+08:00"));
            orders.add(buildBareOrder("30", "2026-01-01T12:00:00+08:00"));

            when(temporaryOrderService.findByOriginOrderId(anyString()))
                    .thenReturn(Optional.of(cn.v7soft.dao.entities.primary.TemporaryOrder.builder().build()));

            ShoplineOrderLoadResult result = invokeConvertAndSaveOrdersAuto(websiteDto, orders);

            assertEquals("30", result.getCursorOrderId());
            assertEquals(0, result.getCreatedCount());
            assertEquals(2, result.getSkippedCount());
            assertEquals(0, result.getFailedCount());
            verify(temporaryOrderService, never()).synchronizeOrderFromExternalSystem(any(), anyBoolean());
        }

        @Test
        @DisplayName("中间出现失败单：立即终止本页，剩余订单留待下轮（游标停在失败单前）")
        void shouldStopAtFailureAndSkipRemaining() {
            ThirdPartyWebsiteDto websiteDto = buildWebsiteDto();
            JSONArray orders = new JSONArray();
            orders.add(buildBareOrder("10", "2026-01-01T10:00:00+08:00"));
            orders.add(buildBareOrder("20", "2026-01-01T11:00:00+08:00"));
            orders.add(buildBareOrder("30", "2026-01-01T12:00:00+08:00"));

            when(temporaryOrderService.findByOriginOrderId(anyString())).thenReturn(Optional.empty());
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(any(), anyBoolean()))
                    .thenReturn(true)
                    .thenThrow(new RuntimeException("模拟转换失败"));

            ShoplineOrderLoadResult result = invokeConvertAndSaveOrdersAuto(websiteDto, orders);

            assertEquals("10", result.getCursorOrderId());
            assertNotNull(result.getCursorOrderTime());
            assertEquals(10, result.getCursorOrderTime().getHour());
            assertEquals(1, result.getCreatedCount());
            assertEquals(1, result.getFailedCount());
            // 第三单（id=30）未被处理
            verify(temporaryOrderService, times(2)).synchronizeOrderFromExternalSystem(any(), anyBoolean());
        }

        @Test
        @DisplayName("第一单就失败：立即终止，游标保持 null")
        void shouldKeepCursorNullWhenFirstFails() {
            ThirdPartyWebsiteDto websiteDto = buildWebsiteDto();
            JSONArray orders = new JSONArray();
            orders.add(buildBareOrder("10", "2026-01-01T10:00:00+08:00"));
            orders.add(buildBareOrder("20", "2026-01-01T11:00:00+08:00"));

            when(temporaryOrderService.findByOriginOrderId(anyString())).thenReturn(Optional.empty());
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(any(), anyBoolean()))
                    .thenThrow(new RuntimeException("模拟转换失败"));

            ShoplineOrderLoadResult result = invokeConvertAndSaveOrdersAuto(websiteDto, orders);

            assertNull(result.getCursorOrderId());
            assertNull(result.getCursorOrderTime());
            assertEquals(1, result.getFailedCount());
            // 第二单未被处理
            verify(temporaryOrderService, times(1)).synchronizeOrderFromExternalSystem(any(), anyBoolean());
        }

        @Test
        @DisplayName("超长数字 ID：按 BigInteger 大小比较（不被字符串长度误导）")
        void shouldCompareOverflowOrderIdAsBigInteger() {
            ThirdPartyWebsiteDto websiteDto = buildWebsiteDto();
            JSONArray orders = new JSONArray();
            orders.add(buildBareOrder("21075117319644722430357079", "2026-05-06T10:00:00+08:00"));
            orders.add(buildBareOrder("9999999999999999999", "2026-05-06T12:00:00+08:00"));

            when(temporaryOrderService.findByOriginOrderId(anyString())).thenReturn(Optional.empty());
            when(temporaryOrderService.synchronizeOrderFromExternalSystem(any(), anyBoolean())).thenReturn(true);

            ShoplineOrderLoadResult result = invokeConvertAndSaveOrdersAuto(websiteDto, orders);

            assertEquals("21075117319644722430357079", result.getCursorOrderId());
        }
    }

    // ==================== 店铺封号处理测试 ====================

    @Nested
    @DisplayName("店铺封号(Store is frozen)处理")
    class StoreFrozen {

        @Test
        @DisplayName("markWebsiteFrozen 应标记 FROZEN、写入提示语并禁用店铺")
        void shouldMarkFrozenAndDisableWebsite() {
            ThirdPartyWebsite website = ThirdPartyWebsite.builder()
                    .nickName("FrozenShop")
                    .handle("frozen-shop")
                    .token("token")
                    .authStatus(ThirdPartyAuthStatusEnum.AUTHED)
                    .websiteType(WebsiteTypeEnum.SHOPLINE)
                    .status(StatusEnum.VALID)
                    .build();
            setId(website, 1L);
            when(repository.findById(1L)).thenReturn(Optional.of(website));
            when(repository.saveAndFlush(any(ThirdPartyWebsite.class))).thenAnswer(inv -> inv.getArgument(0));

            service.markWebsiteFrozen(1L);

            ArgumentCaptor<ThirdPartyWebsite> captor = ArgumentCaptor.forClass(ThirdPartyWebsite.class);
            // BaseDataRangeService.saveAndFlush 内部可能多次调用 repository.saveAndFlush，这里只关心最终落库的状态
            verify(repository, atLeastOnce()).saveAndFlush(captor.capture());
            ThirdPartyWebsite saved = captor.getValue();
            assertEquals(ThirdPartyAuthStatusEnum.FROZEN, saved.getAuthStatus());
            assertEquals("店铺已封号", saved.getAuthMessage());
            assertEquals(StatusEnum.INVALID, saved.getStatus());
        }

        @Test
        @DisplayName("loadOrders 遇到 402 Store is frozen 时应禁用店铺并抛出封号异常")
        void shouldDisableWebsiteWhenLoadOrdersHitsFrozenStore() {
            ThirdPartyWebsiteService self = installSelfSpy();
            doReturn(buildWebsiteDto()).when(self).getThirdPartyWebsiteDtoById(1L);
            doNothing().when(self).markWebsiteFrozen(1L);
            when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                    .thenThrow(storeFrozenException());

            SyncThirdPartyOrdersRequest request = new SyncThirdPartyOrdersRequest();
            request.setId("1");

            BaseException ex = assertThrows(BaseException.class,
                    () -> service.loadOrders(request, "", SyncMode.AUTO));

            assertEquals(ServiceResponseEnum.ERR_STORE_FROZEN, ex.getResponseEnum());
            assertTrue(ex.getMessage().contains("已封号"));
            verify(self).markWebsiteFrozen(1L);
            verify(self, never()).markWebsiteAuthError(anyLong(), anyString());
            // 自动同步游标不应被推进
            verify(repository, never()).updateSyncInfo(anyLong(), any(), anyBoolean(), any(), any());
        }

        @Test
        @DisplayName("loadOrders 遇到 401 时仍按 Token 失效处理，不触发封号逻辑")
        void shouldKeepAuthErrorHandlingWhenUnauthorized() {
            ThirdPartyWebsiteService self = installSelfSpy();
            doReturn(buildWebsiteDto()).when(self).getThirdPartyWebsiteDtoById(1L);
            doNothing().when(self).markWebsiteAuthError(eq(1L), anyString());
            when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                    .thenThrow(HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized", HttpHeaders.EMPTY, new byte[0], null));

            SyncThirdPartyOrdersRequest request = new SyncThirdPartyOrdersRequest();
            request.setId("1");

            assertThrows(HttpClientErrorException.class, () -> service.loadOrders(request, "", SyncMode.AUTO));

            verify(self).markWebsiteAuthError(eq(1L), contains("401"));
            verify(self, never()).markWebsiteFrozen(anyLong());
        }

        @Test
        @DisplayName("countOrders 遇到 402 Store is frozen 时应禁用店铺并抛出封号异常")
        void shouldDisableWebsiteWhenCountOrdersHitsFrozenStore() {
            ThirdPartyWebsiteService self = installSelfSpy();
            doNothing().when(self).markWebsiteFrozen(1L);
            ThirdPartyWebsite website = ThirdPartyWebsite.builder()
                    .handle("frozen-shop")
                    .token("token")
                    .authStatus(ThirdPartyAuthStatusEnum.AUTHED)
                    .websiteType(WebsiteTypeEnum.SHOPLINE)
                    .build();
            setId(website, 1L);
            when(repository.findById(1L)).thenReturn(Optional.of(website));
            when(restTemplate.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                    .thenThrow(storeFrozenException());

            CountThirdPartyOrdersRequest request = new CountThirdPartyOrdersRequest();
            request.setId("1");

            BaseException ex = assertThrows(BaseException.class, () -> service.countOrders(request));

            assertEquals(ServiceResponseEnum.ERR_STORE_FROZEN, ex.getResponseEnum());
            verify(self).markWebsiteFrozen(1L);
        }

        /**
         * 用 spy 替代 @Lazy 注入的 self 代理，便于拦截事务方法
         */
        private ThirdPartyWebsiteService installSelfSpy() {
            ThirdPartyWebsiteService self = spy(service);
            setField(service, "self", self);
            return self;
        }
    }

    // ==================== 辅助方法 ====================

    private HttpClientErrorException storeFrozenException() {
        byte[] body = "{\"errors\":\"Store is frozen!\"}".getBytes(StandardCharsets.UTF_8);
        return HttpClientErrorException.create(HttpStatus.PAYMENT_REQUIRED, "Payment Required",
                HttpHeaders.EMPTY, body, StandardCharsets.UTF_8);
    }

    private void setField(Object target, String fieldName, Object value) {
        try {
            Class<?> clazz = target.getClass();
            while (clazz != null) {
                try {
                    var field = clazz.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    field.set(target, value);
                    return;
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                }
            }
        } catch (Exception ignored) {}
    }

    private void invokeConvertAndSaveOrders(ThirdPartyWebsiteDto website, JSONArray orders) {
        try {
            var method = ThirdPartyWebsiteService.class.getDeclaredMethod(
                    "convertAndSaveOrders", ThirdPartyWebsiteDto.class, JSONArray.class, SyncMode.class, String.class);
            method.setAccessible(true);
            method.invoke(service, website, orders, SyncMode.MANUAL, null);
        } catch (Exception e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(e);
        }
    }

    private ShoplineOrderLoadResult invokeConvertAndSaveOrdersAuto(ThirdPartyWebsiteDto website, JSONArray orders) {
        try {
            var method = ThirdPartyWebsiteService.class.getDeclaredMethod(
                    "convertAndSaveOrders", ThirdPartyWebsiteDto.class, JSONArray.class, SyncMode.class, String.class);
            method.setAccessible(true);
            return (ShoplineOrderLoadResult) method.invoke(service, website, orders, SyncMode.AUTO, null);
        } catch (Exception e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(e);
        }
    }

    private void setId(Object entity, Long id) {
        try {
            Class<?> clazz = entity.getClass();
            while (clazz != null) {
                try {
                    var field = clazz.getDeclaredField("id");
                    field.setAccessible(true);
                    field.set(entity, id);
                    return;
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                }
            }
        } catch (Exception ignored) {}
    }
}
