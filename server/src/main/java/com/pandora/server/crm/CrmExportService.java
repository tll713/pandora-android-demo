package com.pandora.server.crm;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static com.pandora.server.crm.CrmAccessService.Actor;
import static com.pandora.server.crm.CrmData.*;

@Service
public class CrmExportService {
    private static final int SXSSF_WINDOW = 200;
    private static final DateTimeFormatter EXPORT_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ParticipationSummary EMPTY_SUMMARY = new ParticipationSummary(0, 0, 0, 0, Map.of());

    private static final Map<BusinessKind, String> KIND_LABELS = Map.of(
            BusinessKind.MALL_ORDER, "线上商城",
            BusinessKind.TICKETING, "线下赛演票务",
            BusinessKind.PRIVATE_BANQUET, "高端私宴",
            BusinessKind.BUSINESS_VISIT, "企业参访",
            BusinessKind.SALON, "线下沙龙",
            BusinessKind.MEMBER_SERVICE, "会员服务"
    );
    private static final Map<BusinessStatus, String> STATUS_LABELS = Map.of(
            BusinessStatus.PLANNED, "待开展",
            BusinessStatus.IN_PROGRESS, "进行中",
            BusinessStatus.COMPLETED, "已完成",
            BusinessStatus.CANCELLED, "已取消"
    );
    private static final Map<RevenueStatus, String> REV_STATUS_LABELS = Map.of(
            RevenueStatus.PENDING, "待收款",
            RevenueStatus.RECEIVED, "已收款",
            RevenueStatus.REFUNDED, "已退款"
    );
    private static final Map<CustomerTier, String> TIER_LABELS = Map.of(
            CustomerTier.NORMAL, "普通客户",
            CustomerTier.VIP, "重要 VIP",
            CustomerTier.CONFIDENTIAL, "机密核心"
    );

    private final CrmFinanceService finance;
    private final CrmStaffService staff;
    private final CrmOperationsService operations;

    public CrmExportService(CrmFinanceService finance, CrmStaffService staff, CrmOperationsService operations) {
        this.finance = finance;
        this.staff = staff;
        this.operations = operations;
    }

    /** Web 营收台账脱敏导出（仅含业务短编号、脱敏订单编号与财务数据，绝不含客户明文隐私）。 */
    public byte[] exportRevenue(Actor actor, LocalDate from, LocalDate to) throws IOException {
        RevenueReport report = finance.report(actor, from, to);
        SXSSFWorkbook book = new SXSSFWorkbook(SXSSF_WINDOW);
        book.setCompressTempFiles(true);
        try (var out = new ByteArrayOutputStream()) {
            Sheet summary = book.createSheet("按业务类型汇总");
            header(summary, List.of("业务类型", "已收款", "已退款", "待收款", "净额"));
            int r = 1;
            for (RevenueTotal t : report.totals()) {
                Row row = summary.createRow(r++);
                row.createCell(0).setCellValue(KIND_LABELS.getOrDefault(t.kind(), t.kind().name()));
                row.createCell(1).setCellValue(t.received().doubleValue());
                row.createCell(2).setCellValue(t.refunded().doubleValue());
                row.createCell(3).setCellValue(t.pending().doubleValue());
                row.createCell(4).setCellValue(t.net().doubleValue());
            }

            Sheet entries = book.createSheet("营收明细");
            header(entries, List.of("记账日期", "业务类型", "业务编号", "流水单号", "实付/记账金额", "状态", "来源", "商城订单编号", "订单原金额"));
            int er = 1;
            for (Revenue e : report.entries()) {
                Row row = entries.createRow(er++);
                row.createCell(0).setCellValue(e.entryDate().toString());
                row.createCell(1).setCellValue(KIND_LABELS.getOrDefault(e.kind(), e.kind().name()));
                row.createCell(2).setCellValue(e.getBusinessNumber());
                row.createCell(3).setCellValue(safeText(e.referenceNo()));
                row.createCell(4).setCellValue(e.amount().doubleValue());
                row.createCell(5).setCellValue(REV_STATUS_LABELS.getOrDefault(e.status(), e.status().name()));
                row.createCell(6).setCellValue(e.imported() ? "商城导入" : "手工登记");
                row.createCell(7).setCellValue(safeText(e.orderNo()));
                if (e.orderAmount() != null) {
                    row.createCell(8).setCellValue(e.orderAmount().doubleValue());
                } else {
                    row.createCell(8).setCellValue("");
                }
            }
            book.write(out);
            return out.toByteArray();
        } finally {
            book.dispose();
            book.close();
        }
    }

    /** Web 员工年度/区间业务参与汇总导出（单条聚合 SQL + 流式写入，绝不含客户明文隐私）。 */
    public byte[] exportStaffParticipation(Actor actor, LocalDate from, LocalDate to) throws IOException {
        List<StaffOverview> allStaff = staff.staff(actor);
        Map<String, ParticipationSummary> summaryMap = staff.participationSummaries(actor, from, to);
        SXSSFWorkbook book = new SXSSFWorkbook(SXSSF_WINDOW);
        book.setCompressTempFiles(true);
        try (var out = new ByteArrayOutputStream()) {
            Sheet sheet = book.createSheet("员工业务参与统计");
            header(sheet, List.of("姓名", "部门", "岗位", "入职日期", "账号状态", "参与总计", "负责场次", "协办场次", "已完成场次",
                    "线上商城", "线下赛演票务", "高端私宴", "企业参访", "线下沙龙", "会员服务"));
            int r = 1;
            for (StaffOverview s : allStaff) {
                ParticipationSummary sum = summaryMap.getOrDefault(s.id(), EMPTY_SUMMARY);
                Row row = sheet.createRow(r++);
                row.createCell(0).setCellValue(s.name());
                row.createCell(1).setCellValue(s.department());
                row.createCell(2).setCellValue(safeText(s.positionName()));
                row.createCell(3).setCellValue(s.hiredOn() == null ? "" : s.hiredOn().toString());
                row.createCell(4).setCellValue(s.enabled() ? "在用" : "已停用");
                row.createCell(5).setCellValue(sum.total());
                row.createCell(6).setCellValue(sum.responsibleCount());
                row.createCell(7).setCellValue(sum.participantCount());
                row.createCell(8).setCellValue(sum.completedCount());
                row.createCell(9).setCellValue(sum.byKind().getOrDefault(BusinessKind.MALL_ORDER, 0L));
                row.createCell(10).setCellValue(sum.byKind().getOrDefault(BusinessKind.TICKETING, 0L));
                row.createCell(11).setCellValue(sum.byKind().getOrDefault(BusinessKind.PRIVATE_BANQUET, 0L));
                row.createCell(12).setCellValue(sum.byKind().getOrDefault(BusinessKind.BUSINESS_VISIT, 0L));
                row.createCell(13).setCellValue(sum.byKind().getOrDefault(BusinessKind.SALON, 0L));
                row.createCell(14).setCellValue(sum.byKind().getOrDefault(BusinessKind.MEMBER_SERVICE, 0L));
            }
            book.write(out);
            return out.toByteArray();
        } finally {
            book.dispose();
            book.close();
        }
    }

    /** App 端受设备签名保护的客户、业务与 20 列线上商城订单台账导出（流式写入，严格遵循数据权限范围）。 */
    public byte[] exportAppCustomersAndBusiness(Actor actor) throws IOException {
        List<Customer> customers = operations.customers(actor);
        List<Business> businesses = operations.business(actor);
        List<CrmOperationsService.AppMallOrderExportRow> mallOrders = operations.appMallOrdersForExport(actor);
        SXSSFWorkbook book = new SXSSFWorkbook(SXSSF_WINDOW);
        book.setCompressTempFiles(true);
        try (var out = new ByteArrayOutputStream()) {
            Sheet cs = book.createSheet("客户档案");
            header(cs, List.of("客户编号", "客户姓名", "客户类型", "客户分级", "联系电话", "公司名称", "归属运营", "备注"));
            int r = 1;
            for (Customer c : customers) {
                Row row = cs.createRow(r++);
                row.createCell(0).setCellValue(c.id());
                row.createCell(1).setCellValue(c.name());
                row.createCell(2).setCellValue(c.type() == CustomerType.COMPANY ? "企业" : "个人");
                row.createCell(3).setCellValue(TIER_LABELS.getOrDefault(c.tier(), "普通客户"));
                row.createCell(4).setCellValue(safeText(c.phone()));
                row.createCell(5).setCellValue(safeText(c.company()));
                row.createCell(6).setCellValue(c.ownerName() == null ? "未分配" : c.ownerName());
                row.createCell(7).setCellValue(safeText(c.notes()));
            }

            Sheet bs = book.createSheet("业务记录");
            header(bs, List.of("业务编号", "业务标题", "客户", "业务类型", "业务日期", "交付状态", "负责人", "说明"));
            int br = 1;
            for (Business b : businesses) {
                Row row = bs.createRow(br++);
                row.createCell(0).setCellValue(businessNumber(b.id()));
                row.createCell(1).setCellValue(b.title());
                row.createCell(2).setCellValue(b.customerName() == null ? "受保护客户" : b.customerName());
                row.createCell(3).setCellValue(KIND_LABELS.getOrDefault(b.kind(), b.kind().name()));
                row.createCell(4).setCellValue(b.businessDate().toString());
                row.createCell(5).setCellValue(STATUS_LABELS.getOrDefault(b.status(), b.status().name()));
                row.createCell(6).setCellValue(safeText(b.ownerName()));
                row.createCell(7).setCellValue(safeText(b.notes()));
            }

            Sheet ms = book.createSheet(CrmExcelImport.SHEET_NAME);
            header(ms, CrmExcelImport.COLUMNS);
            int mr = 1;
            for (CrmOperationsService.AppMallOrderExportRow o : mallOrders) {
                Row row = ms.createRow(mr);
                row.createCell(0).setCellValue(mr);
                row.createCell(1).setCellValue(safeText(o.userName()));
                row.createCell(2).setCellValue(o.membershipEndsOn() == null ? "" : o.membershipEndsOn().toString());
                row.createCell(3).setCellValue(safeText(o.memberNotes()));
                row.createCell(4).setCellValue(o.memberSavedAmount() == null ? 0.0 : o.memberSavedAmount().doubleValue());
                row.createCell(5).setCellValue(o.activityCount());
                row.createCell(6).setCellValue(o.missedPrizeCount());
                row.createCell(7).setCellValue(safeText(o.orderNo()));
                row.createCell(8).setCellValue(safeText(o.consignee()));
                row.createCell(9).setCellValue(safeText(o.phone()));
                row.createCell(10).setCellValue(safeText(o.shippingAddress()));
                row.createCell(11).setCellValue(safeText(o.tradeNo()));
                row.createCell(12).setCellValue(safeText(o.expressCompany()));
                row.createCell(13).setCellValue(safeText(o.trackingNo()));
                row.createCell(14).setCellValue(safeText(o.productInfo()));
                row.createCell(15).setCellValue(decimalDouble(o.orderAmount()));
                row.createCell(16).setCellValue(decimalDouble(o.paidAmount()));
                row.createCell(17).setCellValue(safeText(o.orderStatusRaw()));
                row.createCell(18).setCellValue(o.orderedAt() == null ? "" : o.orderedAt().format(EXPORT_DT));
                row.createCell(19).setCellValue(safeText(o.paymentStatusRaw()));
                mr++;
            }
            book.write(out);
            return out.toByteArray();
        } finally {
            book.dispose();
            book.close();
        }
    }

    private static double decimalDouble(BigDecimal val) {
        return val == null ? 0.0 : val.doubleValue();
    }

    private static String safeText(String val) {
        return val == null ? "" : val;
    }

    private static void header(Sheet sheet, List<String> columns) {
        Row row = sheet.createRow(0);
        for (int i = 0; i < columns.size(); i++) {
            row.createCell(i).setCellValue(columns.get(i));
            sheet.setColumnWidth(i, 18 * 256);
        }
        sheet.createFreezePane(0, 1);
    }
}
