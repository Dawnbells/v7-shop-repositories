package cn.v7soft.admin.service.dto;

import cn.hutool.poi.excel.ExcelUtil;
import cn.v7soft.admin.service.impl.OrderTemplateService;
import cn.v7soft.dao.entities.meta.OrderDeliveryInfo;
import cn.v7soft.dao.entities.meta.OrderFinancialInfo;
import cn.v7soft.dao.entities.meta.OrderPaymentInfo;
import cn.v7soft.dao.entities.primary.Order;
import cn.v7soft.dao.entities.primary.OrderContextInfo;
import cn.v7soft.dao.entities.primary.OrderItemInfo;
import cn.v7soft.dao.entities.primary.OrderTemplate;
import cn.v7soft.dao.entities.primary.OrderTemplateColumn;
import cn.v7soft.dao.enums.AddressOrder;
import cn.v7soft.dao.enums.CheckStatus;
import cn.v7soft.dao.enums.OrderStatus;
import cn.v7soft.dao.enums.PaymentMethod;
import cn.v7soft.dao.enums.WebsiteTypeEnum;
import cn.v7soft.dao.repositories.primary.OrderTemplateRepository;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OrderDownloadDtoTest {

    @Test
    void buildsFullAddressInForwardOrder() {
        assertThat(OrderDownloadDto.buildFullAddress(
                AddressOrder.FORWARD,
                "台湾省/Taiwan",
                "台北市/Taipei",
                "中正區/Zhongzheng",
                "忠孝西路100号"
        )).isEqualTo("台湾省 台北市 中正區 忠孝西路100号");
    }

    @Test
    void skipsBlankAddressPartsWithoutExtraSpaces() {
        assertThat(OrderDownloadDto.buildFullAddress(
                AddressOrder.FORWARD,
                "台湾省",
                null,
                " ",
                "忠孝西路100号"
        )).isEqualTo("台湾省 忠孝西路100号");
    }

    @Test
    void convertsFullAddressUsingProvidedOrder() {
        OrderDownloadDto dto = OrderDownloadDto.convert(order(), AddressOrder.FORWARD);

        assertThat(dto.getFullAddress())
                .isEqualTo("台湾省 台北市 中正區 忠孝西路100号");
    }

    @Test
    void usesOrderSkuSummaryForDownloadedSkuCode() {
        Order order = order();
        order.setSkuCodes("SKU-Ax2+SKU-B");
        order.setItemInfos(List.of(
                OrderItemInfo.builder()
                        .skuCode("SKU-A")
                        .quantity(2L)
                        .sellPrice(BigDecimal.ONE)
                        .build(),
                OrderItemInfo.builder()
                        .skuCode("SKU-B")
                        .quantity(1L)
                        .sellPrice(BigDecimal.ONE)
                        .build()
        ));

        OrderDownloadDto dto = OrderDownloadDto.convert(order, AddressOrder.FORWARD);

        assertThat(dto.getSkuCode()).isEqualTo("SKU-Ax2+SKU-B");
        assertThat(dto.getSku()).isEqualTo("SKU-A,SKU-B");
    }

    @Test
    void usesOrderQuantityForDownloadedQuantity() {
        Order order = order();
        order.setQuantity(7L);
        order.setItemInfos(List.of(
                OrderItemInfo.builder()
                        .skuCode("SKU-A")
                        .quantity(2L)
                        .sellPrice(BigDecimal.ONE)
                        .build()
        ));

        OrderDownloadDto dto = OrderDownloadDto.convert(order, AddressOrder.FORWARD);

        assertThat(dto.getQuantity()).isEqualTo("7");
        assertThat(dto.getItemQuantity()).isEqualTo("2");
    }

    @Test
    void exportsShoplineProductInsteadOfFreeCustomizationFee() throws IOException {
        Order order = order();
        order.setPlatform(WebsiteTypeEnum.SHOPLINE);
        order.getFinancialInfo().setTotalAmount(new BigDecimal("550.00"));
        order.setItemInfos(List.of(
                OrderItemInfo.builder().title("Customize fee").merchandise("Customize fee")
                        .skuCode("").quantity(1L).sellPrice(BigDecimal.ZERO).build(),
                OrderItemInfo.builder().title("Seat covers").merchandise("座椅套").specTitle("蓝色")
                        .skuCode("CST70905ZDM9P").quantity(1L).sellPrice(new BigDecimal("550.00")).build()));

        var headers = new LinkedHashMap<String, String>();
        var auditHeaders = OrderDownloadDto.auditHeaderAlias();
        for (String key : List.of("itemPrice", "merchandise", "totalAmount")) {
            headers.put(key, auditHeaders.get(key));
        }
        var bytes = new ByteArrayOutputStream();
        try (var writer = ExcelUtil.getBigWriter()) {
            writer.setHeaderAlias(headers);
            writer.setOnlyAlias(true);
            writer.write(List.of(OrderDownloadDto.convert(order)));
            writer.flush(bytes);
        }

        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes.toByteArray()))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("单价");
            assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).isEqualTo("550.00");
            assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo("座椅套");
            assertThat(sheet.getRow(1).getCell(2).getStringCellValue()).isEqualTo("550.00");
        }
    }

    @Test
    void keepsFreeShoplineProductAsFirstItem() {
        Order order = order();
        order.setPlatform(WebsiteTypeEnum.SHOPLINE);
        order.setItemInfos(List.of(
                OrderItemInfo.builder().title("Free product").skuCode("FREE-PRODUCT")
                        .quantity(1L).sellPrice(BigDecimal.ZERO).build(),
                OrderItemInfo.builder().title("Paid product").skuCode("PAID-PRODUCT")
                        .quantity(1L).sellPrice(BigDecimal.TEN).build()));

        OrderDownloadDto dto = OrderDownloadDto.convert(order);

        assertThat(dto.getProductName()).isEqualTo("Free product");
        assertThat(dto.getItemPrice()).isEqualTo("0.00");
    }

    @Test
    void includesWarehouseAndChannelInManagerDownloadHeaders() {
        assertThat(OrderDownloadDto.headerAlias())
                .containsEntry("deliveryChannel", "渠道")
                .containsEntry("storehouse", "仓库");
        assertThat(OrderDownloadDto.auditHeaderAlias())
                .containsEntry("deliveryChannel", "渠道")
                .containsEntry("storehouse", "仓库");

        assertThat(OrderDownloadDto.filterAudit(column("deliveryChannel"), false))
                .isTrue();
        assertThat(OrderDownloadDto.filterAudit(column("storehouse"), false))
                .isTrue();
    }

    @Test
    void exportsAbandonedFlagWithPreviouslySavedDownloadTemplate() throws IOException {
        OrderTemplateRepository repository = mock(OrderTemplateRepository.class);
        when(repository.findById(1L)).thenReturn(Optional.of(OrderTemplate.builder()
                .downloadTemplate(true).columns(List.of(column("orderNo"))).build()));
        var headers = new OrderTemplateService(repository).getHeaderAliasMap("1", true);
        Order abandoned = order();
        abandoned.setAbandonedCheckout(true);
        Order regular = order();
        regular.setAbandonedCheckout(false);
        Order legacy = order();
        legacy.setAbandonedCheckout(null);

        var bytes = new ByteArrayOutputStream();
        try (var writer = ExcelUtil.getBigWriter()) {
            writer.setHeaderAlias(headers);
            writer.setOnlyAlias(true);
            writer.write(List.of(OrderDownloadDto.convert(abandoned), OrderDownloadDto.convert(regular), OrderDownloadDto.convert(legacy)));
            writer.flush(bytes);
        }

        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes.toByteArray()))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("orderNo");
            assertThat(sheet.getRow(0).getCell(1).getStringCellValue()).isEqualTo("是否是弃单");
            assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo("是");
            assertThat(sheet.getRow(2).getCell(1).getStringCellValue()).isEqualTo("否");
            assertThat(sheet.getRow(3).getCell(1).getStringCellValue()).isEqualTo("否");
        }
    }

    @Test
    void retainsConfiguredAbandonedHeaderAndUploadTemplateColumns() {
        OrderTemplateRepository repository = mock(OrderTemplateRepository.class);
        var customFlag = OrderTemplateColumn.builder().fieldKey("abandonedCheckout").headerName("弃单标记").build();
        when(repository.findById(1L)).thenReturn(Optional.of(OrderTemplate.builder()
                .downloadTemplate(true).columns(List.of(customFlag, column("orderNo"))).build()));
        when(repository.findById(2L)).thenReturn(Optional.of(OrderTemplate.builder()
                .downloadTemplate(false).columns(List.of(column("orderId"))).build()));
        OrderTemplateService service = new OrderTemplateService(repository);

        var downloadHeaders = service.getHeaderAliasMap("1", false);
        assertThat(downloadHeaders.keySet()).containsExactly("abandonedCheckout", "orderNo");
        assertThat(downloadHeaders).containsEntry("abandonedCheckout", "弃单标记");
        assertThat(service.getHeaderAliasMap("2", true)).containsOnlyKeys("orderId");
        assertThat(OrderDownloadDto.headerAlias()).containsEntry("abandonedCheckout", "是否是弃单");
        assertThat(OrderDownloadDto.auditHeaderAlias()).containsEntry("abandonedCheckout", "是否是弃单");
    }

    private Order order() {
        return Order.builder()
                .contextInfo(OrderContextInfo.builder()
                        .currencyFractionDigits(2)
                        .country("台湾")
                        .countryCode("TW")
                        .build())
                .deliveryInfo(OrderDeliveryInfo.builder()
                        .firstName("测试")
                        .lastName("")
                        .phone("123456")
                        .province("台湾省/Taiwan")
                        .city("台北市/Taipei")
                        .district("中正區/Zhongzheng")
                        .address("忠孝西路100号")
                        .build())
                .financialInfo(OrderFinancialInfo.builder()
                        .totalAmount(BigDecimal.TEN)
                        .build())
                .paymentInfo(OrderPaymentInfo.builder()
                        .paymentMethod(PaymentMethod.COD)
                        .build())
                .itemInfos(List.of())
                .orderTime(LocalDateTime.of(2026, 7, 14, 12, 0))
                .importTime(LocalDateTime.of(1970, 1, 1, 0, 0))
                .orderStatus(OrderStatus.PENDING)
                .botOrderStatus(CheckStatus.PENDING)
                .build();
    }

    private OrderTemplateColumn column(String fieldKey) {
        return OrderTemplateColumn.builder()
                .fieldKey(fieldKey)
                .headerName(fieldKey)
                .build();
    }
}
