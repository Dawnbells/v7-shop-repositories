package cn.v7soft.admin.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.v7soft.admin.controller.req.EditTemporaryOrderRequest;
import cn.v7soft.admin.controller.req.TemporaryOrderItemInfoRequest;
import cn.v7soft.dao.enums.WebsiteTypeEnum;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

@Slf4j
final class AbandonedCheckoutMapping {
    record Variant(String id, String sku) {
    }

    record LineSku(String productId, String sourceVariantId, String sourceSku, Variant variant) {
    }

    private AbandonedCheckoutMapping() {
    }

    static String checkoutId(String id) {
        if (StrUtil.isBlank(id)) {
            throw new IllegalArgumentException("弃单响应缺少结账 ID");
        }
        return id;
    }

    static List<LineSku> mapLineSkus(JSONObject checkout, WebsiteTypeEnum platform,
                                     Function<String, List<Variant>> variantsByProduct) {
        JSONArray items = checkout.getJSONArray("line_items");
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<LineSku> mapped = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JSONObject item = items.getJSONObject(i);
            if (item == null) {
                continue;
            }
            String productId = item.getStr("product_id");
            String sourceVariantId = item.getStr("variant_id");
            String sourceSku = item.getStr("sku");
            Variant variant = StrUtil.isBlank(productId) || StrUtil.isAllBlank(sourceSku, sourceVariantId)
                    ? null : matchVariant(variantsByProduct.apply(productId), platform, sourceVariantId, sourceSku);
            mapped.add(new LineSku(productId, sourceVariantId, sourceSku, variant));
            item.set("sku", variant == null ? "" : StrUtil.nullToEmpty(variant.sku()).trim());
        }
        return mapped;
    }

    private static Variant matchVariant(List<Variant> variants, WebsiteTypeEnum platform, String variantId, String sourceSku) {
        if (StrUtil.isNotBlank(variantId)) {
            return variants.stream().filter(variant -> variantId.equals(variant.id())).findFirst().orElse(null);
        }

        String sku = sourceSku.trim();
        if (platform == WebsiteTypeEnum.SHOPLINE) {
            Variant matchById = variants.stream().filter(variant -> sku.equals(variant.id())).findFirst().orElse(null);
            if (matchById != null) {
                return matchById;
            }
        }
        List<Variant> matches = variants.stream()
                .filter(variant -> sku.equals(StrUtil.nullToEmpty(variant.sku()).trim())).limit(2).toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }

    static void logMapping(EditTemporaryOrderRequest request, List<LineSku> lineSkus) {
        var context = request.getContextInfo();
        var financial = request.getFinancialInfo();
        var delivery = request.getDeliveryInfo();
        var payment = request.getPaymentInfo();
        log.info("Abandoned checkout mapped: platform={}, websiteId={}, checkoutId={}, createdAt={}, updatedAt={}, "
                        + "currency={}, total={}, discount={}, tax={}, shippingFee={}, country={}, language={}, salesUid={}, "
                        + "paymentMethod={}, paymentStatus={}, hasPaymentTime={}, items={}, hasName={}, hasPhone={}, "
                        + "hasEmail={}, hasAddress={}, hasPostalCode={}, hasRemark={}, hasSourceUrl={}",
                request.getPlatform(), context.getWebsiteId(), request.getOriginOrderId(), request.getOrderTime(),
                request.getOriginUpdatedAt(), context.getCurrencyCode(), financial.getTotalAmount(),
                financial.getDiscountAmount(), financial.getTaxAmount(), financial.getShippingFee(),
                context.getCountryCode(), context.getLanguageCode(), context.getSalesUid(), payment.getPaymentMethod(),
                payment.getPaymentStatus(), payment.getPaymentTime() != null, lineSkus.size(),
                !StrUtil.isAllBlank(delivery.getFirstName(), delivery.getLastName()), StrUtil.isNotBlank(delivery.getPhone()),
                StrUtil.isNotBlank(delivery.getEmail()), StrUtil.isNotBlank(delivery.getAddress()),
                StrUtil.isNotBlank(delivery.getPostalCode()), StrUtil.isNotBlank(delivery.getRemark()),
                StrUtil.isNotBlank(request.getFromUrl()));
        for (int i = 0; i < lineSkus.size(); i++) {
            LineSku line = lineSkus.get(i);
            TemporaryOrderItemInfoRequest item = request.getItemInfos().get(i);
            log.info("Abandoned checkout item mapped: platform={}, websiteId={}, checkoutId={}, line={}, productId={}, "
                            + "sourceVariantId={}, sourceSku={}, matchedVariantId={}, skuCode={}, skuId={}, skuName={}, "
                            + "title={}, specification={}, quantity={}, sellPrice={}",
                    request.getPlatform(), context.getWebsiteId(), request.getOriginOrderId(), i + 1,
                    line.productId(), line.sourceVariantId(), line.sourceSku(),
                    line.variant() == null ? null : line.variant().id(), item.getSkuCode(), item.getSkuId(),
                    item.getSkuName(), item.getTitle(), item.getSpecTitle(), item.getQuantity(), item.getSellPrice());
        }
    }
}
