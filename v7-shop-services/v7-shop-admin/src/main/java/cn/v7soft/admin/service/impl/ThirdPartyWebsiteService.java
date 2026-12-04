package cn.v7soft.admin.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.v7soft.admin.controller.req.CountThirdPartyOrdersRequest;
import cn.v7soft.admin.controller.req.EditTemporaryOrderRequest;
import cn.v7soft.admin.controller.req.SyncThirdPartyOrdersRequest;
import cn.v7soft.admin.controller.req.TemporaryOrderContextInfoRequest;
import cn.v7soft.admin.controller.req.TemporaryOrderDeliveryInfoRequest;
import cn.v7soft.admin.controller.req.TemporaryOrderFinancialInfoRequest;
import cn.v7soft.admin.controller.req.TemporaryOrderItemInfoRequest;
import cn.v7soft.admin.controller.req.TemporaryOrderPaymentInfoRequest;
import cn.v7soft.admin.controller.req.TemporaryOrderRiskRecordInfoRequest;
import cn.v7soft.admin.controller.resp.CountThirdPartyOrderResponse;
import cn.v7soft.admin.service.*;
import cn.v7soft.admin.service.SyncMode;
import cn.v7soft.admin.utils.OrderQueryHelper;
import cn.v7soft.admin.service.dto.AbandonedCheckoutPage;
import cn.v7soft.admin.service.dto.ShoplineOrderLoadResult;
import cn.v7soft.dao.entities.primary.ProductSKU;
import cn.v7soft.admin.service.dto.ThirdPartyWebsiteDto;
import cn.v7soft.common.service.impl.BaseDataRangeService;
import cn.v7soft.common.utils.LocalDateTimeUtils;
import cn.v7soft.core.enums.ServiceResponseEnum;
import cn.v7soft.core.enums.StatusEnum;
import cn.v7soft.dao.dto.SystemUserDto;
import cn.v7soft.dao.entities.primary.AsyncTask;
import cn.v7soft.dao.entities.primary.Country;
import cn.v7soft.dao.entities.primary.Currency;
import cn.v7soft.dao.entities.primary.Language;
import cn.v7soft.dao.entities.primary.ThirdPartyWebsite;
import cn.v7soft.dao.enums.*;
import cn.v7soft.dao.entities.primary.SystemUser;
import cn.v7soft.dao.repositories.primary.AsyncTaskRepository;
import cn.v7soft.dao.repositories.primary.SystemUserRepository;
import cn.v7soft.dao.repositories.primary.ThirdPartyWebsiteRepository;
import lombok.extern.slf4j.Slf4j;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.springframework.data.domain.PageRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class ThirdPartyWebsiteService extends BaseDataRangeService<ThirdPartyWebsite, ThirdPartyWebsiteRepository> implements IThirdPartyWebsiteService {
    private static final String API_VERSION = "v20260901";
    private static final ZoneOffset ABANDONED_CHECKOUT_TIME_OFFSET = ZoneOffset.ofHours(8);
    private static final Duration ABANDONED_CHECKOUT_INTERVAL = Duration.ofMinutes(1);
    private static final Duration ABANDONED_CHECKOUT_LOOKBACK = Duration.ofMinutes(15);
    private static final String METAFIELD_NAMESPACE = "xyz";
    private static final String METAFIELD_KEY_CN_PRODUCT_NAME = "cn_product_name";
    private static final String METAFIELD_KEY_WAYBILL_PRODUCT_NAME = "waybill_product_name";
    private static final String METAFIELD_KEY_OWNER_NAME = "owner_name";
    private static final String METAFIELD_KEY_OWNER_TELEPHONE = "owner_telephone";
    private static final String METAFIELD_KEY_SKU_CODE = "sku_code";
    private static final String METAFIELD_KEY_SKU_CODE_HIGH = "sku_code_high";
    private static final Pattern LINK_PAGE_INFO_PATTERN = Pattern.compile("<[^>]*[?&]page_info=([^&>]+)[^>]*>;\\s*rel=\"next\"");
    private static final Pattern LOCALE_PATTERN = Pattern.compile("([a-z]{2})[_-]([A-Z]{2})");
    private static final String STORE_FROZEN_MESSAGE = "店铺已封号";
    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    /** 删除时 handle 后缀分隔符，真实 handle 不含 '#'，不会与之冲突 */
    private static final String DELETED_HANDLE_SEPARATOR = "#DELETED#";
    /** 删除时写入的 token 占位前缀（token 列 NOT NULL + 唯一） */
    private static final String DELETED_TOKEN_PREFIX = "DELETED:";

    private final RestTemplate restTemplate;
    private final AsyncTaskRepository asyncTaskRepository;
    private final ITaskExecutorService taskExecutorService;
    private final ICurrencyService currencyService;
    private final ILanguageService languageService;
    private final ICountryService countryService;
    private final ITemporaryOrderService temporaryOrderService;
    private final IProductSKUService productSKUService;
    private final SystemUserRepository systemUserRepository;

    @Autowired
    @Lazy
    private ThirdPartyWebsiteService self;

    @Autowired
    @Lazy
    private IShopifyOrderSyncService shopifyOrderSyncService;

    public ThirdPartyWebsiteService(ThirdPartyWebsiteRepository repository,
                                    RestTemplate restTemplate,
                                    AsyncTaskRepository asyncTaskRepository,
                                    ITaskExecutorService taskExecutorService,
                                    ICurrencyService currencyService,
                                    ILanguageService languageService,
                                    ICountryService countryService,
                                    ITemporaryOrderService temporaryOrderService,
                                    IProductSKUService productSKUService,
                                    SystemUserRepository systemUserRepository) {
        super(repository);
        this.restTemplate = restTemplate;
        this.asyncTaskRepository = asyncTaskRepository;
        this.taskExecutorService = taskExecutorService;
        this.currencyService = currencyService;
        this.languageService = languageService;
        this.countryService = countryService;
        this.temporaryOrderService = temporaryOrderService;
        this.productSKUService = productSKUService;
        this.systemUserRepository = systemUserRepository;
    }

    // ==================== 公开接口 ====================

    @Override
    public Optional<ThirdPartyWebsite> getByToken(String token) {
        return repository.findByToken(token);
    }

    @Override
    public Optional<ThirdPartyWebsite> getByHandle(String handle) {
        return repository.findByHandle(handle);
    }

    /**
     * 软删除，同时把 handle、token 改写为占位值：两列是跨租户的全局唯一索引，
     * 原值留在已删除记录上会导致该店铺再也无法被任何租户添加
     */
    @Override
    @Transactional
    public void deleteAll(List<Long> ids) {
        for (Long id : ids) {
            ThirdPartyWebsite website = getById(id);
            website.setHandle(deletedHandle(website.getHandle(), id));
            website.setToken(deletedToken(id));
            website.setStatus(StatusEnum.DELETED);
            repository.saveAndFlush(website);
        }
    }

    static String deletedHandle(String handle, Long id) {
        return handle + DELETED_HANDLE_SEPARATOR + id;
    }

    static String deletedToken(Long id) {
        return DELETED_TOKEN_PREFIX + id;
    }

    @Override
    public CountThirdPartyOrderResponse countOrders(CountThirdPartyOrdersRequest request) {
        ThirdPartyWebsite website = getById(request.getIdLongValue());
        if (website.getWebsiteType() == WebsiteTypeEnum.SHOPIFY) {
            return shopifyOrderSyncService.countOrders(website, request);
        }
        ServiceResponseEnum.ERR_TOKEN_EMPTY.notBlank(website.getToken(), request.getId());

        String url = buildApiUrl(website.getHandle(), "orders/count.json");
        UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl(url);
        if (request.getCreateAtMin() != null) {
            builder.queryParam("created_at_min", LocalDateTimeUtils.formatZone8(request.getCreateAtMin()));
        }
        if (request.getCreateAtMax() != null) {
            builder.queryParam("created_at_max", LocalDateTimeUtils.formatZone8(request.getCreateAtMax()));
        }
        URI uri = builder.build().toUri();

        ResponseEntity<String> response;
        try {
            response = callShoplineApi(website.getHandle(),
                    () -> restTemplate.exchange(uri, HttpMethod.GET, buildHttpEntity(website.getToken()), String.class));
        } catch (HttpClientErrorException e) {
            if (isStoreFrozen(e)) {
                log.warn("Shopline store is frozen, disabling website: websiteId={}, handle={}, status={}, body={}",
                        website.getId(), website.getHandle(), e.getStatusCode().value(), e.getResponseBodyAsString());
                self.markWebsiteFrozen(website.getId());
                throw ServiceResponseEnum.ERR_STORE_FROZEN.newException(e, website.getHandle());
            }
            throw e;
        }

        String errors = "status: " + response.getStatusCode();
        if (StrUtil.isNotBlank(response.getBody())) {
            JSONObject body = JSONUtil.parseObj(response.getBody());
            if (body.containsKey("count")) {
                boolean syncAbandonedCheckouts = Boolean.TRUE.equals(website.getSyncAbandonedCheckouts());
                return CountThirdPartyOrderResponse.builder()
                        .count(body.get("count", Integer.class))
                        .syncAbandonedCheckouts(syncAbandonedCheckouts)
                        .abandonedCount(syncAbandonedCheckouts ? countShoplineAbandonedCheckouts(website, request) : null)
                        .build();
            }
            if (body.containsKey("errors")) {
                errors = body.get("errors", String.class);
            }
        }
        throw ServiceResponseEnum.ERR_TOKEN_INVALID.newException(request.getIdLongValue(), errors);
    }

    private Long countShoplineAbandonedCheckouts(ThirdPartyWebsite website, CountThirdPartyOrdersRequest request) {
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromHttpUrl(buildApiUrl(website.getHandle(), "orders/abandoned_orders/count.json"));
        addShoplineAbandonedFilters(builder, request.getCreateAtMin(), request.getCreateAtMax(), SyncMode.MANUAL);
        URI uri = builder.build(true).toUri();
        try {
            ResponseEntity<String> response = callShoplineApi(website.getHandle(), () ->
                    restTemplate.exchange(uri, HttpMethod.GET, buildHttpEntity(website.getToken()), String.class));
            JSONObject body = StrUtil.isBlank(response.getBody()) ? null : JSONUtil.parseObj(response.getBody());
            Long count = body == null || body.containsKey("errors") ? null : body.getLong("count");
            if (count == null || count < 0) {
                throw new IllegalStateException("SHOPLINE 弃单数量返回不完整");
            }
            return count;
        } catch (RuntimeException e) {
            log.warn("SHOPLINE abandoned checkout count unavailable: websiteId={}, handle={}",
                    website.getId(), website.getHandle(), e);
            return null;
        }
    }

    /**
     * 拉取订单并写入临时表，返回下一页的 page_info（null 表示没有更多页）
     */
    @Override
    public ShoplineOrderLoadResult loadOrders(SyncThirdPartyOrdersRequest request, String pageInfo, SyncMode syncMode) {
        boolean isAutoSync = syncMode == SyncMode.AUTO;
        ThirdPartyWebsiteDto websiteDto = self.getThirdPartyWebsiteDtoById(request.getIdLongValue());
        if (websiteDto.getWebsiteType() == WebsiteTypeEnum.SHOPIFY) {
            return shopifyOrderSyncService.loadOrders(websiteDto, request, pageInfo, syncMode);
        }
        ServiceResponseEnum.ERR_TOKEN_EMPTY.notBlank(websiteDto.getToken(), request.getId());

        String url = buildApiUrl(websiteDto.getHandle(), "orders.json");
        UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl(url);

        if (StrUtil.isNotBlank(pageInfo)) {
            builder.queryParam("page_info", pageInfo);
        } else {
            builder.queryParam("sort_condition", "order_at:asc,id:asc");
            if (request.getCreateAtMin() != null) {
                builder.queryParam("created_at_min", LocalDateTimeUtils.formatZone8(request.getCreateAtMin()));
            }
            if (request.getCreateAtMax() != null) {
                builder.queryParam("created_at_max", LocalDateTimeUtils.formatZone8(request.getCreateAtMax()));
            }
            if (isAutoSync && StrUtil.isNotBlank(websiteDto.getLastSyncOrderId())) {
                builder.queryParam("since_id", websiteDto.getLastSyncOrderId());
            }
        }
        builder.queryParam("limit", "100");
        URI uri = builder.build().toUri();
        ResponseEntity<String> response;
        try {
            response = callShoplineApi(websiteDto.getHandle(),
                    () -> restTemplate.exchange(uri, HttpMethod.GET, buildHttpEntity(websiteDto.getToken()), String.class));
        } catch (HttpClientErrorException e) {
            int statusCode = e.getStatusCode().value();
            if (isStoreFrozen(e)) {
                // 店铺已被 Shopline 封号：直接禁用该店铺，后续自动同步不再调度
                log.warn("Shopline store is frozen, disabling website: websiteId={}, handle={}, syncMode={}, status={}, body={}",
                        websiteDto.getId(), websiteDto.getHandle(), syncMode, statusCode, e.getResponseBodyAsString());
                self.markWebsiteFrozen(request.getIdLongValue());
                throw ServiceResponseEnum.ERR_STORE_FROZEN.newException(e, websiteDto.getHandle());
            }
            if (statusCode == 401 || statusCode == 403) {
                self.markWebsiteAuthError(request.getIdLongValue(), "Token无效或已过期 (HTTP " + statusCode + ")");
            }
            log.error("Shopline order sync page request failed: websiteId={}, handle={}, syncMode={}, status={}, uri={}",
                    websiteDto.getId(), websiteDto.getHandle(), syncMode, statusCode, uri, e);
            throw e;
        }

        if (StrUtil.isBlank(response.getBody())) {
            return ShoplineOrderLoadResult.empty(null);
        }

        JSONObject body = JSONUtil.parseObj(response.getBody());
        if (body.containsKey("errors")) {
            String errors = body.get("errors", String.class);
            throw ServiceResponseEnum.ERR_TOKEN_INVALID.newException(request.getIdLongValue(), errors);
        }

        JSONArray orders = body.getJSONArray("orders");
        String nextPageInfoFromHeader = extractNextPageInfo(response.getHeaders());
        ShoplineOrderLoadResult pageResult = ShoplineOrderLoadResult.empty(nextPageInfoFromHeader);
        if (orders != null && !orders.isEmpty()) {
            pageResult = convertAndSaveOrders(websiteDto, orders, syncMode, nextPageInfoFromHeader);
        }
        if (isAutoSync) {
            self.updateLastSyncInfo(request.getIdLongValue(), pageResult);
        }

        return pageResult;
    }

    @Override
    @Transactional
    public Long submitSyncOrders(SyncThirdPartyOrdersRequest request) {
        AsyncTask asyncTask = AsyncTask.builder()
                .taskType(TaskType.THIRD_PARTY_ORDER_SYNC)
                .state(TaskState.PENDING)
                .progress(0)
                .parameters(JSONUtil.toJsonStr(request))
                .build()
                .fillOwner();
        asyncTask = asyncTaskRepository.saveAndFlush(asyncTask);
        taskExecutorService.submitAsyncTask(asyncTask.getId());
        return asyncTask.getId();
    }

    /**
     * 验证 Shopline Token 有效性，更新 authStatus 和 authMessage
     */
    @Override
    @Transactional
    public void verifyAndUpdateAuthStatus(ThirdPartyWebsite website) {
        if (website.getWebsiteType() != WebsiteTypeEnum.SHOPLINE) {
            return;
        }
        try {
            String url = buildApiUrl(website.getHandle(), "orders/count.json");
            URI uri = UriComponentsBuilder.fromHttpUrl(url).build().toUri();
            ResponseEntity<String> response = callShoplineApi(website.getHandle(),
                    () -> restTemplate.exchange(uri, HttpMethod.GET, buildHttpEntity(website.getToken()), String.class));

            if (response.getStatusCode().is2xxSuccessful()) {
                website.setAuthStatus(ThirdPartyAuthStatusEnum.AUTHED);
                website.setAuthMessage(null);
            } else {
                website.setAuthStatus(ThirdPartyAuthStatusEnum.ERROR);
                website.setAuthMessage("API响应异常: HTTP " + response.getStatusCode().value());
            }
        } catch (HttpClientErrorException e) {
            if (isStoreFrozen(e)) {
                applyFrozenStatus(website);
                return;
            }
            website.setAuthStatus(ThirdPartyAuthStatusEnum.ERROR);
            int code = e.getStatusCode().value();
            if (code == 401 || code == 403) {
                website.setAuthMessage("Token无效或已过期");
            } else {
                website.setAuthMessage("API错误: HTTP " + code);
            }
        } catch (ResourceAccessException e) {
            website.setAuthStatus(ThirdPartyAuthStatusEnum.ERROR);
            website.setAuthMessage("无法连接到Shopline，请检查Handle是否正确");
        } catch (Exception e) {
            website.setAuthStatus(ThirdPartyAuthStatusEnum.ERROR);
            website.setAuthMessage("验证失败: " + e.getMessage());
        }
    }

    @Override
    public List<ThirdPartyWebsite> findActiveWebsites() {
        // Shopify 商城由独立的 ShopifyOrderSyncExecutor 调度，这里排除
        return repository.findByStatusAndAuthStatus(StatusEnum.VALID, ThirdPartyAuthStatusEnum.AUTHED).stream()
                .filter(website -> website.getWebsiteType() != WebsiteTypeEnum.SHOPIFY)
                .toList();
    }

    @Override
    @Transactional
    public void updateLastManualSyncTime(Long websiteId) {
        repository.updateLastManualSyncTime(websiteId, LocalDateTime.now());
    }


    @Override
    @Transactional
    public ThirdPartyWebsiteDto getThirdPartyWebsiteDtoById(Long id) {
        ThirdPartyWebsite website = getById(id);
        return ThirdPartyWebsiteDto.convert(website);
    }

    @Override
    public int syncAbandonedCheckouts(SyncThirdPartyOrdersRequest request) {
        ThirdPartyWebsiteDto website = self.getThirdPartyWebsiteDtoById(request.getIdLongValue());
        return syncAbandonedCheckouts(website, request.getCreateAtMin(), request.getCreateAtMax(), SyncMode.MANUAL);
    }

    @Override
    public void syncAbandonedCheckoutsAutomatically(ThirdPartyWebsite website) {
        if (!Boolean.TRUE.equals(website.getSyncAbandonedCheckouts())) {
            return;
        }
        LocalDateTime until = LocalDateTime.now(ABANDONED_CHECKOUT_TIME_OFFSET).withNano(0);
        LocalDateTime checkpoint = website.getLastAbandonedCheckoutSyncTime();
        if (checkpoint != null && Duration.between(checkpoint, until).compareTo(ABANDONED_CHECKOUT_INTERVAL) < 0) {
            return;
        }
        LocalDateTime boundAt = website.getInstalledAt() != null ? website.getInstalledAt() : website.getCreateTime();
        LocalDateTime from = checkpoint != null ? checkpoint.minus(ABANDONED_CHECKOUT_LOOKBACK) : boundAt;
        if (from == null) {
            from = until.minus(ABANDONED_CHECKOUT_LOOKBACK);
        }
        ThirdPartyWebsiteDto websiteDto = self.getThirdPartyWebsiteDtoById(website.getId());
        if (websiteDto.isSyncAbandonedCheckouts()) {
            syncAbandonedCheckouts(websiteDto, from, until, SyncMode.AUTO);
            repository.updateLastAbandonedCheckoutSyncTime(website.getId(), until);
        }
    }

    private int syncAbandonedCheckouts(ThirdPartyWebsiteDto website, LocalDateTime from, LocalDateTime until,
                                       SyncMode mode) {
        if (!website.isSyncAbandonedCheckouts() || (from != null && until != null && from.isAfter(until))) {
            return 0;
        }
        int created = 0;
        String cursor = null;
        Set<String> cursors = new HashSet<>();
        ShoplineCheckoutVariantLookup shoplineVariants = new ShoplineCheckoutVariantLookup(website);
        do {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("弃单同步已中断");
            }
            AbandonedCheckoutPage page = website.getWebsiteType() == WebsiteTypeEnum.SHOPIFY
                    ? shopifyOrderSyncService.loadAbandonedCheckouts(website, from, until, mode, cursor)
                    : loadShoplineAbandonedCheckouts(website, from, until, mode, cursor, shoplineVariants);
            created += page.createdCount();
            cursor = page.nextCursor();
            if (cursor != null && !cursors.add(cursor)) {
                throw new IllegalStateException("弃单列表返回了重复的分页游标");
            }
        } while (cursor != null);
        return created;
    }

    private AbandonedCheckoutPage loadShoplineAbandonedCheckouts(ThirdPartyWebsiteDto website, LocalDateTime from,
                                                                LocalDateTime until, SyncMode mode, String cursor,
                                                                ShoplineCheckoutVariantLookup variants) {
        ServiceResponseEnum.ERR_TOKEN_EMPTY.notBlank(website.getToken(), website.getId());
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromHttpUrl(buildApiUrl(website.getHandle(), "orders/abandoned_orders.json"))
                .queryParam("limit", 100);
        if (cursor != null) {
            builder.queryParam("page_info", cursor);
        } else {
            addShoplineAbandonedFilters(builder, from, until, mode);
        }

        URI uri = builder.build(true).toUri();
        ResponseEntity<String> response;
        try {
            response = callShoplineApi(website.getHandle(), () ->
                    restTemplate.exchange(uri, HttpMethod.GET, buildHttpEntity(website.getToken()), String.class));
        } catch (HttpClientErrorException e) {
            throw new IllegalStateException("SHOPLINE 弃单查询失败 (HTTP " + e.getStatusCode().value() + ")", e);
        }
        JSONObject body = StrUtil.isBlank(response.getBody()) ? null : JSONUtil.parseObj(response.getBody());
        JSONArray checkouts = body == null || body.containsKey("errors") ? null : body.getJSONArray("abandoned_orders");
        if (checkouts == null) {
            throw new IllegalStateException("SHOPLINE 弃单列表返回不完整");
        }
        int created = 0;
        Map<String, List<AbandonedCheckoutMapping.Variant>> variantsCache = new HashMap<>();
        for (int i = 0; i < checkouts.size(); i++) {
            JSONObject checkout = checkouts.getJSONObject(i);
            if (!"open".equals(checkout.getStr("status")) || StrUtil.isNotBlank(checkout.getStr("completed_at"))
                    || "recovered".equals(checkout.getStr("recovery_status"))) {
                continue;
            }
            AbandonedCheckoutMapping.checkoutId(checkout.getStr("id"));
            checkout.set("current_total_price", checkout.getStr("total_price"));
            checkout.set("current_total_discounts", checkout.getStr("total_discounts"));
            checkout.set("current_total_tax", checkout.getStr("total_tax"));
            checkout.set("currency", StrUtil.blankToDefault(checkout.getStr("presentment_currency"), checkout.getStr("currency")));
            checkout.set("buyer_note", checkout.getStr("note"));
            var lineSkus = AbandonedCheckoutMapping.mapLineSkus(checkout, WebsiteTypeEnum.SHOPLINE, productId ->
                    variantsCache.computeIfAbsent(productId, variants::load));
            if (convertShoplineOrderToTemporary(website, website.getOwner(), checkout, true, lineSkus, mode)) {
                created++;
            }
        }
        return new AbandonedCheckoutPage(extractNextPageInfo(response.getHeaders()), created);
    }

    private void addShoplineAbandonedFilters(UriComponentsBuilder builder, LocalDateTime from, LocalDateTime until, SyncMode mode) {
        builder.queryParam("status", "open");
        String field = mode == SyncMode.AUTO ? "updated_at" : "created_at";
        if (from != null) {
            builder.queryParam(field + "_min", from.atOffset(ABANDONED_CHECKOUT_TIME_OFFSET).toInstant());
        }
        if (until != null) {
            builder.queryParam(field + "_max", until.atOffset(ABANDONED_CHECKOUT_TIME_OFFSET).toInstant());
        }
    }

    private final class ShoplineCheckoutVariantLookup {
        private final ThirdPartyWebsiteDto website;
        private boolean permissionDenied;

        private ShoplineCheckoutVariantLookup(ThirdPartyWebsiteDto website) {
            this.website = website;
        }

        private List<AbandonedCheckoutMapping.Variant> load(String productId) {
            if (permissionDenied) {
                return List.of();
            }
            try {
                return fetchCheckoutVariants(website, productId);
            } catch (HttpClientErrorException.Forbidden e) {
                if (!StrUtil.containsIgnoreCase(e.getResponseBodyAsString(), "ACCESS_TOKEN is no permission")) {
                    throw e;
                }
                permissionDenied = true;
                log.warn("SHOPLINE checkout variant lookup forbidden: websiteId={}, handle={}, productId={}, "
                                + "requiredScope=read_products, status=403; importing checkouts with unresolved SKUs",
                        website.getId(), website.getHandle(), productId);
                return List.of();
            }
        }
    }

    private List<AbandonedCheckoutMapping.Variant> fetchCheckoutVariants(ThirdPartyWebsiteDto website, String productId) {
        List<AbandonedCheckoutMapping.Variant> variants = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        do {
            UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl(buildApiUrl(website.getHandle(), "products"))
                    .pathSegment(productId, "variants.json").queryParam("limit", 250);
            if (cursor == null) {
                builder.queryParam("fields", "id,sku");
            } else {
                builder.queryParam("page_info", cursor);
            }
            URI uri = builder.build(true).toUri();
            ResponseEntity<String> response;
            try {
                response = callShoplineApi(website.getHandle(), () ->
                        restTemplate.exchange(uri, HttpMethod.GET, buildHttpEntity(website.getToken()), String.class));
            } catch (HttpClientErrorException.NotFound e) {
                log.warn("SHOPLINE checkout product not found: websiteId={}, productId={}", website.getId(), productId);
                return List.of();
            }
            JSONObject body = StrUtil.isBlank(response.getBody()) ? null : JSONUtil.parseObj(response.getBody());
            JSONArray nodes = body == null || body.containsKey("errors") ? null : body.getJSONArray("variants");
            if (nodes == null) {
                throw new IllegalStateException("SHOPLINE 弃单商品款式列表返回不完整: " + productId);
            }
            for (int i = 0; i < nodes.size(); i++) {
                JSONObject variant = nodes.getJSONObject(i);
                variants.add(new AbandonedCheckoutMapping.Variant(variant.getStr("id"), variant.getStr("sku")));
            }
            cursor = extractNextPageInfo(response.getHeaders());
            if (cursor != null && !seenCursors.add(cursor)) {
                throw new IllegalStateException("SHOPLINE 弃单商品款式列表返回了重复的分页游标: " + productId);
            }
        } while (cursor != null);
        return variants;
    }

    // ==================== 内部方法 ====================

    private String buildApiUrl(String handle, String endpoint) {
        return "https://" + handle + ".myshopline.com/admin/openapi/" + API_VERSION + "/" + endpoint;
    }

    private HttpEntity<String> buildHttpEntity(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(Collections.singletonList(MediaType.APPLICATION_JSON));
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("Authorization", "Bearer " + token);
        return new HttpEntity<>(headers);
    }

    private String extractNextPageInfo(HttpHeaders headers) {
        List<String> linkHeaders = headers.get("link");
        if (linkHeaders == null || linkHeaders.isEmpty()) {
            return null;
        }
        for (String link : linkHeaders) {
            Matcher matcher = LINK_PAGE_INFO_PATTERN.matcher(link);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return null;
    }

    /**
     * @return 实际新增的订单数（已存在的重复订单不计入）
     */
    private ShoplineOrderLoadResult convertAndSaveOrders(ThirdPartyWebsiteDto website, JSONArray orders, SyncMode syncMode, String nextPageInfo) {
        SystemUserDto owner = website.getOwner();
        int successCount = 0;
        int failedCount = 0;
        int skippedCount = 0;
        int createdCount = 0;
        boolean updateExisting = syncMode == SyncMode.MANUAL;

        // 保守策略游标：仅记录已成功处理（created/skipped）的最大 id；
        // 一旦遇到失败单立即终止本页处理，剩余订单留待下一轮重新拉取，
        // 既能避免失败单被游标跳过造成永久漏单，也能避免系统性故障下的连锁失败。
        String cursorOrderId = null;
        LocalDateTime cursorOrderTime = null;
        boolean abortedByFailure = false;
        int processedIndex = 0;

        for (int i = 0; i < orders.size(); i++) {
            JSONObject order = orders.getJSONObject(i);
            String originOrderId = order.getStr("id");
            try {
                if (!updateExisting && StrUtil.isNotBlank(originOrderId)
                        && temporaryOrderService.findByOriginOrderId(originOrderId).isPresent()) {
                    skippedCount++;
                } else {
                    if (convertShoplineOrderToTemporary(website, owner, order, updateExisting)) {
                        createdCount++;
                    }
                    successCount++;
                }
            } catch (Exception e) {
                failedCount++;
                abortedByFailure = true;
                log.error("Shopline order sync failed: websiteId={}, handle={}, syncMode={}, orderIndex={}/{}, orderId={}, orderName={}, createdAt={}, financialStatus={}, fulfillmentStatus={}",
                        website.getId(), website.getHandle(), syncMode, i, orders.size(), order.getStr("id"), order.getStr("name"),
                        order.getStr("created_at"), order.getStr("financial_status"), order.getStr("fulfillment_status"), e);
                break;
            }
            processedIndex = i + 1;

            if (originOrderId != null && (cursorOrderId == null || compareShoplineOrderId(originOrderId, cursorOrderId) > 0)) {
                cursorOrderId = originOrderId;
            }
            LocalDateTime createdAt = parseShoplineDateTime(order.getStr("created_at"));
            if (createdAt != null && (cursorOrderTime == null || createdAt.isAfter(cursorOrderTime))) {
                cursorOrderTime = createdAt;
            }
        }

        if (abortedByFailure) {
            int remaining = orders.size() - processedIndex - 1;
            log.warn("Shopline order sync aborted by failure: websiteId={}, handle={}, syncMode={}, created={}, skipped={}, failed={}, remainingForNextRound={}, cursorOrderId={}",
                    website.getId(), website.getHandle(), syncMode, createdCount, skippedCount, failedCount, remaining, cursorOrderId);
        }
        return ShoplineOrderLoadResult.builder()
                .nextPageInfo(nextPageInfo)
                .fetchedCount(orders.size())
                .successCount(successCount)
                .failedCount(failedCount)
                .skippedCount(skippedCount)
                .createdCount(createdCount)
                .cursorOrderId(cursorOrderId)
                .cursorOrderTime(cursorOrderTime)
                .build();
    }
    private boolean convertShoplineOrderToTemporary(ThirdPartyWebsiteDto website, SystemUserDto owner, JSONObject order, boolean updateExisting) {
        return convertShoplineOrderToTemporary(website, owner, order, updateExisting, null, null);
    }

    private boolean convertShoplineOrderToTemporary(ThirdPartyWebsiteDto website, SystemUserDto owner,
                                                   JSONObject order, boolean updateExisting,
                                                   List<AbandonedCheckoutMapping.LineSku> checkoutSkus, SyncMode checkoutMode) {
        boolean abandonedCheckout = checkoutSkus != null;
        CurrencyMode currencyMode = website.getCurrencyMode() != null ? website.getCurrencyMode() : CurrencyMode.SHOP_MONEY;
        String moneyKey = currencyMode == CurrencyMode.PRESENTMENT_MONEY ? "presentment_money" : "shop_money";
        List<JSONObject> lineItems = collectOrderLineItems(order, moneyKey, abandonedCheckout);

        // 收集 line_items 中所有不重复的 Shopline product_id，批量获取 metafields
        Map<String, Map<String, String>> productMetafieldsMap = fetchMetafieldsForLineItems(
                website.getHandle(), website.getToken(), lineItems);

        EditTemporaryOrderRequest request = new EditTemporaryOrderRequest();
        request.setCompanyId(owner.getCompanyId());
        request.setFrom(website.getNickName() + "-SHOPLINE");
        request.setFromUrl(StrUtil.blankToDefault(order.getStr("landing_site"), ""));
        request.setPlatform(WebsiteTypeEnum.SHOPLINE);
        request.setOriginOrderId(order.getStr("id"));
        String createdAt = order.getStr("created_at");
        LocalDateTime orderTime = abandonedCheckout
                ? parseAbandonedCheckoutDateTime(createdAt)
                : parseShoplineDateTime(createdAt);
        request.setOrderTime(orderTime != null ? orderTime : LocalDateTime.now());

        TemporaryOrderDeliveryInfoRequest deliveryInfo = buildDeliveryInfo(order);
        if (abandonedCheckout) {
            deliveryInfo.setPhone(StrUtil.blankToDefault(deliveryInfo.getPhone(), order.getStr("phone", "")));
            deliveryInfo.setEmail(StrUtil.blankToDefault(deliveryInfo.getEmail(), order.getStr("email", "")));
            request.setOriginUpdatedAt(parseAbandonedCheckoutDateTime(order.getStr("updated_at")));
            request.setAbandonedCheckout(true);
            request.setManualAbandonedCheckoutSync(checkoutMode == SyncMode.MANUAL);
        }
        request.setDeliveryInfo(deliveryInfo);
        request.setFinancialInfo(buildFinancialInfo(order, moneyKey));
        request.setPaymentInfo(buildPaymentInfo(order));
        request.setContextInfo(buildContextInfo(website, owner, order, moneyKey));
        request.setRiskInfo(buildRiskInfo(order));
        request.setItemInfos(buildItemInfos(lineItems, moneyKey, owner, productMetafieldsMap, abandonedCheckout));

        // 归属人优先级：归属人账号(telephone) > 归属人(name) > 第三方商城归属(website owner)
        applyOwnerFromMetafields(request.getContextInfo(), lineItems, productMetafieldsMap);

        if (abandonedCheckout) {
            AbandonedCheckoutMapping.logMapping(request, checkoutSkus);
        }
        return temporaryOrderService.synchronizeOrderFromExternalSystem(request, updateExisting);
    }

    private TemporaryOrderDeliveryInfoRequest buildDeliveryInfo(JSONObject order) {
        TemporaryOrderDeliveryInfoRequest info = new TemporaryOrderDeliveryInfoRequest();
        info.setRemark(StrUtil.blankToDefault(order.getStr("buyer_note"), ""));

        JSONObject addr = order.getJSONObject("shipping_address");
        if (addr != null) {
            info.setFirstName(StrUtil.blankToDefault(addr.getStr("first_name"), ""));
            info.setLastName(StrUtil.blankToDefault(addr.getStr("last_name"), ""));
            info.setPhone(StrUtil.blankToDefault(addr.getStr("phone"), ""));
            info.setProvince(StrUtil.blankToDefault(addr.getStr("province"), ""));
            info.setCity(StrUtil.blankToDefault(addr.getStr("city"), ""));
            info.setDistrict("");
            info.setPostalCode(StrUtil.blankToDefault(addr.getStr("zip"), ""));
            String address2 = StrUtil.blankToDefault(addr.getStr("address2"), "");
            String address1 = StrUtil.blankToDefault(addr.getStr("address1"), "");
            info.setAddress(address1 + (StrUtil.isNotBlank(address2) ? " /" + address2 : ""));
        } else {
            JSONObject customer = order.getJSONObject("customer");
            if (customer != null) {
                info.setFirstName(StrUtil.blankToDefault(customer.getStr("first_name"), ""));
                info.setLastName(StrUtil.blankToDefault(customer.getStr("last_name"), ""));
                info.setPhone(StrUtil.blankToDefault(customer.getStr("phone"), ""));
            }
        }

        JSONObject customer = order.getJSONObject("customer");
        if (customer != null) {
            info.setEmail(StrUtil.blankToDefault(customer.getStr("email"), ""));
        }
        info.setReceiveUpdates(false);
        info.setRemoteArea(false);
        return info;
    }

    private TemporaryOrderFinancialInfoRequest buildFinancialInfo(JSONObject order, String moneyKey) {
        TemporaryOrderFinancialInfoRequest info = new TemporaryOrderFinancialInfoRequest();
        info.setTotalAmount(extractMoneyAmount(order, "current_total_price_set", moneyKey, "current_total_price"));
        info.setDiscountAmount(extractMoneyAmount(order, "current_total_discounts_set", moneyKey, "current_total_discounts"));
        info.setTaxAmount(extractMoneyAmount(order, "current_total_tax_set", moneyKey, "current_total_tax"));

        BigDecimal shippingFee = BigDecimal.ZERO;
        JSONArray shippingLines = order.getJSONArray("shipping_lines");
        if (shippingLines != null) {
            for (int i = 0; i < shippingLines.size(); i++) {
                JSONObject line = shippingLines.getJSONObject(i);
                if (line != null) {
                    JSONObject priceSet = line.getJSONObject("price_set");
                    if (priceSet != null) {
                        shippingFee = shippingFee.add(extractAmountFromMoneySet(priceSet, moneyKey));
                    } else {
                        String price = line.getStr("price");
                        if (price != null && !"0.00".equals(price)) {
                            shippingFee = shippingFee.add(new BigDecimal(price));
                        }
                    }
                }
            }
        }
        info.setShippingFee(shippingFee);
        return info;
    }

    private TemporaryOrderPaymentInfoRequest buildPaymentInfo(JSONObject order) {
        TemporaryOrderPaymentInfoRequest info = new TemporaryOrderPaymentInfoRequest();
        info.setPaymentMethod(PaymentMethod.COD);
        info.setPaymentStatus(PaymentStatus.convertFromShopline(order.getStr("financial_status")));
        info.setPaymentTime(LocalDateTime.now());
        return info;
    }

    private TemporaryOrderContextInfoRequest buildContextInfo(ThirdPartyWebsiteDto website, SystemUserDto owner, JSONObject order, String moneyKey) {
        TemporaryOrderContextInfoRequest info = new TemporaryOrderContextInfoRequest();
        info.setSalesUid(owner.getLongId());
        info.setSalesPerson(owner.getName());
        info.setDepartmentId(owner.getDepartmentId());
        info.setDepartment(StrUtil.blankToDefault(owner.getDepartmentName(), ""));
        info.setWebsiteId(website.getLongId());
        info.setWebsiteName(website.getNickName());
        info.setWebsiteUrl(OrderQueryHelper.extractHost("https://" + website.getHandle() + ".myshopline.com/admin"));
        info.setAddressRule("");
        info.setPhoneRule("");

        String currencyCode = extractCurrencyCode(order, moneyKey);
        if (StrUtil.isNotBlank(currencyCode)) {
            Optional<Currency> currencyOpt = currencyService.getByCode(currencyCode.trim().toUpperCase());
            if (currencyOpt.isPresent()) {
                Currency currency = currencyOpt.get();
                info.setCurrencyId(currency.getId());
                info.setCurrencyCode(currency.getCode());
                info.setCurrencySymbol(currency.getSymbol());
                info.setCurrencyName(currency.getName());
                info.setCurrencyFractionDigits(currency.getFractionDigits());
                info.setCurrencyExchangeRate(currency.getExchangeRate());
            } else {
                info.setCurrencyCode(currencyCode.trim().toUpperCase());
            }
        }

        String customerLocale = order.getStr("customer_locale");
        if (StrUtil.isNotBlank(customerLocale)) {
            Matcher matcher = LOCALE_PATTERN.matcher(customerLocale);
            if (matcher.find()) {
                String langCode = matcher.group(1);
                String localeCountryCode = matcher.group(2);

                Optional<Language> langOpt = languageService.getByCode(langCode);
                if (langOpt.isPresent()) {
                    Language language = langOpt.get();
                    info.setLanguageId(String.valueOf(language.getId()));
                    info.setLanguage(language.getName());
                    info.setLanguageCode(language.getCode());
                } else {
                    info.setLanguageCode(langCode.toUpperCase());
                }

                resolveCountry(info, localeCountryCode);
            } else {
                Optional<Language> langOpt = languageService.getByCode(customerLocale.trim().toLowerCase());
                if (langOpt.isPresent()) {
                    Language language = langOpt.get();
                    info.setLanguageId(String.valueOf(language.getId()));
                    info.setLanguage(language.getName());
                    info.setLanguageCode(language.getCode());
                }
            }
        }

        JSONObject shippingAddress = order.getJSONObject("shipping_address");
        if (shippingAddress != null) {
            String shippingCountryCode = shippingAddress.getStr("country_code");
            if (StrUtil.isNotBlank(shippingCountryCode) && info.getCountryId() == null) {
                resolveCountry(info, shippingCountryCode);
            }
        }

        JSONObject billingAddress = order.getJSONObject("billing_address");
        if (billingAddress != null && info.getCountryId() == null) {
            String billingCountryCode = billingAddress.getStr("country_code");
            if (StrUtil.isNotBlank(billingCountryCode)) {
                resolveCountry(info, billingCountryCode);
            }
        }

        return info;
    }

    private void resolveCountry(TemporaryOrderContextInfoRequest info, String countryCode) {
        if (StrUtil.isBlank(countryCode)) {
            return;
        }
        String code = countryCode.trim().toUpperCase();
        Optional<Country> countryOpt = countryService.getValidByCode(code);
        if (countryOpt.isPresent()) {
            Country country = countryOpt.get();
            info.setCountryId(country.getId());
            info.setCountry(country.getName());
            info.setCountryCode(country.getCode());
        } else {
            info.setCountryCode(code);
            info.setCountry(code);
        }
    }

    private TemporaryOrderRiskRecordInfoRequest buildRiskInfo(JSONObject order) {
        TemporaryOrderRiskRecordInfoRequest info = new TemporaryOrderRiskRecordInfoRequest();
        JSONObject clientDetails = order.getJSONObject("client_details");
        String browserIp = order.getStr("browser_ip");
        String ua = "";
        if (clientDetails != null) {
            ua = StrUtil.blankToDefault(clientDetails.getStr("user_agent"), "");
            browserIp = StrUtil.blankToDefault(clientDetails.getStr("browser_ip"), browserIp);
        }
        info.setRemoteIp(StrUtil.blankToDefault(browserIp, ""));
        info.setUa(ua);
        info.setBrowserPlatform(StrUtil.isBlank(ua) ? BrowserPlatform.UNKNOWN : BrowserPlatform.fromUaStr(ua));
        return info;
    }

    private List<JSONObject> collectOrderLineItems(JSONObject order, String moneyKey, boolean abandonedCheckout) {
        JSONArray lineItems = order.getJSONArray("line_items");
        if (lineItems == null || lineItems.isEmpty()) {
            return List.of();
        }

        List<JSONObject> items = new ArrayList<>(lineItems.size());
        for (int i = 0; i < lineItems.size(); i++) {
            JSONObject lineItem = lineItems.getJSONObject(i);
            if (lineItem != null && (abandonedCheckout || !isFreeCustomizationFee(lineItem, moneyKey))) {
                items.add(lineItem);
            }
        }
        return items;
    }

    private boolean isFreeCustomizationFee(JSONObject lineItem, String moneyKey) {
        String title = StrUtil.blankToDefault(lineItem.getStr("title"), lineItem.getStr("name"));
        if (!StrUtil.equalsIgnoreCase("Customize fee", StrUtil.trim(title))) {
            return false;
        }
        BigDecimal price = readMoneyAmount(lineItem, "price_set", moneyKey, "price");
        return price != null && price.signum() == 0;
    }

    /**
     * 收集订单商品中所有不重复的 Shopline product_id，批量获取 metafields。
     */
    private Map<String, Map<String, String>> fetchMetafieldsForLineItems(String handle, String token,
                                                                      List<JSONObject> lineItems) {
        Set<String> productIds = new LinkedHashSet<>();
        for (JSONObject lineItem : lineItems) {
            String productId = lineItem.getStr("product_id");
            if (StrUtil.isNotBlank(productId)) {
                productIds.add(productId);
            }
        }
        if (productIds.isEmpty()) {
            return Map.of();
        }
        return fetchProductMetafieldsForIds(handle, token, productIds);
    }

    /**
     * 根据第一个商品行的 metafield 归属人信息覆盖 contextInfo 的销售归属。
     * 优先级：归属人账号(telephone) > 归属人(name) > 第三方商城归属(website owner，即当前默认值)。
     */
    private void applyOwnerFromMetafields(TemporaryOrderContextInfoRequest contextInfo,
                                          List<JSONObject> lineItems,
                                          Map<String, Map<String, String>> productMetafieldsMap) {
        if (contextInfo == null || productMetafieldsMap.isEmpty()) {
            return;
        }
        // 取第一个有效 line_item 的 product_id 对应的 metafields
        Map<String, String> firstMetafields = null;
        for (JSONObject lineItem : lineItems) {
            String pid = lineItem.getStr("product_id");
            if (StrUtil.isNotBlank(pid) && productMetafieldsMap.containsKey(pid)) {
                firstMetafields = productMetafieldsMap.get(pid);
                break;
            }
        }
        if (firstMetafields == null || firstMetafields.isEmpty()) {
            return;
        }

        String ownerTelephone = firstMetafields.get(METAFIELD_KEY_OWNER_TELEPHONE);
        String ownerName = firstMetafields.get(METAFIELD_KEY_OWNER_NAME);

        SystemUser resolvedOwner = null;

        if (StrUtil.isNotBlank(ownerTelephone)) {
            List<SystemUser> users = systemUserRepository.findByTelephoneWithDepartment(ownerTelephone.trim(), PageRequest.of(0, 1));
            resolvedOwner = users.isEmpty() ? null : users.get(0);
        }

        if (resolvedOwner == null && StrUtil.isNotBlank(ownerName)) {
            List<SystemUser> owners = systemUserRepository.findByUserNameWithDepartment(ownerName.trim(), PageRequest.of(0, 1));
            resolvedOwner = owners.isEmpty() ? null : owners.get(0);
        }

        if (resolvedOwner != null) {
            contextInfo.setSalesUid(resolvedOwner.getId());
            contextInfo.setSalesPerson(resolvedOwner.getName());
            if (resolvedOwner.getDepartment() != null) {
                contextInfo.setDepartmentId(resolvedOwner.getDepartment().getId());
                contextInfo.setDepartment(resolvedOwner.getDepartment().getName());
            }
        }
    }

    private List<TemporaryOrderItemInfoRequest> buildItemInfos(List<JSONObject> lineItems, String moneyKey, SystemUserDto owner,
                                                                Map<String, Map<String, String>> productMetafieldsMap,
                                                                boolean abandonedCheckout) {
        if (lineItems.isEmpty()) {
            return List.of();
        }

        List<String> skuCodes = new ArrayList<>();
        for (JSONObject lineItem : lineItems) {
            String code = resolveSkuCode(lineItem, productMetafieldsMap, abandonedCheckout);
            if (StrUtil.isNotBlank(code)) {
                skuCodes.add(code.trim());
            }
        }

        Map<String, ProductSKU> skuMap = new HashMap<>();
        if (!skuCodes.isEmpty()) {
            List<ProductSKU> skuList = productSKUService.listBySkuCodes(skuCodes, owner.getLongId());
            if (skuList.isEmpty()) {
                skuList = productSKUService.listBySkuCodesAndOwnerId(skuCodes, owner.getLongId());
            }
            for (ProductSKU sku : skuList) {
                skuMap.put(sku.getSkuCode(), sku);
            }
        }

        List<TemporaryOrderItemInfoRequest> items = new ArrayList<>(lineItems.size());
        for (JSONObject lineItem : lineItems) {
            TemporaryOrderItemInfoRequest item = new TemporaryOrderItemInfoRequest();
            item.setSpuId("0");
            item.setProductId("0");
            item.setTitle(StrUtil.blankToDefault(lineItem.getStr("title"), ""));
            item.setSpecTitle(StrUtil.blankToDefault(lineItem.getStr("attribute"), ""));
            item.setImage(StrUtil.blankToDefault(lineItem.getStr("image_url"), ""));

            item.setSellPrice(extractMoneyAmount(lineItem, "price_set", moneyKey, "price"));

            item.setOriginPrice(BigDecimal.ZERO);
            item.setCostPrice(BigDecimal.ZERO);
            item.setTax(BigDecimal.ZERO);
            item.setBarcode("");
            item.setQuantity(Integer.parseInt(StrUtil.blankToDefault(lineItem.getStr("quantity"), "0")));

            String skuCode = resolveSkuCode(lineItem, productMetafieldsMap, abandonedCheckout);
            item.setSkuCode(skuCode);
            ProductSKU matchedSku = skuMap.get(skuCode);
            if (matchedSku != null) {
                item.setSkuId(matchedSku.getId());
                item.setSkuName(matchedSku.getName());
            } else {
                item.setSkuId(0L);
                item.setSkuName("");
            }

            item.setSkuIsVirtual(false);

            String defaultMerchandise = StrUtil.blankToDefault(lineItem.getStr("title"), "");
            item.setMerchandise(defaultMerchandise);

            String shoplineProductId = lineItem.getStr("product_id");
            if (StrUtil.isNotBlank(shoplineProductId)) {
                Map<String, String> metafields = productMetafieldsMap.getOrDefault(shoplineProductId, Map.of());
                String cnProductName = metafields.get(METAFIELD_KEY_CN_PRODUCT_NAME);
                if (StrUtil.isNotBlank(cnProductName)) {
                    item.setMerchandise(cnProductName);
                }
                String waybillName = metafields.get(METAFIELD_KEY_WAYBILL_PRODUCT_NAME);
                if (StrUtil.isNotBlank(waybillName)) {
                    item.setWaybillProductName(waybillName);
                }
            }

            items.add(item);
        }
        return items;
    }

    private String resolveSkuCode(JSONObject lineItem, Map<String, Map<String, String>> productMetafieldsMap,
                                  boolean abandonedCheckout) {
        String skuCode = StrUtil.blankToDefault(lineItem.getStr("sku"), "").trim();
        String shoplineProductId = lineItem.getStr("product_id");
        if (abandonedCheckout || StrUtil.isBlank(shoplineProductId)) {
            return skuCode;
        }
        Map<String, String> metafields = productMetafieldsMap.getOrDefault(shoplineProductId, Map.of());
        String highPrioritySkuCode = metafields.get(METAFIELD_KEY_SKU_CODE_HIGH);
        if (StrUtil.isNotBlank(highPrioritySkuCode)) {
            return highPrioritySkuCode.trim();
        }
        String fallbackSkuCode = metafields.get(METAFIELD_KEY_SKU_CODE);
        if (StrUtil.isBlank(skuCode) && StrUtil.isNotBlank(fallbackSkuCode)) {
            return fallbackSkuCode.trim();
        }
        return skuCode;
    }

    // ==================== Shopline API 限流 & 重试 ====================

    private static final int SHOPLINE_RATE_LIMIT_PER_SECOND = 4;
    private static final int SHOPLINE_MAX_RETRIES = 3;
    private static final Duration SHOPLINE_RETRY_WAIT = Duration.ofSeconds(1);

    private final ConcurrentHashMap<String, RateLimiter> rateLimiters = new ConcurrentHashMap<>();

    private final Retry shoplineRetry = Retry.of("shopline-api", RetryConfig.custom()
            .maxAttempts(SHOPLINE_MAX_RETRIES)
            .waitDuration(SHOPLINE_RETRY_WAIT)
            .retryOnException(e -> e instanceof HttpClientErrorException.TooManyRequests
                    || e instanceof ResourceAccessException)
            .build());

    private RateLimiter getRateLimiter(String handle) {
        return rateLimiters.computeIfAbsent(handle, h -> RateLimiter.of("shopline-" + h, RateLimiterConfig.custom()
                .limitForPeriod(SHOPLINE_RATE_LIMIT_PER_SECOND)
                .limitRefreshPeriod(Duration.ofSeconds(1))
                .timeoutDuration(Duration.ofSeconds(10))
                .build()));
    }

    /**
     * 统一包裹 Shopline API 调用：限流 + 429 重试。
     */
    private <T> T callShoplineApi(String handle, Supplier<T> apiCall) {
        RateLimiter limiter = getRateLimiter(handle);
        Supplier<T> decorated = Retry.decorateSupplier(shoplineRetry, RateLimiter.decorateSupplier(limiter, apiCall));
        return decorated.get();
    }

    // ==================== Metafield 相关 ====================

    /**
     * 批量获取多个商品的 metafields，对 productId 去重。
     */
    private Map<String, Map<String, String>> fetchProductMetafieldsForIds(String handle, String token, Set<String> productIds) {
        Map<String, Map<String, String>> result = new HashMap<>();
        for (String productId : productIds) {
            result.put(productId, fetchProductMetafields(handle, token, productId));
        }
        return result;
    }

    /**
     * 获取单个商品的 metafields，受限流 + 重试保护。失败时降级返回空 Map。
     */
    private Map<String, String> fetchProductMetafields(String handle, String token, String productId) {
        String url = buildApiUrl(handle, "products/" + productId + "/metafields.json");
        URI uri = UriComponentsBuilder.fromHttpUrl(url)
                .queryParam("namespace", METAFIELD_NAMESPACE)
                .build().toUri();
        try {
            ResponseEntity<String> response = callShoplineApi(handle,
                    () -> restTemplate.exchange(uri, HttpMethod.GET, buildHttpEntity(token), String.class));
            return parseMetafieldResponse(response.getBody());
        } catch (HttpClientErrorException.TooManyRequests e) {
            log.warn("Shopline fetchMetafields 429 exhausted retries: productId={}", productId);
        } catch (HttpClientErrorException e) {
            log.warn("Shopline fetchMetafields HTTP error: productId={}, status={}", productId, e.getStatusCode());
        } catch (Exception e) {
            log.warn("Shopline fetchMetafields failed: productId={}, error={}", productId, e.getMessage());
        }
        return Map.of();
    }

    private Map<String, String> parseMetafieldResponse(String body) {
        if (StrUtil.isBlank(body)) {
            return Map.of();
        }
        JSONObject json = JSONUtil.parseObj(body);
        JSONArray metafields = json.getJSONArray("metafields");
        if (metafields == null || metafields.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new HashMap<>();
        for (int i = 0; i < metafields.size(); i++) {
            JSONObject mf = metafields.getJSONObject(i);
            if (mf == null) continue;
            String key = mf.getStr("key");
            Object value = mf.get("value");
            if (StrUtil.isNotBlank(key) && value != null) {
                result.put(key, value.toString());
            }
        }
        return result;
    }

    // ==================== 工具方法 ====================

    @Transactional
    public void markWebsiteAuthError(Long websiteId, String message) {
        ThirdPartyWebsite website = getById(websiteId);
        website.setAuthStatus(ThirdPartyAuthStatusEnum.ERROR);
        website.setAuthMessage(message);
        website.setStatus(StatusEnum.INVALID);
        saveAndFlush(website);
    }

    /**
     * 店铺已被 Shopline 封号：标记 FROZEN 并直接禁用该店铺
     */
    @Transactional
    public void markWebsiteFrozen(Long websiteId) {
        ThirdPartyWebsite website = getById(websiteId);
        applyFrozenStatus(website);
        saveAndFlush(website);
    }

    /**
     * Shopline 对已封号/冻结的店铺返回 402 {"errors":"Store is frozen!"}
     */
    private static boolean isStoreFrozen(HttpClientErrorException e) {
        if (e.getStatusCode().value() == 402) {
            return true;
        }
        return StrUtil.containsIgnoreCase(e.getResponseBodyAsString(), "frozen");
    }

    private static void applyFrozenStatus(ThirdPartyWebsite website) {
        website.setAuthStatus(ThirdPartyAuthStatusEnum.FROZEN);
        website.setAuthMessage(STORE_FROZEN_MESSAGE);
        website.setStatus(StatusEnum.INVALID);
    }

    @Transactional
    public void updateLastSyncInfo(Long websiteId, ShoplineOrderLoadResult result) {
        boolean hasNewOrders = result != null && result.getCreatedCount() > 0;
        LocalDateTime orderTime = result != null ? result.getCursorOrderTime() : null;
        String lastOrderId = result != null ? result.getCursorOrderId() : null;
        repository.updateSyncInfo(websiteId, LocalDateTime.now(), hasNewOrders, orderTime, lastOrderId);
    }

    private static int compareShoplineOrderId(String a, String b) {
        try {
            return new BigInteger(a).compareTo(new BigInteger(b));
        } catch (NumberFormatException e) {
            return a.compareTo(b);
        }
    }

    /**
     * 从订单的 _set 字段中提取指定币种的金额，fallback 到顶层字段
     */
    private BigDecimal extractMoneyAmount(JSONObject order, String setField, String moneyKey, String fallbackField) {
        return Objects.requireNonNullElse(readMoneyAmount(order, setField, moneyKey, fallbackField), BigDecimal.ZERO);
    }

    private BigDecimal readMoneyAmount(JSONObject order, String setField, String moneyKey, String fallbackField) {
        JSONObject priceSet = order.getJSONObject(setField);
        return priceSet == null ? parseBigDecimalOrNull(order.getStr(fallbackField)) : readMoneySetAmount(priceSet, moneyKey);
    }

    /**
     * 从 money_set JSON（含 shop_money / presentment_money）中提取 amount
     */
    private BigDecimal extractAmountFromMoneySet(JSONObject moneySet, String moneyKey) {
        return Objects.requireNonNullElse(readMoneySetAmount(moneySet, moneyKey), BigDecimal.ZERO);
    }

    private BigDecimal readMoneySetAmount(JSONObject moneySet, String moneyKey) {
        JSONObject money = moneySet.getJSONObject(moneyKey);
        return money == null ? null : parseBigDecimalOrNull(money.getStr("amount"));
    }

    /**
     * 根据 moneyKey 从订单的 total_price_set 中提取 currency_code，fallback 到顶层 currency
     */
    private String extractCurrencyCode(JSONObject order, String moneyKey) {
        JSONObject totalPriceSet = order.getJSONObject("current_total_price_set");
        if (totalPriceSet != null) {
            JSONObject money = totalPriceSet.getJSONObject(moneyKey);
            if (money != null) {
                String code = money.getStr("currency_code");
                if (StrUtil.isNotBlank(code)) {
                    return code;
                }
            }
        }
        return order.getStr("currency");
    }

    private LocalDateTime parseAbandonedCheckoutDateTime(String date) {
        return StrUtil.isBlank(date) ? null : OffsetDateTime.parse(date, ISO_OFFSET)
                .withOffsetSameInstant(ABANDONED_CHECKOUT_TIME_OFFSET).toLocalDateTime();
    }

    private LocalDateTime parseShoplineDateTime(String dateStr) {
        if (StrUtil.isBlank(dateStr)) {
            return null;
        }
        try {
            OffsetDateTime odt = OffsetDateTime.parse(dateStr, ISO_OFFSET);
            return odt.toLocalDateTime();
        } catch (Exception e) {
            log.warn("Failed to parse Shopline datetime: {}", dateStr, e);
            return null;
        }
    }

    private BigDecimal parseBigDecimalOrNull(String value) {
        if (StrUtil.isBlank(value)) {
            return null;
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
