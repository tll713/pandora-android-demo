package com.pandora.server;

import com.pandora.server.crm.*;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:pandora_crm_perf;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never",
        "pandora.crm.reminders-cron=-",
        "logging.level.root=WARN",
        "pandora.crm.store-sync.source=perf-mall"
})
@ActiveProfiles("test")
@Sql(scripts = "/crm-schema.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
class CrmPerformanceTest {
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcClient db;
    @Autowired CrmAccessService access;
    @Autowired CrmExcelImport excelImport;
    @Autowired CrmOperationsService operations;
    @Autowired CrmExportService exportService;

    private final LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));

    @BeforeEach
    void setup() {
        if (!users.existsById("perf-admin")) {
            var u = new User();
            u.setId("perf-admin");
            u.setName("性能测试管理员");
            u.setPhone("13999990000");
            u.setDepartment("管理层");
            u.setRole(User.Role.ADMIN);
            u.setEnabled(true);
            u.setPasswordHash(encoder.encode("admin123"));
            users.save(u);
        }
        db.sql("DELETE FROM crm_store_order_details").update();
        db.sql("DELETE FROM crm_store_orders").update();
        db.sql("DELETE FROM crm_store_members").update();
        db.sql("DELETE FROM crm_revenue").update();
        db.sql("DELETE FROM crm_participants").update();
        db.sql("DELETE FROM crm_business").update();
        db.sql("DELETE FROM crm_usage").update();
        db.sql("DELETE FROM crm_entitlements").update();
        db.sql("DELETE FROM crm_memberships").update();
        db.sql("DELETE FROM crm_customer_owners").update();
        db.sql("DELETE FROM crm_customers").update();
    }

    @Test
    void benchmarkTenThousandOrdersImportReimportQueryAndStreamingExport() throws Exception {
        var admin = access.actor("perf-admin");
        int totalRows = 10_000;
        int distinctCustomers = 3_000;

        byte[] csvBytes = buildCsv(totalRows, distinctCustomers);

        // 1. 10,000-row CSV first import
        long t0 = System.nanoTime();
        CrmData.ImportResult first = excelImport.importFile(admin, csvBytes, "bench-10k.csv", "perf-mall");
        long firstMs = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals(totalRows, first.ordersCreated());
        assertEquals(0, first.ordersUpdated());
        assertTrue(first.membersCreated() > 0 && first.membersCreated() <= distinctCustomers);

        // 2. 10,000-row CSV idempotent re-import
        long t1 = System.nanoTime();
        CrmData.ImportResult second = excelImport.importFile(admin, csvBytes, "bench-10k.csv", "perf-mall");
        long reimportMs = (System.nanoTime() - t1) / 1_000_000L;
        assertEquals(0, second.ordersCreated());
        assertEquals(totalRows, second.ordersUpdated());
        assertEquals(totalRows, db.sql("SELECT COUNT(*) FROM crm_store_order_details").query(Integer.class).single());

        // 3. Paginated queries on Web & App
        long t2 = System.nanoTime();
        var webBizPage = operations.businessSummariesPage(admin, 1, 50, null, CrmData.BusinessKind.MALL_ORDER, null, null, null);
        var appCustPage = operations.customersPage(admin, new CrmData.CustomerQueryInput(1, 50, null, null, null, null));
        long queryMs = (System.nanoTime() - t2) / 1_000_000L;
        assertEquals(totalRows, webBizPage.total());
        assertEquals(50, webBizPage.items().size());
        assertNotNull(webBizPage.items().get(0).storeOrder());
        assertEquals(distinctCustomers, appCustPage.total());
        assertEquals(50, appCustPage.items().size());

        // 4. Streaming SXSSF exports (Web revenue + Web staff participation + App 20-col ledger)
        long t3 = System.nanoTime();
        byte[] revExport = exportService.exportRevenue(admin, today.minusDays(5), today.plusDays(1));
        byte[] staffExport = exportService.exportStaffParticipation(admin, today.minusDays(5), today.plusDays(1));
        byte[] appExport = exportService.exportAppCustomersAndBusiness(admin);
        long exportMs = (System.nanoTime() - t3) / 1_000_000L;
        assertTrue(revExport.length > 50_000);
        assertTrue(staffExport.length > 2_000);
        assertTrue(appExport.length > 100_000);

        // 5. Streaming SAX .xlsx import (2,000 rows for fast unit test execution)
        byte[] xlsxBytes = buildXlsx(2_000, 500);
        long t4 = System.nanoTime();
        CrmData.ImportResult xlsxRes = excelImport.importFile(admin, xlsxBytes, "bench-2k.xlsx", "perf-xlsx");
        long xlsxMs = (System.nanoTime() - t4) / 1_000_000L;
        assertEquals(2_000, xlsxRes.ordersCreated());

        // 6. Reject >20,000 rows cleanly
        byte[] overLimitCsv = buildCsv(20_001, 100);
        var ex = assertThrows(ResponseStatusException.class,
                () -> excelImport.importFile(admin, overLimitCsv, "over.csv", "perf-over"));
        assertEquals(400, ex.getStatusCode().value());
        assertTrue(ex.getReason() != null && ex.getReason().contains("20000"));

        System.out.printf("[CrmPerformanceTest] 10k CSV import=%dms | reimport=%dms | paginatedQuery=%dms | streamingExports=%dms | 2k XLSX SAX import=%dms%n",
                firstMs, reimportMs, queryMs, exportMs, xlsxMs);
    }

    private byte[] buildCsv(int rows, int customers) {
        StringBuilder sb = new StringBuilder(rows * 160);
        sb.append("序号,用户名称,会员到期日,会员备注,会员权益已省金额,活动参与次数,未中奖次数,订单编号,收货人,手机号,收货地址,交易单号,快递公司,快递单号,商品信息,订单金额,实付金额,订单状态,下单时间,支付状态\n");
        String expiry = today.plusMonths(6).toString();
        String dt = today + " 12:00:00";
        for (int i = 1; i <= rows; i++) {
            int c = ((i - 1) % customers) + 1;
            String phone = String.format("138%08d", c);
            boolean isMember = (c % 5 != 0);
            sb.append(i).append(",用户").append(c).append(',')
                    .append(isMember ? expiry : "").append(',')
                    .append(isMember ? "会员" : "").append(',')
                    .append(isMember ? "88.50" : "0").append(',')
                    .append(isMember ? (c % 10) : 0).append(',')
                    .append(isMember ? (c % 3) : 0).append(',')
                    .append(String.format("ORD-PERF-%06d", i)).append(",收货人").append(c).append(',')
                    .append(phone).append(",上海市浦东新区陆家嘴路").append(c).append("号,")
                    .append(String.format("TR-PERF-%06d", i)).append(",顺丰速运,SF").append(1000000 + i).append(',')
                    .append("性能测试定制礼盒套餐第").append(i % 20).append("款 x1,")
                    .append("199.00,159.00,已完成,").append(dt).append(",已支付\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] buildXlsx(int rows, int customers) throws Exception {
        SXSSFWorkbook book = new SXSSFWorkbook(200);
        try (var out = new ByteArrayOutputStream()) {
            Sheet sheet = book.createSheet("线上商城订单");
            String[] cols = {
                    "序号", "用户名称", "会员到期日", "会员备注", "会员权益已省金额",
                    "活动参与次数", "未中奖次数", "订单编号", "收货人", "手机号",
                    "收货地址", "交易单号", "快递公司", "快递单号", "商品信息",
                    "订单金额", "实付金额", "订单状态", "下单时间", "支付状态"
            };
            Row header = sheet.createRow(0);
            for (int i = 0; i < cols.length; i++) header.createCell(i).setCellValue(cols[i]);
            String expiry = today.plusMonths(6).toString();
            String dt = today + " 14:30:00";
            for (int i = 1; i <= rows; i++) {
                int c = ((i - 1) % customers) + 1;
                Row row = sheet.createRow(i);
                row.createCell(0).setCellValue(i);
                row.createCell(1).setCellValue("XLSX用户" + c);
                row.createCell(2).setCellValue(expiry);
                row.createCell(3).setCellValue("VIP");
                row.createCell(4).setCellValue("66.00");
                row.createCell(5).setCellValue(3);
                row.createCell(6).setCellValue(1);
                row.createCell(7).setCellValue(String.format("ORD-XLSX-%06d", i));
                row.createCell(8).setCellValue("收货人" + c);
                row.createCell(9).setCellValue(String.format("139%08d", c));
                row.createCell(10).setCellValue("北京市朝阳区望京SOHO " + c);
                row.createCell(11).setCellValue(String.format("TR-XLSX-%06d", i));
                row.createCell(12).setCellValue("中通快递");
                row.createCell(13).setCellValue("ZT" + (2000000 + i));
                row.createCell(14).setCellValue("商城礼盒组合 x1");
                row.createCell(15).setCellValue("299.00");
                row.createCell(16).setCellValue("249.00");
                row.createCell(17).setCellValue("已完成");
                row.createCell(18).setCellValue(dt);
                row.createCell(19).setCellValue("已支付");
            }
            book.write(out);
            return out.toByteArray();
        } finally {
            book.dispose();
            book.close();
        }
    }
}
