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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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
            BusinessKind.MEMBER_SERVICE, "会员服务",
            BusinessKind.OTHER, "其他事项"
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
            RevenueStatus.REFUNDED, "已退款", RevenueStatus.REVIEW, "部分退款待核对", RevenueStatus.PARTIAL, "部分退款已核对"
    );
    private static final Map<CustomerTier, String> TIER_LABELS = Map.of(
            CustomerTier.NORMAL, "普通客户",
            CustomerTier.VIP, "重要 VIP",
            CustomerTier.CONFIDENTIAL, "机密核心"
    );
    private static final Map<RevenueSourceType, String> SOURCE_LABELS = Map.of(
            RevenueSourceType.MALL_ORDER, "商城订单",
            RevenueSourceType.SERVICE_ITEM, "服务事项",
            RevenueSourceType.MEMBERSHIP_FEE, "客户会员费",
            RevenueSourceType.OTHER, "其他收入"
    );

    private final CrmFinanceService finance;
    private final CrmStaffService staff;
    private final CrmOperationsService operations;

    public CrmExportService(CrmFinanceService finance, CrmStaffService staff, CrmOperationsService operations) {
        this.finance = finance;
        this.staff = staff;
        this.operations = operations;
    }

    /** Web 营收台账脱敏导出（仅含单据短编号、脱敏订单编号与财务数据，绝不含客户明文隐私）。 */
    public byte[] exportRevenue(Actor actor, LocalDate from, LocalDate to) throws IOException {
        RevenueReport report = finance.report(actor, from, to);
        SXSSFWorkbook book = new SXSSFWorkbook(SXSSF_WINDOW);
        book.setCompressTempFiles(true);
        try (var out = new ByteArrayOutputStream()) {
            Sheet summary = book.createSheet("按收入来源汇总");
            header(summary, List.of("收入来源 / 分类", "已收款", "已退款", "待收款", "已核对净额", "待核对笔数"));
            int r = 1;
            for (RevenueTotal t : report.totals()) {
                Row row = summary.createRow(r++);
                String label = t.label() != null && !t.label().isBlank()
                        ? t.label()
                        : (t.kind() != null ? KIND_LABELS.getOrDefault(t.kind(), t.kind().name())
                        : SOURCE_LABELS.getOrDefault(t.sourceType(), "其他收入"));
                row.createCell(0).setCellValue(label);
                row.createCell(1).setCellValue(t.received().doubleValue());
                row.createCell(2).setCellValue(t.refunded().doubleValue());
                row.createCell(3).setCellValue(t.pending().doubleValue());
                row.createCell(4).setCellValue(t.net().doubleValue());
                row.createCell(5).setCellValue(t.reviewCount());
            }

            Sheet entries = book.createSheet("营收明细");
            header(entries, List.of("记账日期", "收入来源", "事项/来源分类", "单据/事项编号", "流水单号", "实付/记账金额", "状态", "来源方式", "商城订单编号", "订单原金额", "摘要说明", "记录编号", "原收款编号", "商城已核对退款", "退款依据"));
            int er = 1;
            for (Revenue e : report.entries()) {
                Row row = entries.createRow(er++);
                row.createCell(0).setCellValue(e.entryDate().toString());
                row.createCell(1).setCellValue(SOURCE_LABELS.getOrDefault(e.sourceType(), "服务事项"));
                row.createCell(2).setCellValue(e.kind() != null ? KIND_LABELS.getOrDefault(e.kind(), e.kind().name())
                        : SOURCE_LABELS.getOrDefault(e.sourceType(), "—"));
                row.createCell(3).setCellValue(e.getBusinessNumber());
                row.createCell(4).setCellValue(safeText(e.referenceNo()));
                row.createCell(5).setCellValue(e.amount().doubleValue());
                row.createCell(6).setCellValue(REV_STATUS_LABELS.getOrDefault(e.status(), e.status().name()));
                row.createCell(7).setCellValue(e.imported() ? "商城导入" : "手工登记");
                row.createCell(8).setCellValue(safeText(e.orderNo()));
                if (e.orderAmount() != null) {
                    row.createCell(9).setCellValue(e.orderAmount().doubleValue());
                } else {
                    row.createCell(9).setCellValue("");
                }
                row.createCell(10).setCellValue(safeText(e.description()));
                row.createCell(11).setCellValue(e.id());
                row.createCell(12).setCellValue(safeText(e.originalRevenueId()));
                if (e.confirmedRefund() != null) row.createCell(13).setCellValue(e.confirmedRefund().doubleValue());
                row.createCell(14).setCellValue(safeText(e.refundReason()));
            }
            book.write(out);
            return out.toByteArray();
        } finally {
            book.dispose();
            book.close();
        }
    }

    /** Web 员工年度/区间服务事项参与汇总导出（排除线上商城订单，单条聚合 SQL + 流式写入，绝不含客户明文隐私）。 */
    public byte[] exportStaffParticipation(Actor actor, LocalDate from, LocalDate to) throws IOException {
        List<StaffOverview> allStaff = staff.staff(actor);
        Map<String, ParticipationSummary> summaryMap = staff.participationSummaries(actor, from, to);
        SXSSFWorkbook book = new SXSSFWorkbook(SXSSF_WINDOW);
        book.setCompressTempFiles(true);
        try (var out = new ByteArrayOutputStream()) {
            Sheet sheet = book.createSheet("员工事项参与统计");
            header(sheet, List.of("姓名", "部门", "岗位", "入职日期", "账号状态", "参与总计", "经办场次", "协同场次", "已完成场次",
                    "线下赛演票务", "高端私宴", "企业参访", "线下沙龙", "会员服务", "其他事项"));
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
                row.createCell(9).setCellValue(sum.byKind().getOrDefault(BusinessKind.TICKETING, 0L));
                row.createCell(10).setCellValue(sum.byKind().getOrDefault(BusinessKind.PRIVATE_BANQUET, 0L));
                row.createCell(11).setCellValue(sum.byKind().getOrDefault(BusinessKind.BUSINESS_VISIT, 0L));
                row.createCell(12).setCellValue(sum.byKind().getOrDefault(BusinessKind.SALON, 0L));
                row.createCell(13).setCellValue(sum.byKind().getOrDefault(BusinessKind.MEMBER_SERVICE, 0L));
                row.createCell(14).setCellValue(sum.byKind().getOrDefault(BusinessKind.OTHER, 0L));
            }
            book.write(out);
            return out.toByteArray();
        } finally {
            book.dispose();
            book.close();
        }
    }

    /**
     * App 端受设备签名保护的客户档案、服务事项与线上商城订单台账导出：
     * - 严格遵循数据范围与客户隐私分级脱敏（仅全局管理权限可导出明文手机号/收货人/地址）；
     * - 严格按四层字段级权限物理裁剪列（无抽奖权限不导出活动/未中奖次数列；无返还权限不导出返还/订单金额/实付/支付状态列）。
     */
    public byte[] exportAppCustomersAndBusiness(Actor actor) throws IOException {
        actor.requireAny(Permission.CUSTOMER_MANAGE, Permission.SERVICE_ITEM_MANAGE, Permission.MALL_ORDER_VIEW);
        boolean plaintext = actor.managementWrite();
        boolean seeLottery = actor.canSeeLotteryMetrics();
        boolean seeRebate = actor.canSeeRebateAmount();

        SXSSFWorkbook book = new SXSSFWorkbook(SXSSF_WINDOW);
        book.setCompressTempFiles(true);
        try (var out = new ByteArrayOutputStream()) {
            if (actor.hasPermission(Permission.CUSTOMER_MANAGE)) {
                List<Customer> customers = operations.customers(actor);
                Sheet cs = book.createSheet("客户档案");
                header(cs, List.of("客户编号", "客户姓名", "客户类型", "客户分级", "负责部门", "联系电话", "公司名称", "授权跟进人", "备注"));
                int r = 1;
                for (Customer c : customers) {
                    Row row = cs.createRow(r++);
                    row.createCell(0).setCellValue(c.id());
                    row.createCell(1).setCellValue(c.name());
                    row.createCell(2).setCellValue(c.type() == CustomerType.COMPANY ? "企业" : "个人");
                    row.createCell(3).setCellValue(TIER_LABELS.getOrDefault(c.tier(), "普通客户"));
                    row.createCell(4).setCellValue(c.department() == null || c.department().isBlank() ? "公共池" : c.department());
                    row.createCell(5).setCellValue(plaintext ? safeText(c.phone()) : maskPhone(c.phone()));
                    row.createCell(6).setCellValue(safeText(c.company()));
                    String grantedNames = (c.grantedUsers() == null || c.grantedUsers().isEmpty())
                            ? "未单独授权"
                            : c.grantedUsers().stream().map(Employee::name).collect(Collectors.joining("、"));
                    row.createCell(7).setCellValue(grantedNames);
                    row.createCell(8).setCellValue(safeText(c.notes()));
                }
            }

            if (actor.hasPermission(Permission.SERVICE_ITEM_MANAGE)) {
                List<Business> items = operations.serviceItems(actor);
                Sheet bs = book.createSheet("服务事项");
                header(bs, List.of("事项编号", "事项标题", "客户", "事项分类", "事项日期", "交付状态", "归属部门", "经办人", "说明"));
                int br = 1;
                for (Business b : items) {
                    Row row = bs.createRow(br++);
                    row.createCell(0).setCellValue(itemNumber(b.id()));
                    row.createCell(1).setCellValue(b.title());
                    row.createCell(2).setCellValue(b.customerId() == null ? "公开/多客事项"
                            : (b.customerName() == null ? "受保护客户" : b.customerName()));
                    row.createCell(3).setCellValue(KIND_LABELS.getOrDefault(b.kind(), b.kind().name()));
                    row.createCell(4).setCellValue(b.businessDate().toString());
                    row.createCell(5).setCellValue(STATUS_LABELS.getOrDefault(b.status(), b.status().name()));
                    row.createCell(6).setCellValue(safeText(b.department()));
                    row.createCell(7).setCellValue(safeText(b.recordedByName() != null ? b.recordedByName() : b.ownerName()));
                    row.createCell(8).setCellValue(safeText(b.notes()));
                }
            }

            if (actor.hasPermission(Permission.MALL_ORDER_VIEW)) {
                List<CrmOperationsService.AppMallOrderExportRow> mallOrders = operations.appMallOrdersForExport(actor);
                Sheet ms = book.createSheet(CrmExcelImport.SHEET_NAME);
                List<String> cols = buildMallExportHeaders(seeLottery, seeRebate);
                header(ms, cols);
                int mr = 1;
                for (CrmOperationsService.AppMallOrderExportRow o : mallOrders) {
                    Row row = ms.createRow(mr);
                    int col = 0;
                    row.createCell(col++).setCellValue(mr);
                    row.createCell(col++).setCellValue(safeText(o.userName()));
                    row.createCell(col++).setCellValue(o.membershipEndsOn() == null ? "" : o.membershipEndsOn().toString());
                    row.createCell(col++).setCellValue(safeText(o.memberNotes()));
                    if (seeRebate) {
                        var savedCell = row.createCell(col++);
                        if (o.memberSavedAmount() != null) savedCell.setCellValue(o.memberSavedAmount().doubleValue());
                        else savedCell.setCellValue("");
                    }
                    if (seeLottery) {
                        var actCell = row.createCell(col++);
                        if (o.activityCount() != null) actCell.setCellValue(o.activityCount());
                        else actCell.setCellValue("");
                        var missedCell = row.createCell(col++);
                        if (o.missedPrizeCount() != null) missedCell.setCellValue(o.missedPrizeCount());
                        else missedCell.setCellValue("");
                    }
                    row.createCell(col++).setCellValue(safeText(o.orderNo()));
                    row.createCell(col++).setCellValue(plaintext ? safeText(o.consignee()) : maskName(o.consignee()));
                    row.createCell(col++).setCellValue(plaintext ? safeText(o.phone()) : maskPhone(o.phone()));
                    row.createCell(col++).setCellValue(plaintext ? safeText(o.shippingAddress()) : maskAddress(o.shippingAddress()));
                    row.createCell(col++).setCellValue(safeText(o.tradeNo()));
                    row.createCell(col++).setCellValue(safeText(o.expressCompany()));
                    row.createCell(col++).setCellValue(safeText(o.trackingNo()));
                    row.createCell(col++).setCellValue(safeText(o.productInfo()));
                    if (seeRebate) {
                        var orderAmtCell = row.createCell(col++);
                        if (o.orderAmount() != null) orderAmtCell.setCellValue(o.orderAmount().doubleValue());
                        else orderAmtCell.setCellValue("");
                        var paidAmtCell = row.createCell(col++);
                        if (o.paidAmount() != null) paidAmtCell.setCellValue(o.paidAmount().doubleValue());
                        else paidAmtCell.setCellValue("");
                    }
                    row.createCell(col++).setCellValue(safeText(o.orderStatusRaw()));
                    row.createCell(col++).setCellValue(o.orderedAt() == null ? "" : o.orderedAt().format(EXPORT_DT));
                    if (seeRebate) {
                        row.createCell(col++).setCellValue(safeText(o.paymentStatusRaw()));
                    }
                    mr++;
                }
            }

            book.write(out);
            return out.toByteArray();
        } finally {
            book.dispose();
            book.close();
        }
    }

    private static List<String> buildMallExportHeaders(boolean seeLottery, boolean seeRebate) {
        List<String> cols = new ArrayList<>();
        cols.add("序号");
        cols.add("用户名称");
        cols.add("会员到期日");
        cols.add("会员备注");
        if (seeRebate) cols.add("返还/已省金额");
        if (seeLottery) {
            cols.add("活动参与次数");
            cols.add("未中奖次数");
        }
        cols.add("订单编号");
        cols.add("收货人");
        cols.add("手机号");
        cols.add("收货地址");
        cols.add("交易单号");
        cols.add("快递公司");
        cols.add("快递单号");
        cols.add("商品信息");
        if (seeRebate) {
            cols.add("订单金额");
            cols.add("实付金额");
        }
        cols.add("订单状态");
        cols.add("下单时间");
        if (seeRebate) cols.add("支付状态");
        return cols;
    }

    static String maskPhone(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.strip();
        if (s.length() >= 7) {
            return s.substring(0, 3) + "****" + s.substring(s.length() - 4);
        }
        return "***";
    }

    static String maskName(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.strip();
        if (s.length() == 1) return "*";
        return s.substring(0, 1) + "*".repeat(Math.min(3, s.length() - 1));
    }

    static String maskAddress(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.strip();
        if (s.length() <= 6) return "***（已脱敏）";
        return s.substring(0, 6) + "***（已脱敏）";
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
