package com.pandora.server.crm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.OperationLogService;
import com.pandora.server.service.WriteReceiptService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static com.pandora.server.crm.CrmData.*;

@RestController
@RequestMapping("/api/app/crm")
public class CrmAppController {
    private final CrmAccessService access;
    private final CrmOperationsService operations;
    private final WriteReceiptService receipts;
    private final ObjectMapper json;
    private final CrmAppSessions sessions;
    private final CrmExcelImport excel;
    private final CrmExportService exportService;
    private final OperationLogService operationLogService;
    private final UserRepository users;

    public CrmAppController(CrmAccessService access, CrmOperationsService operations, WriteReceiptService receipts,
                            ObjectMapper json, CrmAppSessions sessions, CrmExcelImport excel,
                            CrmExportService exportService, OperationLogService operationLogService, UserRepository users) {
        this.access = access;
        this.operations = operations;
        this.receipts = receipts;
        this.json = json;
        this.sessions = sessions;
        this.excel = excel;
        this.exportService = exportService;
        this.operationLogService = operationLogService;
        this.users = users;
    }

    private void audit(UserDetails user, String action, String target, String summary) {
        if (user == null) return;
        try {
            String name = users.findById(user.getUsername()).map(User::getName).orElse(user.getUsername());
            operationLogService.record(user.getUsername(), name, action, target, summary);
        } catch (RuntimeException ignored) { }
    }

    private void requireAnyAppCrmAccess(CrmAccessService.Actor a) {
        if (!a.canManagePermissions()
                && !a.hasPermission(Permission.CUSTOMER_MANAGE)
                && !a.hasPermission(Permission.SERVICE_ITEM_MANAGE)
                && !a.hasPermission(Permission.MALL_ORDER_VIEW)
                && !a.hasPermission(Permission.MALL_IMPORT)) {
            throw CrmAccessService.forbidden();
        }
    }

    @PostMapping("/session/challenge")
    public ResponseEntity<Map<String, String>> challenge(@AuthenticationPrincipal UserDetails user,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String token) {
        requireAnyAppCrmAccess(actor(user));
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(Map.of("challenge", sessions.challenge(token)));
    }

    @PostMapping("/session/enroll")
    public ResponseEntity<Map<String, String>> enroll(@AuthenticationPrincipal UserDetails user,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String token, HttpServletRequest request) throws IOException {
        requireAnyAppCrmAccess(actor(user));
        byte[] body = request.getInputStream().readNBytes(64 * 1024 + 1);
        if (body.length > 64 * 1024) throw CrmAccessService.invalid("设备授权资料过大");
        CrmAppSessions.Enrollment enrollment;
        try {
            enrollment = json.readValue(body, CrmAppSessions.Enrollment.class);
        } catch (IOException malformed) {
            throw CrmAccessService.invalid("设备授权资料格式错误");
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(Map.of("session", sessions.enroll(token, enrollment)));
    }

    @PostMapping("/session/revoke")
    public ResponseEntity<Void> revoke(@RequestHeader(HttpHeaders.AUTHORIZATION) String token) {
        sessions.revoke(token);
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }

    @GetMapping(path = "/store/template", produces = CrmExcelImport.MIME)
    public ResponseEntity<byte[]> template(@AuthenticationPrincipal UserDetails user) throws IOException {
        actor(user).require(Permission.MALL_IMPORT);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=mall-orders-template.xlsx")
                .body(excel.template());
    }

    @PostMapping(path = "/store/import", consumes = {
            CrmExcelImport.MIME, CrmExcelImport.CSV_MIME, "application/csv",
            org.springframework.http.MediaType.TEXT_PLAIN_VALUE,
            org.springframework.http.MediaType.APPLICATION_OCTET_STREAM_VALUE
    })
    public ImportResult importExcel(@AuthenticationPrincipal UserDetails user, @RequestBody byte[] file) {
        ImportResult result = excel.importFile(actor(user), file);
        audit(user, "导入商城表格", "商城订单", "会员 +" + result.membersCreated() + "/更新" + result.membersUpdated()
                + " · 订单 +" + result.ordersCreated() + "/更新" + result.ordersUpdated());
        return result;
    }

    // ======================== 客户档案 ========================

    @GetMapping("/customers")
    public List<Customer> customers(@AuthenticationPrincipal UserDetails user) {
        return operations.customers(actor(user));
    }

    @PostMapping("/customers/query")
    public PageResult<Customer> customersQuery(@AuthenticationPrincipal UserDetails user,
                                               @RequestBody(required = false) CustomerQueryInput query) {
        return operations.customersPage(actor(user), query);
    }

    private String requireWriteKey(String key) {
        if (key == null || !key.matches("[a-f0-9]{32}")) throw CrmAccessService.invalid("提交标识格式不正确");
        return key;
    }

    private Map<String, Object> toMap(Object input) {
        return json.convertValue(input, new com.fasterxml.jackson.core.type.TypeReference<>() {});
    }

    @PostMapping("/customers")
    public Map<String, Object> createCustomer(@AuthenticationPrincipal UserDetails user, @Valid @RequestBody CustomerInput input,
                                              @RequestHeader("X-Pandora-Write-Key") String key) {
        requireWriteKey(key);
        var actor = actor(user);
        actor.require(Permission.CUSTOMER_MANAGE);
        return receipts.execute(actor.id(), "crm-customer", key, toMap(input), () -> {
            String savedId = operations.saveCustomer(actor, null, input).id();
            audit(user, "新建客户档案", "客户档案", "客户类型 " + input.type());
            return Map.of("id", savedId);
        });
    }

    @PutMapping("/customers/{id}")
    public Customer updateCustomer(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                   @Valid @RequestBody CustomerInput input) {
        Customer saved = operations.saveCustomer(actor(user), id, input);
        audit(user, "编辑客户档案", "客户档案", "客户类型 " + input.type());
        return saved;
    }

    @GetMapping("/customers/{id}")
    public CustomerDetail customer(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        return operations.customerDetail(actor(user), id);
    }

    @GetMapping("/customer-owners")
    public List<Employee> owners(@AuthenticationPrincipal UserDetails user) {
        return operations.customerOwners(actor(user));
    }

    @GetMapping("/employees")
    public List<Employee> employees(@AuthenticationPrincipal UserDetails user) {
        return operations.employees(actor(user));
    }

    @PostMapping("/customers/{customer}/memberships")
    public Map<String, Object> createMembership(@AuthenticationPrincipal UserDetails user, @PathVariable String customer,
                                                @Valid @RequestBody MembershipInput input,
                                                @RequestHeader("X-Pandora-Write-Key") String key) {
        requireWriteKey(key);
        var actor = actor(user);
        actor.require(Permission.CUSTOMER_MANAGE);
        return receipts.execute(actor.id(), "crm-membership:" + customer, key, toMap(input), () -> {
            String saved = operations.saveMembership(actor, customer, null, input);
            audit(user, "新增会员资格", "会员权益", "类型 " + input.kind() + (input.active() ? " · 生效" : " · 停用"));
            return Map.of("id", saved);
        });
    }

    @PutMapping("/customers/{customer}/memberships/{id}")
    public Map<String, String> updateMembership(@AuthenticationPrincipal UserDetails user, @PathVariable String customer,
                                                @PathVariable String id, @Valid @RequestBody MembershipInput input) {
        String saved = operations.saveMembership(actor(user), customer, id, input);
        audit(user, "更新会员资格", "会员权益", "类型 " + input.kind() + (input.active() ? " · 生效" : " · 停用"));
        return Map.of("id", saved);
    }

    @PostMapping("/customers/{customer}/memberships/{id}/entitlements")
    public Map<String, Object> entitlement(@AuthenticationPrincipal UserDetails user, @PathVariable String customer,
                                           @PathVariable String id, @Valid @RequestBody EntitlementInput input,
                                           @RequestHeader("X-Pandora-Write-Key") String key) {
        requireWriteKey(key);
        var actor = actor(user);
        actor.require(Permission.CUSTOMER_MANAGE);
        return receipts.execute(actor.id(), "crm-entitlement:" + customer + ":" + id, key, toMap(input), () -> {
            String saved = operations.addEntitlement(actor, customer, id, input);
            audit(user, "新增会员权益", "会员权益", "配额 " + input.quantity());
            return Map.of("id", saved);
        });
    }

    @PostMapping("/customers/{customer}/entitlements/{id}/usage")
    public Map<String, Object> usage(@AuthenticationPrincipal UserDetails user, @PathVariable String customer,
                                     @PathVariable String id, @Valid @RequestBody UsageInput input,
                                     @RequestHeader("X-Pandora-Write-Key") String key) {
        requireWriteKey(key);
        var actor = actor(user);
        actor.require(Permission.CUSTOMER_MANAGE);
        return receipts.execute(actor.id(), "crm-usage:" + customer + ":" + id, key, toMap(input), () -> {
            String saved = operations.addUsage(actor, customer, id, input);
            audit(user, "核销会员权益", "会员权益", "核销次数 " + input.quantity() + " · 日期 " + input.usedOn());
            return Map.of("id", saved);
        });
    }

    // ======================== 事项登记 (Service Items) ========================

    @GetMapping("/overview/service-items")
    public List<BusinessOverviewItem> serviceItemsOverview(@AuthenticationPrincipal UserDetails user) {
        return operations.serviceItemOverview(actor(user));
    }

    @GetMapping("/service-items")
    public List<Business> serviceItems(@AuthenticationPrincipal UserDetails user) {
        return operations.serviceItems(actor(user));
    }

    @PostMapping("/service-items/query")
    public PageResult<Business> serviceItemsQuery(@AuthenticationPrincipal UserDetails user,
                                                  @RequestBody(required = false) BusinessQueryInput query) {
        return operations.serviceItemsPage(actor(user), query);
    }

    @GetMapping("/service-items/{id}")
    public BusinessDetail serviceItemDetail(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        return operations.serviceItemDetail(actor(user), id);
    }

    @PostMapping("/service-items")
    public Map<String, Object> createServiceItem(@AuthenticationPrincipal UserDetails user,
                                                 @Valid @RequestBody BusinessInput input,
                                                 @RequestHeader("X-Pandora-Write-Key") String key) {
        requireWriteKey(key);
        var actor = actor(user);
        actor.require(Permission.SERVICE_ITEM_MANAGE);
        return receipts.execute(actor.id(), "crm-service-item", key, toMap(input), () -> {
            String saved = operations.saveServiceItem(actor, null, input);
            audit(user, "登记服务事项", itemNumber(saved), "分类 " + input.kind() + " · 状态 " + input.status());
            return Map.of("id", saved);
        });
    }

    @PutMapping("/service-items/{id}")
    public Map<String, String> updateServiceItem(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                                 @Valid @RequestBody BusinessInput input) {
        String saved = operations.saveServiceItem(actor(user), id, input);
        audit(user, "更新服务事项", itemNumber(saved), "分类 " + input.kind() + " · 状态 " + input.status());
        return Map.of("id", saved);
    }

    @DeleteMapping("/service-items/{id}")
    public ResponseEntity<Void> deleteServiceItem(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        operations.deleteBusiness(actor(user), id);
        audit(user, "删除服务事项", itemNumber(id), "删除未结算服务事项");
        return ResponseEntity.noContent().build();
    }

    // ======================== 商城订单 (Mall Orders) ========================

    @PostMapping("/mall-orders/query")
    public PageResult<Business> mallOrdersQuery(@AuthenticationPrincipal UserDetails user,
                                                @RequestBody(required = false) MallOrderQueryInput query) {
        return operations.mallOrdersPage(actor(user), query);
    }

    @GetMapping("/mall-orders/{id}")
    public BusinessDetail mallOrderDetail(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        return operations.mallOrderDetail(actor(user), id);
    }

    // ======================== 手机端快捷权限移交与调权 ========================

    @GetMapping("/permissions/meta")
    public PermissionMeta appPermissionMeta(@AuthenticationPrincipal UserDetails user) {
        return access.permissionMeta(actor(user));
    }

    @GetMapping("/permissions/{userId}")
    public UserPermissionDetail appUserPermissions(@AuthenticationPrincipal UserDetails user, @PathVariable String userId) {
        return access.userPermissions(actor(user), userId);
    }

    @PutMapping("/permissions/{userId}")
    public UserPermissionDetail appSaveUserPermissions(@AuthenticationPrincipal UserDetails user,
                                                       @PathVariable String userId,
                                                       @Valid @RequestBody PermissionAssignmentInput input) {
        UserPermissionDetail saved = access.savePermissions(actor(user), userId, input);
        String target = users.findById(userId).map(User::getName).orElse(userId);
        audit(user, "分配功能权限", target, "App 快捷授权 · " + saved.grants().size() + " 项");
        return saved;
    }

    @GetMapping("/permissions/customers/{customerId}/grants")
    public List<Employee> appCustomerGrants(@AuthenticationPrincipal UserDetails user, @PathVariable String customerId) {
        return access.customerGrants(actor(user), customerId);
    }

    @PutMapping("/permissions/customers/{customerId}/grants")
    public List<Employee> appSaveCustomerGrants(@AuthenticationPrincipal UserDetails user,
                                                @PathVariable String customerId,
                                                @Valid @RequestBody CustomerGrantInput input) {
        List<Employee> saved = access.saveCustomerGrants(actor(user), customerId, input.userIds());
        audit(user, "调整客户授权", customerId, "App 快捷调整 · " + saved.size() + " 人");
        return saved;
    }

    @PostMapping("/permissions/handover")
    public HandoverResult appHandover(@AuthenticationPrincipal UserDetails user, @Valid @RequestBody HandoverInput input) {
        HandoverResult result = access.handover(actor(user), input);
        String fromName = users.findById(input.fromUserId()).map(User::getName).orElse(input.fromUserId());
        String toName = users.findById(input.toUserId()).map(User::getName).orElse(input.toUserId());
        audit(user, "权限移交", fromName + " → " + toName,
                "App 一键移交：权限 " + result.transferredPermissions() + " 项 · 客户授权 " + result.transferredCustomers() + " 个"
                        + (result.cascadedRevocations() > 0 ? " · 级联回收 " + result.cascadedRevocations() + " 项" : ""));
        return result;
    }

    // ======================== 兼容旧版 /business 路由 ========================

    @GetMapping("/business")
    public List<Business> business(@AuthenticationPrincipal UserDetails user) {
        return operations.business(actor(user));
    }

    @PostMapping("/business/query")
    public PageResult<Business> businessQuery(@AuthenticationPrincipal UserDetails user,
                                              @RequestBody(required = false) BusinessQueryInput query) {
        return operations.businessPage(actor(user), query);
    }

    @GetMapping("/business/{id}")
    public BusinessDetail businessDetail(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        return operations.businessDetail(actor(user), id);
    }

    @PostMapping("/business")
    public Map<String, Object> createBusiness(@AuthenticationPrincipal UserDetails user, @Valid @RequestBody BusinessInput input,
                                              @RequestHeader("X-Pandora-Write-Key") String key) {
        requireWriteKey(key);
        var actor = actor(user);
        actor.require(Permission.SERVICE_ITEM_MANAGE);
        return receipts.execute(actor.id(), "crm-business", key, toMap(input), () -> {
            String saved = operations.saveBusiness(actor, null, input);
            audit(user, "登记服务事项", itemNumber(saved), "分类 " + input.kind() + " · 状态 " + input.status());
            return Map.of("id", saved);
        });
    }

    @PutMapping("/business/{id}")
    public Map<String, String> updateBusiness(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                              @Valid @RequestBody BusinessInput input) {
        String saved = operations.saveBusiness(actor(user), id, input);
        audit(user, "更新服务事项", itemNumber(saved), "分类 " + input.kind() + " · 状态 " + input.status());
        return Map.of("id", saved);
    }

    @PutMapping("/business/{id}/staff")
    public Map<String, String> assignBusinessStaff(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                                   @Valid @RequestBody BusinessStaffInput input) {
        String saved = operations.assignBusinessStaff(actor(user), id, input);
        audit(user, "调整事项参与人", itemNumber(saved), "参与员工 " + input.participants().size() + " 人");
        return Map.of("id", saved);
    }

    @GetMapping("/overview/business")
    public List<BusinessOverviewItem> businessOverview(@AuthenticationPrincipal UserDetails user) {
        return operations.businessOverview(actor(user));
    }

    @GetMapping("/membership-templates")
    public List<MembershipTemplate> membershipTemplates(@AuthenticationPrincipal UserDetails user) {
        actor(user).require(Permission.CUSTOMER_MANAGE);
        return operations.membershipTemplates();
    }

    @PostMapping("/customers/check-duplicate")
    public DuplicateCheckResult checkDuplicate(@AuthenticationPrincipal UserDetails user,
                                               @RequestBody DuplicateCheckInput input) {
        return operations.checkDuplicate(actor(user), input);
    }

    @PostMapping("/customers/{id}/merge")
    public Customer mergeCustomer(@AuthenticationPrincipal UserDetails user, @PathVariable String id,
                                  @Valid @RequestBody MergeCustomerInput input) {
        Customer merged = operations.mergeCustomer(actor(user), id, input.sourceCustomerId());
        audit(user, "合并客户档案", "客户档案", "已合并重复客户档案");
        return merged;
    }

    @PutMapping("/customers/{customer}/usage/{usageId}")
    public ResponseEntity<Void> updateUsage(@AuthenticationPrincipal UserDetails user, @PathVariable String customer,
                                            @PathVariable String usageId, @Valid @RequestBody UsageUpdateInput input) {
        operations.updateUsage(actor(user), customer, usageId, input);
        if (Boolean.TRUE.equals(input.voided())) {
            audit(user, "撤销权益核销", "会员权益", "冲正撤销核销记录并返还额度");
        } else {
            audit(user, "更新核销状态", "会员权益", "状态 " + input.serviceStatus());
        }
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/business/{id}")
    public ResponseEntity<Void> deleteBusiness(@AuthenticationPrincipal UserDetails user, @PathVariable String id) {
        operations.deleteBusiness(actor(user), id);
        audit(user, "删除服务事项", itemNumber(id), "删除未结算服务事项");
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/participation/me")
    public List<AppParticipation> appParticipation(@AuthenticationPrincipal UserDetails user) {
        return operations.appParticipation(actor(user), null, null);
    }

    @PostMapping("/participation/me")
    public List<AppParticipation> appParticipationFiltered(@AuthenticationPrincipal UserDetails user,
                                                           @RequestBody(required = false) DateRangeInput range) {
        return operations.appParticipation(actor(user), range == null ? null : range.from(),
                range == null ? null : range.to());
    }

    @GetMapping(path = "/export", produces = CrmExcelImport.MIME)
    public ResponseEntity<byte[]> exportLedger(@AuthenticationPrincipal UserDetails user) throws IOException {
        var actor = actor(user);
        byte[] bytes = exportService.exportAppCustomersAndBusiness(actor);
        audit(user, "导出CRM台账", "客户管理", (actor.managementWrite() ? "明文" : "脱敏") + "导出 Excel");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=crm-ledger.xlsx")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(bytes);
    }

    private boolean isListQuery(HttpServletRequest request) {
        return switch (request.getRequestURI().substring(request.getContextPath().length())) {
            case "/api/app/crm/customers/query", "/api/app/crm/service-items/query", "/api/app/crm/mall-orders/query" -> true;
            default -> false;
        };
    }

    private ResponseEntity<Map<String, String>> invalidFilter() {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_FILTER",
                "error", "筛选条件无效，请检查选项和日期范围或重置筛选。"));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> unreadable(HttpMessageNotReadableException error, HttpServletRequest request) {
        if (isListQuery(request)) return invalidFilter();
        throw error;
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> status(ResponseStatusException error, HttpServletRequest request) {
        if (isListQuery(request) && error.getStatusCode().value() == 400) return invalidFilter();
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("error", error.getReason()));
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

    private CrmAccessService.Actor actor(UserDetails user) {
        return access.actor(user.getUsername());
    }
}
