package com.pandora.server.crm;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.usermodel.XSSFComment;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.XMLFilterImpl;

import javax.xml.parsers.SAXParserFactory;
import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.zip.ZipInputStream;

import static com.pandora.server.crm.CrmAccessService.Actor;
import static com.pandora.server.crm.CrmAccessService.invalid;
import static com.pandora.server.crm.CrmData.*;

@Service
public class CrmExcelImport {
    static final String MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    static final String CSV_MIME = "text/csv";
    static final String SHEET_NAME = "线上商城订单";
    static final int MAX_ROWS = 20_000;
    static final int MAX_BYTES = CrmAppRequestFilter.MAX_BODY; // 20 MiB
    private static final long MAX_ZIP_EXPANDED = 200L * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 200;
    private static final String EXCEL_SERIAL_PREFIX = "__EXCEL_SERIAL__:";
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("999999999999.99");

    static {
        // Real 10k-20k row mall .xlsx sheets have repetitive XML that legitimately compresses >100:1;
        // checkArchive() enforces our strict 200 MiB total expanded byte & entry-count limits first.
        org.apache.poi.openxml4j.util.ZipSecureFile.setMinInflateRatio(0.0005);
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxEntrySize(MAX_ZIP_EXPANDED);
    }

    static final List<String> COLUMNS = List.of(
            "序号", "用户名称", "会员到期日", "会员备注", "会员权益已省金额",
            "活动参与次数", "未中奖次数", "订单编号", "收货人", "手机号",
            "收货地址", "交易单号", "快递公司", "快递单号", "商品信息",
            "订单金额", "实付金额", "订单状态", "下单时间", "支付状态"
    );

    private static final Set<String> LEGACY_SHEETS = Set.of("导入说明", "会员", "订单");

    private static final Map<String, BusinessStatus> ORDER_STATUS_MAP = Map.ofEntries(
            Map.entry("待付款", BusinessStatus.PLANNED),
            Map.entry("未付款", BusinessStatus.PLANNED),
            Map.entry("待支付", BusinessStatus.PLANNED),
            Map.entry("待开展", BusinessStatus.PLANNED),
            Map.entry("已下单", BusinessStatus.PLANNED),
            Map.entry("待确认", BusinessStatus.PLANNED),
            Map.entry("待发货", BusinessStatus.IN_PROGRESS),
            Map.entry("已发货", BusinessStatus.IN_PROGRESS),
            Map.entry("待收货", BusinessStatus.IN_PROGRESS),
            Map.entry("配送中", BusinessStatus.IN_PROGRESS),
            Map.entry("运输中", BusinessStatus.IN_PROGRESS),
            Map.entry("处理中", BusinessStatus.IN_PROGRESS),
            Map.entry("进行中", BusinessStatus.IN_PROGRESS),
            Map.entry("部分发货", BusinessStatus.IN_PROGRESS),
            Map.entry("配货中", BusinessStatus.IN_PROGRESS),
            Map.entry("已完成", BusinessStatus.COMPLETED),
            Map.entry("已签收", BusinessStatus.COMPLETED),
            Map.entry("交易成功", BusinessStatus.COMPLETED),
            Map.entry("已收货", BusinessStatus.COMPLETED),
            Map.entry("已核销", BusinessStatus.COMPLETED),
            Map.entry("已取消", BusinessStatus.CANCELLED),
            Map.entry("已关闭", BusinessStatus.CANCELLED),
            Map.entry("交易关闭", BusinessStatus.CANCELLED),
            Map.entry("已作废", BusinessStatus.CANCELLED),
            Map.entry("已退款", BusinessStatus.CANCELLED),
            Map.entry("退款中", BusinessStatus.CANCELLED),
            Map.entry("退款完成", BusinessStatus.CANCELLED),
            Map.entry("售后中", BusinessStatus.CANCELLED),
            Map.entry("售后完成", BusinessStatus.CANCELLED),
            Map.entry("已退货", BusinessStatus.CANCELLED)
    );

    private static final Map<String, RevenueStatus> PAYMENT_STATUS_MAP = Map.ofEntries(
            Map.entry("未支付", RevenueStatus.PENDING),
            Map.entry("待支付", RevenueStatus.PENDING),
            Map.entry("待付款", RevenueStatus.PENDING),
            Map.entry("待收款", RevenueStatus.PENDING),
            Map.entry("未付款", RevenueStatus.PENDING),
            Map.entry("已支付", RevenueStatus.RECEIVED),
            Map.entry("支付成功", RevenueStatus.RECEIVED),
            Map.entry("已付款", RevenueStatus.RECEIVED),
            Map.entry("已收款", RevenueStatus.RECEIVED),
            Map.entry("已退款", RevenueStatus.REFUNDED),
            Map.entry("全额退款", RevenueStatus.REFUNDED),
            Map.entry("部分退款", RevenueStatus.REVIEW),
            Map.entry("退款成功", RevenueStatus.REFUNDED),
            Map.entry("退款完成", RevenueStatus.REFUNDED)
    );

    private static final List<DateTimeFormatter> DATETIME_FORMATS = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
            DateTimeFormatter.ofPattern("yyyy/M/d H:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy/M/d H:mm"),
            DateTimeFormatter.ofPattern("yyyy-M-d H:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-M-d H:mm"),
            DateTimeFormatter.ISO_LOCAL_DATE_TIME
    );

    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("yyyy/M/d"),
            DateTimeFormatter.ofPattern("yyyy-M-d"),
            DateTimeFormatter.ofPattern("yyyy.M.d")
    );

    private final CrmStoreService store;
    private final CrmStoreSyncProperties syncProperties;

    public CrmExcelImport(CrmStoreService store, CrmStoreSyncProperties syncProperties) {
        this.store = store;
        this.syncProperties = syncProperties;
    }

    byte[] template() throws IOException {
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            Sheet sheet = book.createSheet(SHEET_NAME);
            var header = sheet.createRow(0);
            var textStyle = book.createCellStyle();
            textStyle.setDataFormat(book.createDataFormat().getFormat("@"));
            Set<Integer> textCols = Set.of(0, 7, 9, 11, 13);
            for (int i = 0; i < COLUMNS.size(); i++) {
                header.createCell(i).setCellValue(COLUMNS.get(i));
                sheet.setColumnWidth(i, (i == 10 || i == 14 ? 32 : 18) * 256);
                if (textCols.contains(i)) sheet.setDefaultColumnStyle(i, textStyle);
            }
            sheet.createFreezePane(0, 1);
            var helper = sheet.getDataValidationHelper();
            addChoices(sheet, helper, 17, "待付款", "待发货", "已发货", "待收货", "已完成", "已取消", "已关闭", "已退款");
            addChoices(sheet, helper, 19, "未支付", "已支付", "已退款");
            book.write(out);
            return out.toByteArray();
        }
    }

    private static void addChoices(Sheet sheet, DataValidationHelper helper, int column, String... choices) {
        var range = new org.apache.poi.ss.util.CellRangeAddressList(1, MAX_ROWS, column, column);
        var validation = helper.createValidation(helper.createExplicitListConstraint(choices), range);
        validation.setShowErrorBox(false);
        sheet.addValidationData(validation);
    }

    public ImportResult importFile(Actor actor, byte[] data) {
        return importFile(actor, data, null, null);
    }

    public ImportResult importFile(Actor actor, byte[] data, String fileName, String sourceOverride) {
        actor.require(Permission.MALL_IMPORT);
        String source = (sourceOverride != null && !sourceOverride.isBlank())
                ? sourceOverride
                : (syncProperties != null && !syncProperties.getSource().isBlank() ? syncProperties.getSource() : "mall");
        List<FlatMallOrder> orders = parse(data, fileName);
        return store.importFlatOrders(actor, source, orders);
    }

    List<FlatMallOrder> parse(byte[] data) {
        return parse(data, null);
    }

    List<FlatMallOrder> parse(byte[] data, String fileName) {
        if (data == null || data.length == 0) {
            throw invalid("请选择不超过 20 MiB 的 .xlsx 或 .csv 文件");
        }
        if (data.length > MAX_BYTES) {
            throw invalid("导入文件超过 20 MiB 上限，请拆分后上传");
        }
        boolean isZip = data.length >= 4 && data[0] == 'P' && data[1] == 'K';
        String lowerName = fileName == null ? "" : fileName.strip().toLowerCase(Locale.ROOT);
        if (isZip) {
            if (lowerName.endsWith(".csv")) {
                throw invalid("文件扩展名为 .csv，但内容为压缩工作簿，请检查文件格式");
            }
            return parseXlsx(data);
        }
        if (lowerName.endsWith(".xlsx")) {
            throw invalid("无法读取 .xlsx 工作簿，请用 Excel 另存为标准 .xlsx 或 .csv 后重试");
        }
        if (looksBinary(data)) {
            throw invalid("仅支持标准 20 列 .xlsx 工作簿或 UTF-8/GBK 编码 .csv 文件");
        }
        return parseCsv(data);
    }

    private static boolean looksBinary(byte[] data) {
        int limit = Math.min(data.length, 4096);
        for (int i = 0; i < limit; i++) {
            if (data[i] == 0) return true;
        }
        return false;
    }

    private List<FlatMallOrder> parseXlsx(byte[] data) {
        try {
            checkArchive(data);
            try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(data))) {
                XSSFReader reader = new XSSFReader(pkg);
                boolean date1904 = isDate1904(reader);
                StylesTable styles = reader.getStylesTable();
                org.apache.poi.xssf.model.SharedStrings strings =
                        pkg.getPartsByContentType(org.apache.poi.xssf.usermodel.XSSFRelation.SHARED_STRINGS.getContentType()).isEmpty()
                                ? null
                                : new ReadOnlySharedStringsTable(pkg);

                List<String> sheetNames = new ArrayList<>();
                XSSFReader.SheetIterator probe = (XSSFReader.SheetIterator) reader.getSheetsData();
                while (probe.hasNext()) {
                    try (InputStream ignored = probe.next()) {
                        sheetNames.add(probe.getSheetName());
                    }
                }
                if (sheetNames.isEmpty()) {
                    throw invalid("工作簿不含任何工作表，请使用最新 20 列单表模板");
                }
                if (sheetNames.size() == 3 && new HashSet<>(sheetNames).equals(LEGACY_SHEETS)) {
                    throw invalid("请使用最新 20 列单表「线上商城订单」模板（旧三表模板已下线）");
                }

                XSSFReader.SheetIterator sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
                try (InputStream sheetStream = sheets.next()) {
                    var collector = new RowCollector(date1904);
                    SAXParserFactory saxFactory = SAXParserFactory.newInstance();
                    saxFactory.setNamespaceAware(true);
                    saxFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                    saxFactory.setFeature("http://xml.org/sax/features/external-general-entities", false);
                    saxFactory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
                    XMLReader baseReader = saxFactory.newSAXParser().getXMLReader();
                    FormulaBlockingFilter filter = new FormulaBlockingFilter(baseReader, collector);
                    DataFormatter formatter = new PlainNumberDataFormatter(date1904);
                    XSSFSheetXMLHandler handler = new XSSFSheetXMLHandler(styles, null, strings, collector, formatter, false);
                    filter.setContentHandler(handler);
                    filter.parse(new InputSource(sheetStream));
                    return collector.finish();
                }
            }
        } catch (ResponseStatusException invalid) {
            throw invalid;
        } catch (FormulaDetectedException formula) {
            String col = formula.columnName != null ? formula.columnName : CellReference.convertNumToColString(formula.colIndex);
            throw cellError(formula.rowNumber, col, "请将公式粘贴为值");
        } catch (IOException | RuntimeException | SAXException | javax.xml.parsers.ParserConfigurationException
                 | org.apache.poi.openxml4j.exceptions.OpenXML4JException unreadable) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,
                    "无法读取 .xlsx 工作簿，请用 Excel 另存为标准 .xlsx 后重试", unreadable);
        }
    }

    private static boolean isDate1904(XSSFReader reader) {
        try (InputStream wb = reader.getWorkbookData()) {
            byte[] bytes = wb.readNBytes(256 * 1024);
            String xml = new String(bytes, StandardCharsets.UTF_8);
            return xml.contains("date1904=\"1\"") || xml.contains("date1904=\"true\"");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void checkArchive(byte[] data) throws IOException {
        try (var channel = new org.apache.commons.compress.utils.SeekableInMemoryByteChannel(data);
             var zip = org.apache.commons.compress.archivers.zip.ZipFile.builder().setSeekableByteChannel(channel).get()) {
            byte[] buffer = new byte[8192];
            long expanded = 0;
            int entries = 0;
            var names = new HashSet<String>();
            var en = zip.getEntries();
            while (en.hasMoreElements()) {
                var entry = en.nextElement();
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (name.contains("vba") || name.startsWith("xl/externallinks/") || name.startsWith("xl/embeddings/")) {
                    throw invalid("工作簿不能包含宏、外部链接或嵌入文件");
                }
                if (++entries > MAX_ZIP_ENTRIES || !names.add(name)) {
                    throw invalid("工作簿结构无效，请使用标准 20 列导入模板");
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    for (int bytes; (bytes = in.read(buffer)) != -1; ) {
                        expanded += bytes;
                        if (expanded > MAX_ZIP_EXPANDED) {
                            throw invalid("工作簿解压后过大，请拆分后导入");
                        }
                    }
                }
            }
        }
    }

    private List<FlatMallOrder> parseCsv(byte[] data) {
        String text = decodeCsv(data);
        var collector = new RowCollector(false);
        List<String> currentRow = new ArrayList<>(24);
        StringBuilder field = new StringBuilder(64);
        boolean inQuotes = false;
        int rowIndex = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < len && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else {
                if (c == '"' && field.isEmpty()) {
                    inQuotes = true;
                } else if (c == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (c == '\r' || c == '\n') {
                    if (c == '\r' && i + 1 < len && text.charAt(i + 1) == '\n') i++;
                    currentRow.add(field.toString());
                    field.setLength(0);
                    collector.acceptCsvRow(rowIndex++, currentRow);
                    currentRow.clear();
                } else {
                    field.append(c);
                }
            }
        }
        if (inQuotes) {
            throw cellError(rowIndex + 1, "CSV", "存在未闭合的双引号");
        }
        if (!field.isEmpty() || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            collector.acceptCsvRow(rowIndex, currentRow);
        }
        return collector.finish();
    }

    private static String decodeCsv(byte[] data) {
        int offset = 0;
        if (data.length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        try {
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return decoder.decode(ByteBuffer.wrap(data, offset, data.length - offset)).toString();
        } catch (CharacterCodingException notUtf8) {
            return new String(data, offset, data.length - offset, Charset.forName("GB18030"));
        }
    }

    private static final class PlainNumberDataFormatter extends DataFormatter {
        private final boolean date1904;

        PlainNumberDataFormatter(boolean date1904) {
            super(Locale.CHINA);
            this.date1904 = date1904;
        }

        @Override
        public String formatRawCellContents(double value, int formatIndex, String formatString, boolean use1904Windowing) {
            if (DateUtil.isADateFormat(formatIndex, formatString) && DateUtil.isValidExcelDate(value)) {
                return EXCEL_SERIAL_PREFIX + value;
            }
            if (!Double.isFinite(value)) return "";
            BigDecimal bd = BigDecimal.valueOf(value).stripTrailingZeros();
            return bd.scale() <= 0 ? bd.setScale(0, RoundingMode.UNNECESSARY).toPlainString() : bd.toPlainString();
        }
    }

    private static final class FormulaDetectedException extends RuntimeException {
        final int rowNumber;
        final int colIndex;
        final String columnName;

        FormulaDetectedException(int rowNumber, int colIndex, String columnName) {
            this.rowNumber = rowNumber;
            this.colIndex = colIndex;
            this.columnName = columnName;
        }
    }

    private static final class FormulaBlockingFilter extends XMLFilterImpl {
        private final RowCollector collector;
        private int currentRow = 1;
        private int currentCol = 0;

        FormulaBlockingFilter(XMLReader parent, RowCollector collector) {
            super(parent);
            this.collector = collector;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts) throws SAXException {
            if ("row".equals(localName)) {
                String r = atts.getValue("r");
                if (r != null && !r.isBlank()) {
                    try { currentRow = Integer.parseInt(r); } catch (NumberFormatException ignored) {}
                }
            } else if ("c".equals(localName)) {
                String ref = atts.getValue("r");
                if (ref != null && !ref.isBlank()) {
                    currentCol = new CellReference(ref).getCol();
                }
            } else if ("f".equals(localName)) {
                throw new FormulaDetectedException(currentRow, currentCol, collector.headerNameAt(currentCol));
            }
            super.startElement(uri, localName, qName, atts);
        }
    }

    private final class RowCollector implements XSSFSheetXMLHandler.SheetContentsHandler {
        private final boolean date1904;
        private final Map<Integer, String> rawHeaders = new HashMap<>();
        private int[] columnPositions;
        private final Map<Integer, String> currentCells = new HashMap<>();
        private int currentRowNum = -1;
        private final Set<String> seenOrders = new HashSet<>();
        private final List<FlatMallOrder> orders = new ArrayList<>();

        RowCollector(boolean date1904) {
            this.date1904 = date1904;
        }

        String headerNameAt(int colIndex) {
            return rawHeaders.get(colIndex);
        }

        @Override
        public void startRow(int rowNum) {
            currentRowNum = rowNum;
            currentCells.clear();
        }

        @Override
        public void cell(String cellReference, String formattedValue, XSSFComment comment) {
            if (cellReference == null || formattedValue == null) return;
            int col = new CellReference(cellReference).getCol();
            currentCells.put(col, formattedValue);
        }

        @Override
        public void endRow(int rowNum) {
            if (rowNum == 0) {
                parseHeader(currentCells);
                return;
            }
            if (columnPositions == null) {
                throw invalid("缺少 20 列标准表头，请使用最新「线上商城订单」模板");
            }
            if (isAllBlank(currentCells.values())) return;
            processDataRow(rowNum + 1, colIdx -> currentCells.getOrDefault(columnPositions[colIdx], ""));
        }

        void acceptCsvRow(int rowNum, List<String> cells) {
            if (rowNum == 0) {
                Map<Integer, String> map = new HashMap<>();
                for (int i = 0; i < cells.size(); i++) map.put(i, cells.get(i));
                parseHeader(map);
                return;
            }
            if (columnPositions == null) {
                throw invalid("缺少 20 列标准表头，请使用最新「线上商城订单」模板");
            }
            if (isAllBlank(cells)) return;
            for (int c = 0; c < COLUMNS.size(); c++) {
                int pos = columnPositions[c];
                String val = pos < cells.size() ? cells.get(pos) : "";
                if (val != null && val.stripLeading().matches("^=[A-Za-z0-9(+-].*")) {
                    throw cellError(rowNum + 1, COLUMNS.get(c), "请将公式粘贴为值");
                }
            }
            processDataRow(rowNum + 1, colIdx -> {
                int pos = columnPositions[colIdx];
                return pos < cells.size() ? cells.get(pos) : "";
            });
        }

        private void parseHeader(Map<Integer, String> headerCells) {
            rawHeaders.clear();
            Map<String, Integer> byName = new HashMap<>();
            for (var entry : headerCells.entrySet()) {
                String name = entry.getValue() == null ? "" : entry.getValue().strip();
                if (name.isEmpty()) continue;
                rawHeaders.put(entry.getKey(), name);
                if (byName.containsKey(name) && COLUMNS.contains(name)) {
                    throw cellError(1, name, "表头重复");
                }
                byName.put(name, entry.getKey());
            }
            columnPositions = new int[COLUMNS.size()];
            for (int i = 0; i < COLUMNS.size(); i++) {
                String col = COLUMNS.get(i);
                Integer pos = byName.get(col);
                if (pos == null) {
                    throw cellError(1, col, "缺少表头，请使用最新 20 列「线上商城订单」导入模板");
                }
                columnPositions[i] = pos;
            }
        }

        private void processDataRow(int excelRow, java.util.function.IntFunction<String> getter) {
            if (orders.size() >= MAX_ROWS) {
                throw cellError(excelRow, COLUMNS.get(7), "单批最多导入 " + MAX_ROWS + " 条订单记录");
            }
            String seqNo = cleanText(getter.apply(0), excelRow, 0, false, 40);
            String userName = cleanText(getter.apply(1), excelRow, 1, false, 100);
            LocalDate membershipEndsOn = parseOptionalDate(getter.apply(2), excelRow, 2, date1904);
            String memberNotes = cleanText(getter.apply(3), excelRow, 3, false, 500);
            BigDecimal memberSavedAmount = parseAmount(getter.apply(4), excelRow, 4, false);
            Integer activityCount = parseNonNegInt(getter.apply(5), excelRow, 5);
            Integer missedPrizeCount = parseNonNegInt(getter.apply(6), excelRow, 6);
            String orderNo = cleanText(getter.apply(7), excelRow, 7, true, 100);
            if (!seenOrders.add(orderNo)) {
                throw cellError(excelRow, COLUMNS.get(7), "订单编号重复");
            }
            String consignee = cleanText(getter.apply(8), excelRow, 8, false, 100);
            String phone = cleanPhone(getter.apply(9), excelRow, 9);
            if (userName.isEmpty() && phone.isEmpty() && consignee.isEmpty()) {
                throw cellError(excelRow, COLUMNS.get(1), "用户名称、收货人与手机号不能同时为空");
            }
            String shippingAddress = cleanText(getter.apply(10), excelRow, 10, false, 500);
            String tradeNo = cleanText(getter.apply(11), excelRow, 11, false, 100);
            String expressCompany = cleanText(getter.apply(12), excelRow, 12, false, 80);
            String trackingNo = cleanText(getter.apply(13), excelRow, 13, false, 100);
            String productInfo = cleanText(getter.apply(14), excelRow, 14, false, 10_000);
            BigDecimal orderAmount = parseAmount(getter.apply(15), excelRow, 15, true);
            String paymentStatusRaw = cleanText(getter.apply(19), excelRow, 19, true, 40);
            RevenueStatus paymentStatus = PAYMENT_STATUS_MAP.get(paymentStatusRaw);
            if (paymentStatus == null) {
                throw cellError(excelRow, COLUMNS.get(19), "无法识别该支付状态，请填写未支付/已支付/已退款等标准状态");
            }
            BigDecimal paidAmount = parseAmount(getter.apply(16), excelRow, 16, paymentStatus != RevenueStatus.PENDING);
            if (paidAmount == null) paidAmount = BigDecimal.ZERO.setScale(2);
            String orderStatusRaw = cleanText(getter.apply(17), excelRow, 17, true, 40);
            BusinessStatus orderStatus = ORDER_STATUS_MAP.get(orderStatusRaw);
            if (orderStatus == null) {
                throw cellError(excelRow, COLUMNS.get(17), "无法识别该订单状态，请填写待付款/待发货/已发货/已完成/已取消等标准状态");
            }
            LocalDateTime orderedAt = parseRequiredDateTime(getter.apply(18), excelRow, 18, date1904);

            orders.add(new FlatMallOrder(
                    excelRow, seqNo, userName, membershipEndsOn, memberNotes, memberSavedAmount,
                    activityCount, missedPrizeCount, orderNo, consignee, phone, shippingAddress,
                    tradeNo, expressCompany, trackingNo, productInfo, orderAmount, paidAmount,
                    orderStatus, orderStatusRaw, orderedAt, paymentStatus, paymentStatusRaw
            ));
        }

        List<FlatMallOrder> finish() {
            if (columnPositions == null) {
                throw invalid("缺少 20 列标准表头，请使用最新「线上商城订单」模板");
            }
            if (orders.isEmpty()) {
                throw invalid("订单表格至少填写一条有效数据");
            }
            return orders;
        }
    }

    private static boolean isAllBlank(Collection<String> values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return false;
        }
        return true;
    }

    private static String cleanText(String raw, int row, int colIdx, boolean required, int limit) {
        String value = raw == null ? "" : raw.strip();
        if (value.startsWith(EXCEL_SERIAL_PREFIX)) {
            value = value.substring(EXCEL_SERIAL_PREFIX.length()).strip();
        }
        if (required && value.isEmpty()) {
            throw cellError(row, COLUMNS.get(colIdx), "不能为空");
        }
        if (value.length() > limit) {
            throw cellError(row, COLUMNS.get(colIdx), "不能超过 " + limit + " 个字符");
        }
        return value;
    }

    private static String cleanPhone(String raw, int row, int colIdx) {
        String value = cleanText(raw, row, colIdx, false, 40);
        if (value.matches("^[0-9]+\\.0+$")) {
            value = value.substring(0, value.indexOf('.'));
        }
        return value;
    }

    private static Integer parseNonNegInt(String raw, int row, int colIdx) {
        String value = raw == null ? "" : raw.strip();
        if (value.isEmpty() || "-".equals(value) || "无".equals(value)) return null;
        try {
            BigDecimal bd = new BigDecimal(value);
            if (bd.signum() < 0 || bd.stripTrailingZeros().scale() > 0 || bd.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
                throw new NumberFormatException();
            }
            return bd.intValueExact();
        } catch (RuntimeException e) {
            throw cellError(row, COLUMNS.get(colIdx), "须为非负整数");
        }
    }

    private static BigDecimal parseAmount(String raw, int row, int colIdx, boolean required) {
        String value = raw == null ? "" : raw.strip();
        if (value.startsWith("¥") || value.startsWith("￥")) {
            value = value.substring(1).strip();
        }
        value = value.replace(",", "");
        if (value.isEmpty() || "-".equals(value)) {
            if (required) throw cellError(row, COLUMNS.get(colIdx), "不能为空");
            return null;
        }
        try {
            BigDecimal bd = new BigDecimal(value).stripTrailingZeros();
            if (bd.signum() >= 0 && bd.scale() <= 2 && bd.compareTo(MAX_AMOUNT) <= 0) {
                return bd.setScale(2, RoundingMode.UNNECESSARY);
            }
        } catch (RuntimeException ignored) {
            // Keep error message independent of private cell value.
        }
        throw cellError(row, COLUMNS.get(colIdx), "金额须非负，最多 12 位整数和两位小数");
    }

    private static LocalDate parseOptionalDate(String raw, int row, int colIdx, boolean date1904) {
        String value = raw == null ? "" : raw.strip();
        if (value.isEmpty() || "-".equals(value) || "无".equals(value) || "未开通".equals(value) || "非会员".equals(value)) {
            return null;
        }
        try {
            if (value.startsWith(EXCEL_SERIAL_PREFIX)) {
                double serial = Double.parseDouble(value.substring(EXCEL_SERIAL_PREFIX.length()));
                if (serial > 0 && serial <= 2958465 && (date1904 || Math.floor(serial) != 60)) {
                    return DateUtil.getLocalDateTime(serial, date1904).toLocalDate();
                }
            }
            for (DateTimeFormatter fmt : DATE_FORMATS) {
                try { return LocalDate.parse(value, fmt); } catch (DateTimeParseException ignored) {}
            }
            for (DateTimeFormatter fmt : DATETIME_FORMATS) {
                try { return LocalDateTime.parse(value, fmt).toLocalDate(); } catch (DateTimeParseException ignored) {}
            }
        } catch (RuntimeException ignored) {}
        throw cellError(row, COLUMNS.get(colIdx), "请填写有效的日期（如 YYYY-MM-DD）或留空");
    }

    private static LocalDateTime parseRequiredDateTime(String raw, int row, int colIdx, boolean date1904) {
        String value = raw == null ? "" : raw.strip();
        if (value.isEmpty()) {
            throw cellError(row, COLUMNS.get(colIdx), "不能为空");
        }
        try {
            if (value.startsWith(EXCEL_SERIAL_PREFIX)) {
                double serial = Double.parseDouble(value.substring(EXCEL_SERIAL_PREFIX.length()));
                if (serial > 0 && serial <= 2958465 && (date1904 || Math.floor(serial) != 60)) {
                    return DateUtil.getLocalDateTime(serial, date1904).withNano(0);
                }
            }
            for (DateTimeFormatter fmt : DATETIME_FORMATS) {
                try { return LocalDateTime.parse(value, fmt).withNano(0); } catch (DateTimeParseException ignored) {}
            }
            for (DateTimeFormatter fmt : DATE_FORMATS) {
                try { return LocalDate.parse(value, fmt).atStartOfDay(); } catch (DateTimeParseException ignored) {}
            }
        } catch (RuntimeException ignored) {}
        throw cellError(row, COLUMNS.get(colIdx), "请填写有效的下单时间（如 YYYY-MM-DD HH:mm:ss 或 Excel 日期时间）");
    }

    static ResponseStatusException cellError(int row, String column, String message) {
        return invalid("第 " + row + " 行「" + column + "」" + message);
    }

    static ResponseStatusException cellError(String sheet, int row, String column, String message) {
        return invalid("「" + sheet + "」第 " + row + " 行「" + column + "」" + message);
    }
}
