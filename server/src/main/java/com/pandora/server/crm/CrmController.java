package com.pandora.server.crm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.OperationLogService;
import com.pandora.server.service.WriteReceiptService;
import com.pandora.server.storage.FileStorageService;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import org.springframework.beans.factory.annotation.Autowired;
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
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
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
    private final FileStorageService fileStorage;
    private final HrOnboardingService hrOnboarding;
    private final WriteReceiptService receipts;
    private final ObjectMapper json;
    private final Validator validator;

    @Autowired
    public CrmController(CrmAccessService access, CrmOperationsService operations, CrmFinanceService finance,
                         CrmStaffService staff, CrmStoreSyncService storeSync, CrmExportService exportService,
                         CrmExcelImport excel, OperationLogService operationLogService, UserRepository users,
                         WriteReceiptService receipts,
                         @Autowired(required = false) FileStorageService fileStorage,
                         @Autowired(required = false) HrOnboardingService hrOnboarding,
                         @Autowired(required = false) ObjectMapper json,
                         @Autowired(required = false) Validator validator) {
        this.access = access;
        this.operations = operations;
        this.finance = finance;
        this.staff = staff;
        this.storeSync = storeSync;
        this.exportService = exportService;
        this.excel = excel;
        this.operationLogService = operationLogService;
        this.users = users;
        this.fileStorage = fileStorage;
        this.hrOnboarding = hrOnboarding;
        this.receipts = receipts;
        this.json = json;
        this.validator = validator;
    }

    private void audit(UserDetails user, String action, String target, String summary) {
        if (user == null) return;
        try {
            String name = users.findById(user.getUsername()).map(User::getName).orElse(user.getUsername());
            operationLogService.record(user.getUsername(), name, action, target, summary);
        } catch (RuntimeException ignored) { }
    }

    @GetMapping("/crm/access")
    public Access access(@AuthenticationPrincipal UserDetails user) {
        return actor(user).access();
    }

    // ======================== 动态权限管理与一键移交 ========================

    @GetMapping("/crm/permissions/meta")
    public PermissionMeta permissionMeta(@AuthenticationPrincipal UserDetails user) {
        return access.permissionMeta(actor(user));
    }

    @GetMapping("/crm/permissions/{userId}")
    public UserPermissionDetail userPermissions(@AuthenticationPrincipal UserDetails user, @PathVariable String userId) {
        return access.userPermissions(actor(user), userId);
    }

    @PutMapping("/crm/permissions/{userId}")
    public UserPermissionDetail saveUserPermissions(@AuthenticationPrincipal UserDetails user,
                                                    @PathVariable String userId,
                                                    @Valid @RequestBody PermissionAssignmentInput input) {
        UserPermissionDetail saved = access.savePermissions(actor(user), userId, input);
        String target = users.findById(userId).map(User::getName).orElse(userId);
        audit(user, "分配功能权限", target, "授权项 " + saved.grants().size() + " 项");
        return saved;
    }

    @GetMapping("/crm/permissions/customers/{customerId}/grants")
    public List<Employee> customerGrants(@AuthenticationPrincipal UserDetails user, @PathVariable String customerId) {
        return access.customerGrants(actor(user), customerId);
    }

    @PutMapping("/crm/permissions/customers/{customerId}/grants")
    public List<Employee> saveCustomerGrants(@AuthenticationPrincipal UserDetails user,
                                             @PathVariable String customerId,
                                             @Valid @RequestBody CustomerGrantInput input) {
        List<Employee> saved = access.saveCustomerGrants(actor(user), customerId, input.userIds());
        audit(user, "调整客户授权", customerId, "授权人数 " + saved.size() + " 人");
        return saved;
    }

    @PostMapping("/crm/permissions/handover")
    public HandoverResult handover(@AuthenticationPrincipal UserDetails user, @Valid @RequestBody HandoverInput input) {
        throw CrmAccessService.invalid("请在 Web 人事与账号中办理离职交接");
    }

    @GetMapping("/admin/crm/roles/{id}")
    public Set<Job> roles(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        return access.assignments(actor(user), id);
    }

    @PutMapping("/admin/crm/roles/{id}")
    public Set<Job> assign(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                           @Valid @RequestBody JobInput input) {
        Set<Job> saved = access.assign(actor(user), id, input.jobs());
        String target = users.findById(id).map(User::getName).orElse(id);
        audit(user, "分配CRM岗位", target, saved.isEmpty() ? "清空 CRM 权限" : "岗位 " + saved);
        return saved;
    }

    // ======================== 「人事与账号」原子入职建号与停用交接 ========================

    @PostMapping(path = "/hr/onboarding/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String,String>> preview(@AuthenticationPrincipal UserDetails user,
            @RequestPart("contractFile") MultipartFile pdf) throws IOException {
        actor(user).require(Permission.HR_ONBOARDING);
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(ContractReader.preview(staff.validatePdf(pdf).fileData()));
    }

    @PostMapping(path = "/hr/onboarding", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public OnboardingResult onboard(@AuthenticationPrincipal UserDetails user,
                                    @RequestPart("payload") String payloadJson,
                                    @RequestPart(value = "contractFile", required = false) MultipartFile contractFile) throws IOException {
        if (hrOnboarding == null || json == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "入职服务未就绪");
        }
        OnboardingInput input;
        try {
            input = json.readValue(payloadJson, OnboardingInput.class);
        } catch (IOException malformed) {
            throw CrmAccessService.invalid("入职建号表单数据格式无效");
        }
        if (validator != null) {
            var violations = validator.validate(input);
            if (!violations.isEmpty()) {
                var first = violations.iterator().next();
                throw CrmAccessService.invalid("请检查入职字段 " + first.getPropertyPath() + "：" + first.getMessage());
            }
        }
        OnboardingResult result = hrOnboarding.onboard(actor(user), input, contractFile);
        audit(user, "入职建号并登记合同", result.name(),
                result.department() + " · " + result.role() + " · 合同类型 " + input.contractType());
        return result;
    }

    @PutMapping("/hr/users/{id}")
    public Map<String, Object> hrUpdateUser(@AuthenticationPrincipal UserDetails user,
                                            @PathVariable String id,
                                            @RequestBody Map<String, Object> body) {
        if (hrOnboarding == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "人事服务未就绪");
        }
        User updated = hrOnboarding.updateMember(
                actor(user), id,
                (String) body.get("name"),
                (String) body.get("phone"),
                (String) body.get("gender"),
                (String) body.get("idNumber"),
                (String) body.get("department"),
                (String) body.get("role"),
                Boolean.TRUE.equals(body.get("enabled")),
                (String) body.get("directReviewerId")
        );
        audit(user, "编辑成员", updated.getName(),
                updated.getDepartment() + " · " + updated.getRole() + (updated.isEnabled() ? " · 启用" : " · 停用"));
        return Map.of(
                "id", updated.getId(),
                "name", updated.getName(),
                "department", updated.getDepartment(),
                "role", updated.getRole().name(),
                "enabled", updated.isEnabled()
        );
    }

    @GetMapping("/hr/users/{id}/offboard")
    public Map<String,Integer> checklist(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        return hrOnboarding.checklist(actor(user),id);
    }

    @PostMapping("/hr/users/{id}/offboard")
    public HandoverResult offboard(@AuthenticationPrincipal UserDetails user,
                                   @PathVariable String id,
                                   @RequestBody(required = false) OffboardInput input) {
        if (hrOnboarding == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "人事服务未就绪");
        }
        HandoverResult result = hrOnboarding.offboard(actor(user), id, input);
        String target = users.findById(id).map(User::getName).orElse(id);
        String summary = "已停用账号并收回权限"
                + (result.transferredPermissions() > 0 || result.transferredCustomers() > 0
                    ? "（移交权限 " + result.transferredPermissions() + " 项、客户 " + result.transferredCustomers() + " 个）" : "")
                + (result.cascadedRevocations() > 0 ? " · 级联回收 " + result.cascadedRevocations() + " 项" : "");
        if (input != null && input.departedOn()!=null) summary += " · 离职日 " + input.departedOn();
        if (input != null && input.successorUserId()!=null) summary += " · 接任人 " + users.findById(input.successorUserId()).map(User::getName).orElse("");
        audit(user, input != null && input.temporary() ? "临时停用成员" : "停用成员并处理交接", target, summary);
        return result;
    }

    // ======================== 客户档案 / 事项登记 / 商城订单 / 概览（Web 脱敏） ========================

    @GetMapping({"/crm/summary/customers", "/crm/customers", "/admin/crm/customers"})
    public Object customers(@AuthenticationPrincipal UserDetails user,
                            @RequestParam(required = false) Integer page,
                            @RequestParam(required = false) Integer size,
                            @RequestParam(required = false) String keyword,
                            @RequestParam(required = false) CustomerType type,
                            @RequestParam(required = false) String department) {
        if (page != null) {
            return operations.customerSummariesPage(actor(user), page, size == null ? 50 : size, keyword, type, department);
        }
        return operations.customerSummaries(actor(user));
    }

    @GetMapping("/crm/summary/service-items")
    public PageResult<BusinessSummary> serviceItems(@AuthenticationPrincipal UserDetails user,
                                                    @RequestParam(defaultValue = "1") Integer page,
                                                    @RequestParam(defaultValue = "20") Integer size,
                                                    @RequestParam(required = false) String keyword,
                                                    @RequestParam(required = false) BusinessKind kind,
                                                    @RequestParam(required = false) BusinessStatus status,
                                                    @RequestParam(required = false) LocalDate from,
                                                    @RequestParam(required = false) LocalDate to,
                                                    @RequestParam(required = false) String department) {
        return operations.serviceItemSummariesPage(actor(user), page, size, keyword, kind, status, from, to, department);
    }

    @GetMapping("/crm/overview/service-items")
    public List<BusinessOverviewItem> serviceItemOverview(@AuthenticationPrincipal UserDetails user) {
        return operations.serviceItemOverview(actor(user));
    }

    @GetMapping("/crm/summary/mall-orders")
    public PageResult<BusinessSummary> mallOrders(@AuthenticationPrincipal UserDetails user,
                                                  @RequestParam(defaultValue = "1") Integer page,
                                                  @RequestParam(defaultValue = "20") Integer size,
                                                  @RequestParam(required = false) String keyword,
                                                  @RequestParam(required = false) BusinessStatus status,
                                                  @RequestParam(required = false) LocalDate from,
                                                  @RequestParam(required = false) LocalDate to) {
        return operations.mallOrderSummariesPage(actor(user), page, size, keyword, status, from, to);
    }

    @GetMapping("/crm/overview/member-metrics")
    public MemberMetricsOverview memberMetricsOverview(@AuthenticationPrincipal UserDetails user,
                                                       @RequestParam(defaultValue = "1") Integer page,
                                                       @RequestParam(defaultValue = "20") Integer size,
                                                       @RequestParam(required = false) String keyword,
                                                       @RequestParam(required = false) String department) {
        return operations.memberMetricsOverview(actor(user), page, size, keyword, department);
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

    // ======================== 财务营收 ========================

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
                                 @RequestParam(required = false) RevenueStatus status,
                                 @RequestParam(required = false) RevenueSourceType sourceType) {
        return finance.report(actor(user), from, to, page, size, keyword, kind, status, sourceType);
    }

    @GetMapping(path = "/crm/revenue/export", produces = CrmExcelImport.MIME)
    public ResponseEntity<byte[]> exportRevenue(@AuthenticationPrincipal UserDetails user, @RequestParam LocalDate from,
                                                @RequestParam LocalDate to) throws IOException {
        byte[] bytes = exportService.exportRevenue(actor(user), from, to);
        audit(user, "导出营收台账", "营收台账", "区间 " + from + " 至 " + to);
        String filename = "revenue-" + from + "_" + to + ".xlsx";
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(CrmExcelImport.MIME))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(filename, StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(bytes);
    }

    @PostMapping("/crm/revenue")
    public Map<String, String> createRevenue(@AuthenticationPrincipal UserDetails user, @Valid @RequestBody RevenueInput input,
                                              @RequestHeader(value = "X-Pandora-Write-Key", required = false) String key) {
        var actor = actor(user);
        actor.require(Permission.FINANCE_MANAGE);
        String reference = CrmFinanceService.validateReferenceNo(input.referenceNo());
        Map<String, Object> body = json.convertValue(input, new TypeReference<>() {});
        body.put("referenceNo", reference);
        body.put("amount", input.amount().stripTrailingZeros().toPlainString());

        boolean hasWriteKey = key != null && !key.isBlank();
        String operation = (hasWriteKey || reference.isEmpty()) ? "crm-revenue" : "crm-revenue-reference";
        String receiptKey = hasWriteKey ? key : (reference.isEmpty() ? null : WriteReceiptService.hash(json.valueToTree(body).toString()).substring(0, 32));
        var result = receipts.execute(actor.id(), operation, receiptKey, body,
                () -> Map.of("id", finance.save(actor, null, input), "created", true));
        String id = (String) result.get("id");
        if (Boolean.TRUE.equals(result.get("created"))) {
            String target = input.businessId() != null && !input.businessId().isBlank()
                    ? itemNumber(input.businessId())
                    : (input.sourceType() == RevenueSourceType.MEMBERSHIP_FEE ? "客户会员费" : "其他经营收入");
            audit(user, "登记营收记录", input.originalRevenueId() == null ? target : input.originalRevenueId(), "状态 " + input.status() + " · 日期 " + input.entryDate());
        }
        return Map.of("id", id);
    }

    @PostMapping("/crm/revenue/{id}/confirm-refund")
    public ResponseEntity<Void> confirmRefund(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                               @Valid @RequestBody RefundConfirmation input) {
        finance.confirmRefund(actor(user), id, input);
        audit(user, "核对商城部分退款", id, "确认累计退款 " + input.amount());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/crm/revenue/{id}")
    public Map<String, String> updateRevenue(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                             @Valid @RequestBody RevenueInput input) {
        String saved = finance.save(actor(user), id, input);
        String target = input.businessId() != null && !input.businessId().isBlank()
                ? itemNumber(input.businessId())
                : (input.sourceType() == RevenueSourceType.MEMBERSHIP_FEE ? "客户会员费" : "其他经营收入");
        audit(user, "更新营收记录", target, "状态 " + input.status() + " · 日期 " + input.entryDate());
        return Map.of("id", saved);
    }

    @DeleteMapping("/crm/revenue/{id}")
    public ResponseEntity<Void> deleteRevenue(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        finance.deleteRevenue(actor(user), id);
        audit(user, "删除营收记录", "营收台账", "删除了手工营收记录");
        return ResponseEntity.noContent().build();
    }

    // ======================== 人事与合同 ========================

    @GetMapping("/crm/staff")
    public List<StaffOverview> staff(@AuthenticationPrincipal UserDetails user) {
        return staff.staff(actor(user));
    }

    @GetMapping(path = "/crm/staff/participation/export", produces = CrmExcelImport.MIME)
    public ResponseEntity<byte[]> exportStaffParticipation(@AuthenticationPrincipal UserDetails user,
                                                           @RequestParam(required = false) LocalDate from,
                                                           @RequestParam(required = false) LocalDate to) throws IOException {
        byte[] bytes = exportService.exportStaffParticipation(actor(user), from, to);
        audit(user, "导出员工参与统计", "人事与账号", (from != null && to != null) ? ("区间 " + from + " 至 " + to) : "全部时段");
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
        String target = users.findById(id).map(User::getName).orElse(id);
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
        String target = users.findById(id).map(User::getName).orElse(id);
        String endLabel = Boolean.TRUE.equals(input.indefinite()) ? "长期有效" : String.valueOf(input.endsOn());
        audit(user, "登记劳动合同", target, input.startsOn() + " 至 " + endLabel);
        return Map.of("id", saved);
    }

    @PutMapping("/crm/staff/{id}/contracts/{contract}")
    public Map<String, String> updateContract(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                              @PathVariable String contract, @Valid @RequestBody ContractInput input) {
        String saved = staff.saveContract(actor(user), id, contract, input);
        String target = users.findById(id).map(User::getName).orElse(id);
        String endLabel = Boolean.TRUE.equals(input.indefinite()) ? "长期有效" : String.valueOf(input.endsOn());
        audit(user, "更新劳动合同", target, input.startsOn() + " 至 " + endLabel + (input.active() ? " · 生效" : " · 停用"));
        return Map.of("id", saved);
    }

    @PostMapping(path="/crm/staff/{id}/contracts/{contract}/renew", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String,String> signedRenewal(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
            @PathVariable String contract, @Valid @RequestPart("payload") ContractInput input,
            @RequestPart(value="file",required=false) MultipartFile file) throws IOException {
        String saved = staff.renewContract(actor(user),id,contract,input,file);
        audit(user,"续签劳动合同",users.findById(id).map(User::getName).orElse(id),input.active() ? "已签署" : "草稿");
        return Map.of("id",saved);
    }

    @PostMapping(path="/crm/staff/{id}/contracts/{contract}/renew", consumes=MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> renewContract(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                             @PathVariable String contract, @Valid @RequestBody ContractInput input) throws IOException {
        String saved = staff.renewContract(actor(user), id, contract, input, null);
        String target = users.findById(id).map(User::getName).orElse(id);
        String endLabel = Boolean.TRUE.equals(input.indefinite()) ? "长期有效" : String.valueOf(input.endsOn());
        audit(user, "续签劳动合同", target, input.startsOn() + " 至 " + endLabel);
        return Map.of("id", saved);
    }

    @DeleteMapping("/crm/staff/{id}/contracts/{contract}")
    public ResponseEntity<Void> deleteContract(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                               @PathVariable String contract) {
        staff.deleteContract(actor(user), id, contract);
        String target = users.findById(id).map(User::getName).orElse(id);
        audit(user, "删除劳动合同", target, "删除已停用归档合同");
        return ResponseEntity.noContent().build();
    }

    @PutMapping(path = "/crm/contracts/{id}/file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, String> upload(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                      @RequestParam MultipartFile file) throws IOException {
        staff.saveFile(actor(user), id, file);
        audit(user, "上传合同附件", "合同协议", "上传了 PDF 合同附件");
        return Map.of("id", id);
    }

    @GetMapping("/crm/contracts/{id}/file")
    public ResponseEntity<StreamingResponseBody> download(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        var stream = staff.fileStream(actor(user), id);
        audit(user, "下载合同附件", "合同协议", "合同 " + id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(stream.fileName(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(out -> {
                    try (InputStream in = stream.open(fileStorage)) {
                        in.transferTo(out);
                    }
                });
    }

    @PostMapping(path = "/crm/contracts/{id}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, String> addContractAttachment(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                                     @RequestParam MultipartFile file) throws IOException {
        String attId = staff.addAttachment(actor(user), id, file);
        audit(user, "上传合同补充附件", "合同协议", "上传了补充协议 PDF 附件");
        return Map.of("id", attId);
    }

    @GetMapping("/crm/contracts/attachments/{attachmentId}")
    public ResponseEntity<StreamingResponseBody> downloadAttachment(@AuthenticationPrincipal UserDetails user, @PathVariable String attachmentId) {
        var stream = staff.attachmentStream(actor(user), attachmentId);
        audit(user, "下载合同补充附件", "合同协议", "补充附件 " + attachmentId);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(stream.fileName(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(out -> {
                    try (InputStream in = stream.open(fileStorage)) {
                        in.transferTo(out);
                    }
                });
    }

    // ======================== 商城导入与同步 ========================

    @GetMapping(path = "/crm/store/template", produces = CrmExcelImport.MIME)
    public ResponseEntity<byte[]> storeTemplate(@AuthenticationPrincipal UserDetails user) throws IOException {
        actor(user).require(Permission.MALL_IMPORT);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(CrmExcelImport.MIME))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("mall-orders-template.xlsx", StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(excel.template());
    }

    @PostMapping(path = "/crm/store/import-excel", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ImportResult importExcelMultipart(@AuthenticationPrincipal UserDetails user,
                                             @RequestParam(value = "file", required = false) MultipartFile file) throws IOException {
        var a = actor(user);
        a.require(Permission.MALL_IMPORT);
        if (file == null || file.isEmpty()) throw CrmAccessService.invalid("请选择要上传的 .xlsx 或 .csv 文件");
        ImportResult result = excel.importFile(a, file.getBytes(), file.getOriginalFilename(), null);
        audit(user, "Web导入商城表格", "线上商城", "会员 +" + result.membersCreated() + "/更新" + result.membersUpdated()
                + " · 订单 +" + result.ordersCreated() + "/更新" + result.ordersUpdated());
        return result;
    }

    @PostMapping(path = "/crm/store/import-excel")
    public ImportResult importExcelRaw(@AuthenticationPrincipal UserDetails user,
                                       @RequestBody(required = false) byte[] file) {
        var a = actor(user);
        a.require(Permission.MALL_IMPORT);
        if (file == null || file.length == 0) throw CrmAccessService.invalid("请选择要上传的 .xlsx 或 .csv 文件");
        ImportResult result = excel.importFile(a, file);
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
