package com.pandora.server.crm;

import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.OperationLogService;
import jakarta.validation.Valid;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.pandora.server.crm.CrmData.*;

@RestController
@RequestMapping("/api")
public class CrmController {
    private final CrmAccessService access;
    private final CrmOperationsService operations;
    private final CrmFinanceService finance;
    private final CrmStaffService staff;
    private final CrmStoreSyncService storeSync;
    private final CrmExportService exportService;
    private final CrmExcelImport excel;
    private final OperationLogService operationLogService;
    private final UserRepository users;

    public CrmController(CrmAccessService access, CrmOperationsService operations, CrmFinanceService finance,
                         CrmStaffService staff, CrmStoreSyncService storeSync, CrmExportService exportService,
                         CrmExcelImport excel, OperationLogService operationLogService, UserRepository users) {
        this.access = access;
        this.operations = operations;
        this.finance = finance;
        this.staff = staff;
        this.storeSync = storeSync;
        this.exportService = exportService;
        this.excel = excel;
        this.operationLogService = operationLogService;
        this.users = users;
    }

    private void audit(UserDetails user, String action, String target, String summary) {
        if (user == null) return;
        try {
            String name = users.findById(user.getUsername()).map(com.pandora.server.model.User::getName).orElse(user.getUsername());
            operationLogService.record(user.getUsername(), name, action, target, summary);
        } catch (RuntimeException ignored) { }
    }

    @GetMapping("/crm/access")
    public Access access(@AuthenticationPrincipal UserDetails user) {
        return actor(user).access();
    }

    @GetMapping("/admin/crm/roles/{id}")
    public Set<Job> roles(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        return access.assignments(actor(user), id);
    }

    @PutMapping("/admin/crm/roles/{id}")
    public Set<Job> assign(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                           @Valid @RequestBody JobInput input) {
        Set<Job> saved = access.assign(actor(user), id, input.jobs());
        String target = users.findById(id).map(com.pandora.server.model.User::getName).orElse(id);
        audit(user, "分配CRM岗位", target, saved.isEmpty() ? "清空 CRM 岗位" : "岗位 " + saved);
        return saved;
    }

    @GetMapping({"/crm/summary/customers", "/crm/customers", "/admin/crm/customers"})
    public Object customers(@AuthenticationPrincipal UserDetails user,
                            @RequestParam(required = false) Integer page,
                            @RequestParam(required = false) Integer size,
                            @RequestParam(required = false) String keyword,
                            @RequestParam(required = false) CustomerType type) {
        if (page != null) {
            return operations.customerSummariesPage(actor(user), page, size == null ? 50 : size, keyword, type);
        }
        return operations.customerSummaries(actor(user));
    }

    @GetMapping({"/crm/summary/business", "/crm/business"})
    public Object business(@AuthenticationPrincipal UserDetails user,
                           @RequestParam(required = false) Integer page,
                           @RequestParam(required = false) Integer size,
                           @RequestParam(required = false) String keyword,
                           @RequestParam(required = false) BusinessKind kind,
                           @RequestParam(required = false) BusinessStatus status,
                           @RequestParam(required = false) LocalDate from,
                           @RequestParam(required = false) LocalDate to) {
        if (page != null) {
            return operations.businessSummariesPage(actor(user), page, size == null ? 50 : size,
                    keyword, kind, status, from, to);
        }
        return operations.businessSummaries(actor(user));
    }

    @GetMapping("/crm/overview/business")
    public List<BusinessOverviewItem> businessOverview(@AuthenticationPrincipal UserDetails user) {
        return operations.businessOverview(actor(user));
    }

    @GetMapping("/crm/participation/me")
    public List<StaffParticipation> participation(@AuthenticationPrincipal UserDetails user,
                                                  @RequestParam(required = false) LocalDate from,
                                                  @RequestParam(required = false) LocalDate to) {
        return operations.participation(actor(user), from, to);
    }

    @GetMapping("/crm/revenue/business")
    public List<RevenueBusiness> revenueBusiness(@AuthenticationPrincipal UserDetails user) {
        return finance.businessChoices(actor(user));
    }

    @GetMapping("/crm/revenue")
    public RevenueReport revenue(@AuthenticationPrincipal UserDetails user,
                                 @RequestParam LocalDate from,
                                 @RequestParam LocalDate to,
                                 @RequestParam(required = false) Integer page,
                                 @RequestParam(required = false) Integer size,
                                 @RequestParam(required = false) String keyword,
                                 @RequestParam(required = false) BusinessKind kind,
                                 @RequestParam(required = false) RevenueStatus status) {
        return finance.report(actor(user), from, to, page, size, keyword, kind, status);
    }

    @GetMapping(path = "/crm/revenue/export", produces = CrmExcelImport.MIME)
    public ResponseEntity<byte[]> exportRevenue(@AuthenticationPrincipal UserDetails user, @RequestParam LocalDate from,
                                                @RequestParam LocalDate to) throws IOException {
        byte[] bytes = exportService.exportRevenue(actor(user), from, to);
        String filename = "revenue-" + from + "_" + to + ".xlsx";
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(CrmExcelImport.MIME))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(filename, StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(bytes);
    }

    @PostMapping("/crm/revenue")
    public Map<String, String> createRevenue(@AuthenticationPrincipal UserDetails user, @Valid @RequestBody RevenueInput input) {
        String id = finance.save(actor(user), null, input);
        audit(user, "登记营收记录", businessNumber(input.businessId()), "状态 " + input.status() + " · 日期 " + input.entryDate());
        return Map.of("id", id);
    }

    @PutMapping("/crm/revenue/{id}")
    public Map<String, String> updateRevenue(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                             @Valid @RequestBody RevenueInput input) {
        String saved = finance.save(actor(user), id, input);
        audit(user, "更新营收记录", businessNumber(input.businessId()), "状态 " + input.status() + " · 日期 " + input.entryDate());
        return Map.of("id", saved);
    }

    @DeleteMapping("/crm/revenue/{id}")
    public ResponseEntity<Void> deleteRevenue(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        finance.deleteRevenue(actor(user), id);
        audit(user, "删除营收记录", "营收台账", "删除了手工营收记录");
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/crm/staff")
    public List<StaffOverview> staff(@AuthenticationPrincipal UserDetails user) {
        return staff.staff(actor(user));
    }

    @GetMapping(path = "/crm/staff/participation/export", produces = CrmExcelImport.MIME)
    public ResponseEntity<byte[]> exportStaffParticipation(@AuthenticationPrincipal UserDetails user,
                                                           @RequestParam(required = false) LocalDate from,
                                                           @RequestParam(required = false) LocalDate to) throws IOException {
        byte[] bytes = exportService.exportStaffParticipation(actor(user), from, to);
        String suffix = (from != null && to != null) ? (from + "_" + to) : "all";
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(CrmExcelImport.MIME))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("staff-participation-" + suffix + ".xlsx", StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(bytes);
    }

    @GetMapping("/crm/staff/{id}")
    public StaffDetail staffDetail(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                   @RequestParam(required = false) LocalDate from,
                                   @RequestParam(required = false) LocalDate to) {
        return staff.detail(actor(user), id, from, to);
    }

    @PutMapping("/crm/staff/{id}")
    public Map<String, String> saveStaff(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                         @Valid @RequestBody StaffInput input) {
        staff.saveStaff(actor(user), id, input);
        String target = users.findById(id).map(com.pandora.server.model.User::getName).orElse(id);
        audit(user, "维护员工档案", target, "更新岗位与职责信息");
        return Map.of("id", id);
    }

    @GetMapping("/crm/contracts/expiring")
    public List<Contract> expiring(@AuthenticationPrincipal UserDetails user) {
        return staff.expiring(actor(user));
    }

    @PostMapping("/crm/staff/{id}/contracts")
    public Map<String, String> createContract(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                              @Valid @RequestBody ContractInput input) {
        String saved = staff.saveContract(actor(user), id, null, input);
        String target = users.findById(id).map(com.pandora.server.model.User::getName).orElse(id);
        audit(user, "登记劳动合同", target, input.startsOn() + " 至 " + input.endsOn());
        return Map.of("id", saved);
    }

    @PutMapping("/crm/staff/{id}/contracts/{contract}")
    public Map<String, String> updateContract(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                              @PathVariable String contract, @Valid @RequestBody ContractInput input) {
        String saved = staff.saveContract(actor(user), id, contract, input);
        String target = users.findById(id).map(com.pandora.server.model.User::getName).orElse(id);
        audit(user, "更新劳动合同", target, input.startsOn() + " 至 " + input.endsOn() + (input.active() ? " · 生效" : " · 停用"));
        return Map.of("id", saved);
    }

    @PostMapping("/crm/staff/{id}/contracts/{contract}/renew")
    public Map<String, String> renewContract(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                             @PathVariable String contract, @Valid @RequestBody ContractInput input) {
        String saved = staff.renewContract(actor(user), id, contract, input);
        String target = users.findById(id).map(com.pandora.server.model.User::getName).orElse(id);
        audit(user, "续签劳动合同", target, input.startsOn() + " 至 " + input.endsOn());
        return Map.of("id", saved);
    }

    @DeleteMapping("/crm/staff/{id}/contracts/{contract}")
    public ResponseEntity<Void> deleteContract(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                               @PathVariable String contract) {
        staff.deleteContract(actor(user), id, contract);
        String target = users.findById(id).map(com.pandora.server.model.User::getName).orElse(id);
        audit(user, "删除劳动合同", target, "删除已停用归档合同");
        return ResponseEntity.noContent().build();
    }

    @PutMapping(path = "/crm/contracts/{id}/file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, String> upload(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                      @RequestParam MultipartFile file) throws IOException {
        staff.saveFile(actor(user), id, file);
        audit(user, "上传合同附件", "劳动合同", "上传了 PDF 合同附件");
        return Map.of("id", id);
    }

    @GetMapping("/crm/contracts/{id}/file")
    public ResponseEntity<byte[]> download(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        var attachment = staff.file(actor(user), id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(attachment.fileName(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(attachment.fileData());
    }

    @PostMapping(path = "/crm/contracts/{id}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, String> addContractAttachment(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                                     @RequestParam MultipartFile file) throws IOException {
        String attId = staff.addAttachment(actor(user), id, file);
        audit(user, "上传合同补充附件", "劳动合同", "上传了补充协议 PDF 附件");
        return Map.of("id", attId);
    }

    @GetMapping("/crm/contracts/attachments/{attachmentId}")
    public ResponseEntity<byte[]> downloadAttachment(@AuthenticationPrincipal UserDetails user, @PathVariable String attachmentId) {
        var attachment = staff.attachmentFile(actor(user), attachmentId);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(attachment.fileName(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(attachment.fileData());
    }

    @GetMapping(path = "/crm/store/template", produces = CrmExcelImport.MIME)
    public ResponseEntity<byte[]> storeTemplate(@AuthenticationPrincipal UserDetails user) throws IOException {
        actor(user).requireManagement();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(CrmExcelImport.MIME))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("mall-orders-template.xlsx", StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(excel.template());
    }

    @PostMapping(path = "/crm/store/import-excel", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ImportResult importExcelMultipart(@AuthenticationPrincipal UserDetails user, @RequestParam("file") MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) throw CrmAccessService.invalid("请选择要上传的 .xlsx 或 .csv 文件");
        ImportResult result = excel.importFile(actor(user), file.getBytes(), file.getOriginalFilename(), null);
        audit(user, "Web导入商城表格", "线上商城", "会员 +" + result.membersCreated() + "/更新" + result.membersUpdated()
                + " · 订单 +" + result.ordersCreated() + "/更新" + result.ordersUpdated());
        return result;
    }

    @PostMapping(path = "/crm/store/import-excel", consumes = {
            CrmExcelImport.MIME, CrmExcelImport.CSV_MIME, "application/csv",
            MediaType.TEXT_PLAIN_VALUE, MediaType.APPLICATION_OCTET_STREAM_VALUE
    })
    public ImportResult importExcelRaw(@AuthenticationPrincipal UserDetails user, @RequestBody byte[] file) {
        ImportResult result = excel.importFile(actor(user), file);
        audit(user, "Web导入商城表格", "线上商城", "会员 +" + result.membersCreated() + "/更新" + result.membersUpdated()
                + " · 订单 +" + result.ordersCreated() + "/更新" + result.ordersUpdated());
        return result;
    }

    @GetMapping("/crm/store/sync")
    public SyncStatus storeSyncStatus(@AuthenticationPrincipal UserDetails user) {
        var status = storeSync.status(actor(user));
        return new SyncStatus(status.enabled(), status.endpointConfigured(), status.running(),
                status.recentBatches().stream().map(SyncBatch::from).toList());
    }

    @PostMapping("/crm/store/sync")
    public SyncBatch syncStore(@AuthenticationPrincipal UserDetails user) {
        SyncBatch batch = SyncBatch.from(storeSync.syncNow(actor(user)));
        audit(user, "商城同步", "线上商城", "状态 " + batch.status() + " · 条目 " + batch.itemCount());
        return batch;
    }

    @GetMapping("/crm/store/sync/{batchId}")
    public SyncBatch storeSyncBatch(@AuthenticationPrincipal UserDetails user, @PathVariable String batchId) {
        return SyncBatch.from(storeSync.detail(actor(user), batchId).batch());
    }

    @PostMapping("/crm/store/sync/{batchId}/retry")
    public SyncBatch retryStoreSync(@AuthenticationPrincipal UserDetails user, @PathVariable String batchId) {
        SyncBatch batch = SyncBatch.from(storeSync.retry(actor(user), batchId));
        audit(user, "重试商城同步", "线上商城", "状态 " + batch.status() + " · 条目 " + batch.itemCount());
        return batch;
    }

    public record SyncStatus(boolean enabled, boolean endpointConfigured, boolean running, List<SyncBatch> recentBatches) {}

    public record SyncBatch(String id, String status, String trigger, boolean staged, int pages, int itemCount,
                            int appliedCount, int skippedCount, String error, java.time.OffsetDateTime startedAt,
                            java.time.OffsetDateTime finishedAt) {
        static SyncBatch from(CrmStoreSyncService.SyncBatch batch) {
            return new SyncBatch(batch.id(), batch.status(), batch.trigger(), batch.staged(), batch.pages(),
                    batch.itemCount(), batch.appliedCount(), batch.skippedCount(),
                    "FAILED".equals(batch.status()) ? "同步未完成，请检查商城配置或稍后重试" : null,
                    batch.startedAt(), batch.finishedAt());
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> status(ResponseStatusException error) {
        String reason = error.getReason();
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("error", reason == null ? "请求失败" : reason));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> validation(MethodArgumentNotValidException error) {
        var field = error.getBindingResult().getFieldError();
        return ResponseEntity.badRequest().body(Map.of("error", field == null ? "请检查表单内容" :
                "请检查字段 " + field.getField() + " 的必填项、长度或数值范围"));
    }

    @ExceptionHandler({DuplicateKeyException.class, ConcurrencyFailureException.class})
    public ResponseEntity<Map<String, String>> conflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "数据正在被其他操作更新，请刷新后重试"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, String>> fileSize() {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Map.of("error", "上传文件超过大小限制（合同 PDF ≤ 8 MB，商城导入表格 ≤ 20 MB）"));
    }

    private CrmAccessService.Actor actor(UserDetails user) {
        return access.actor(user.getUsername());
    }
}
