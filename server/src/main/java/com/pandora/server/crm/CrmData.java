package com.pandora.server.crm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class CrmData {
    private CrmData() {}

    public enum Job { OPERATIONS, FINANCE, HR }
    public enum Permission {
        CUSTOMER_MANAGE,
        CONFIDENTIAL_CUSTOMER_VIEW,
        SERVICE_ITEM_MANAGE,
        MALL_ORDER_VIEW,
        MALL_IMPORT,
        REBATE_AMOUNT_VIEW,
        FINANCE_VIEW,
        FINANCE_MANAGE,
        HR_ONBOARDING,
        LOTTERY_METRICS_VIEW
    }
    public enum DataScope { ALL, DEPARTMENT, ASSIGNED }
    public enum GrantSource { GLOBAL, DEPT_DELEGATED }
    public enum ContractType { LABOR, SERVICE, INTERNSHIP, PARTNER, SHAREHOLDER }
    public enum RevenueSourceType { MALL_ORDER, SERVICE_ITEM, MEMBERSHIP_FEE, OTHER }

    public enum CustomerType { PERSON, COMPANY }
    public enum CustomerTier { NORMAL, VIP, CONFIDENTIAL }
    public enum MembershipKind { MALL, TICKET_ANNUAL, SERVICE }
    public enum BusinessKind { MALL_ORDER, TICKETING, PRIVATE_BANQUET, BUSINESS_VISIT, SALON, MEMBER_SERVICE, OTHER }
    public enum BusinessStatus { PLANNED, IN_PROGRESS, COMPLETED, CANCELLED }
    public enum UsageServiceStatus { SCHEDULED, IN_PROGRESS, COMPLETED, CANCELLED }
    public enum RevenueStatus { PENDING, RECEIVED, REFUNDED, REVIEW, PARTIAL }

    public record PageResult<T>(List<T> items, long total, int page, int size, int totalPages) {}

    public record CustomerQueryInput(Integer page, Integer size, String keyword,
                                     @JsonDeserialize(using = OptionalListFilter.class) CustomerType customerType,
                                     @JsonDeserialize(using = OptionalListFilter.class) CustomerTier customerTier,
                                     Boolean expiringOnly, String department) {
        public CustomerQueryInput(Integer page, Integer size, String keyword,
                                  CustomerType customerType, CustomerTier customerTier, Boolean expiringOnly) {
            this(page, size, keyword, customerType, customerTier, expiringOnly, null);
        }
    }

    public record BusinessQueryInput(Integer page, Integer size, String keyword,
                                     @JsonDeserialize(using = OptionalListFilter.class) BusinessKind businessKind,
                                     @JsonDeserialize(using = OptionalListFilter.class) BusinessStatus businessStatus,
                                     @JsonDeserialize(using = OptionalListFilter.class) LocalDate dateFrom,
                                     @JsonDeserialize(using = OptionalListFilter.class) LocalDate dateTo, String department) {
        public BusinessQueryInput(Integer page, Integer size, String keyword,
                                  BusinessKind businessKind, BusinessStatus businessStatus,
                                  LocalDate dateFrom, LocalDate dateTo) {
            this(page, size, keyword, businessKind, businessStatus, dateFrom, dateTo, null);
        }
    }

    public record MallOrderQueryInput(Integer page, Integer size, String keyword,
                                     @JsonDeserialize(using = OptionalListFilter.class) BusinessStatus orderStatus,
                                     @JsonDeserialize(using = OptionalListFilter.class) RevenueStatus paymentStatus,
                                     @JsonDeserialize(using = OptionalListFilter.class) LocalDate dateFrom,
                                     @JsonDeserialize(using = OptionalListFilter.class) LocalDate dateTo) {}

    public record CustomerInput(@NotBlank @Size(max = 100) String name, @NotNull CustomerType type,
                                @Size(max = 40) String phone, @Size(max = 150) String company,
                                @Size(max = 1000) String notes, @Size(max = 30) String ownerId,
                                CustomerTier tier, @Size(max = 60) String department,
                                Set<@NotBlank @Size(max = 30) String> grantedUserIds) {
        public CustomerInput(String name, CustomerType type, String phone, String company, String notes, String ownerId) {
            this(name, type, phone, company, notes, ownerId, CustomerTier.NORMAL, null, null);
        }
        public CustomerInput(String name, CustomerType type, String phone, String company, String notes, String ownerId, CustomerTier tier) {
            this(name, type, phone, company, notes, ownerId, tier, null, null);
        }
    }

    public record Customer(String id, String name, CustomerType type, CustomerTier tier, String department,
                           String phone, String company, String notes, String ownerId, String ownerName,
                           boolean hasExpiringMembership, List<Employee> grantedUsers) {
        public Customer(String id, String name, CustomerType type, CustomerTier tier, String phone, String company,
                        String notes, String ownerId, String ownerName, boolean hasExpiringMembership) {
            this(id, name, type, tier, "", phone, company, notes, ownerId, ownerName, hasExpiringMembership, List.of());
        }
    }

    public record CustomerSummary(String id, CustomerType type, boolean assigned, String department, CustomerTier tier) {
        public CustomerSummary(String id, CustomerType type, boolean assigned) {
            this(id, type, assigned, "", CustomerTier.NORMAL);
        }
    }

    /** Web 端脱敏商城订单摘要：物理上不含收货人、手机号、收货地址或客户姓名等个人隐私字段；orderAmount/paidAmount/paymentStatusRaw 受字段权限裁剪。 */
    public record StoreOrderMaskedDetail(String businessId, String orderNo, String tradeNo,
                                         String expressCompany, String trackingNo, String productInfo,
                                         BigDecimal orderAmount, BigDecimal paidAmount,
                                         String orderStatusRaw, String paymentStatusRaw,
                                         LocalDateTime orderedAt) {}

    /** App 端受设备签名保护的商城订单明细；orderAmount/paidAmount/paymentStatusRaw 受字段权限裁剪。 */
    public record StoreOrderDetail(String businessId, String orderNo, String tradeNo,
                                   String consignee, String phone, String shippingAddress,
                                   String expressCompany, String trackingNo, String productInfo,
                                   BigDecimal orderAmount, BigDecimal paidAmount,
                                   String orderStatusRaw, String paymentStatusRaw,
                                   LocalDateTime orderedAt) {}

    public record BusinessSummary(String id, String customerId, BusinessKind kind, LocalDate businessDate,
                                  BusinessStatus status, StoreOrderMaskedDetail storeOrder,
                                  String department) {
        public BusinessSummary(String id, String customerId, BusinessKind kind, LocalDate businessDate, BusinessStatus status) {
            this(id, customerId, kind, businessDate, status, null, "");
        }
        public BusinessSummary(String id, String customerId, BusinessKind kind, LocalDate businessDate,
                               BusinessStatus status, StoreOrderMaskedDetail storeOrder) {
            this(id, customerId, kind, businessDate, status, storeOrder, "");
        }
        public String getItemNumber() { return itemNumber(id); }
    }

    public record BusinessOverviewItem(BusinessKind kind, long total, long planned, long inProgress,
                                       long completed, long cancelled) {}
    public record DuplicateCheckInput(@Size(max = 40) String phone, @Size(max = 150) String company,
                                      @Size(max = 36) String excludeId) {}
    public record DuplicateMatch(String id, String name, String phone, String company) {}
    public record DuplicateCheckResult(boolean hasDuplicate, List<DuplicateMatch> accessibleMatches, int hiddenCount) {}
    public record MergeCustomerInput(@NotBlank @Size(max = 36) String sourceCustomerId) {}
    public record Employee(String id, String name, String department) {}

    public record Access(boolean management, boolean assignJobs, Set<Job> jobs,
                         boolean managementRead, boolean managementWrite,
                         Set<Permission> permissions, Map<Permission, DataScope> scopes,
                         boolean canManagePermissions, boolean canDelegateDepartment,
                         boolean canHandover, boolean canSeeLotteryMetrics,
                         boolean canSeeRebateAmount, boolean canOnboard,
                         String role, String department) {
        public Access(boolean management, boolean assignJobs, Set<Job> jobs) {
            this(management, assignJobs, jobs, management, management,
                    Set.of(), Map.of(), assignJobs, false, assignJobs, false, management, management, "", "");
        }
        public Access(boolean management, boolean assignJobs, Set<Job> jobs,
                      boolean managementRead, boolean managementWrite) {
            this(management, assignJobs, jobs, managementRead, managementWrite,
                    Set.of(), Map.of(), assignJobs, false, assignJobs, false, managementRead, managementWrite, "", "");
        }
    }

    public record JobInput(@NotNull Set<@NotNull Job> jobs) {}

    public record PermissionGrant(Permission permission, DataScope dataScope, String grantedBy, GrantSource grantSource) {}
    public record PermissionItemInput(@NotNull Permission permission, @NotNull DataScope dataScope) {}
    public record PermissionAssignmentInput(@NotNull List<@Valid PermissionItemInput> grants,
                                            List<@NotBlank @Size(max = 36) String> customerIds,
                                            Set<@NotBlank @Size(max = 36) String> addCustomerIds,
                                            Set<@NotBlank @Size(max = 36) String> removeCustomerIds) {
        public PermissionAssignmentInput(List<PermissionItemInput> grants, List<String> customerIds) {
            this(grants, customerIds, null, null);
        }
    }
    public record PermissionTemplate(String code, String label, String description, List<PermissionItemInput> grants) {}
    public record PermissionMeta(List<PermissionTemplate> templates, List<Permission> assignablePermissions,
                                 List<DataScope> assignableScopes, boolean globalManager, boolean departmentManager,
                                 List<Employee> manageableUsers) {}
    public record UserPermissionDetail(String userId, String name, String department, String role, boolean enabled,
                                       List<PermissionGrant> grants, List<String> customerIds, List<String> readOnlyCustomerIds) {}
    public record CustomerGrantInput(@NotNull Set<@NotBlank @Size(max = 30) String> userIds) {}
    public record HandoverInput(@NotBlank @Size(max = 30) String fromUserId,
                                @NotBlank @Size(max = 30) String toUserId,
                                Set<Permission> permissions,
                                Set<String> customerIds,
                                boolean transferAll) {}
    public record HandoverResult(int transferredPermissions, int transferredCustomers, int cascadedRevocations) {}

    public record MembershipTemplate(String code, MembershipKind kind, String label, String tier,
                                     int durationMonths, List<EntitlementInput> defaultEntitlements) {}
    public record MembershipInput(@NotNull MembershipKind kind, @NotBlank @Size(max = 100) String tier,
                                  LocalDate startsOn, LocalDate endsOn, boolean active,
                                  List<@Valid EntitlementInput> initialEntitlements,
                                  @Size(max = 500) String notes,
                                  @DecimalMin("0.00") @Digits(integer = 12, fraction = 2) BigDecimal savedAmount,
                                  @Min(0) Integer activityCount,
                                  @Min(0) Integer missedPrizeCount) {
        public MembershipInput(MembershipKind kind, String tier, LocalDate startsOn, LocalDate endsOn, boolean active) {
            this(kind, tier, startsOn, endsOn, active, null, null, null, null, null);
        }
        public MembershipInput(MembershipKind kind, String tier, LocalDate startsOn, LocalDate endsOn, boolean active,
                               List<EntitlementInput> initialEntitlements) {
            this(kind, tier, startsOn, endsOn, active, initialEntitlements, null, null, null, null);
        }
    }

    /** savedAmount / activityCount / missedPrizeCount 为可空包装类型，无对应权限时由服务端置为 null 物理裁剪。 */
    public record Membership(String id, String customerId, MembershipKind kind, String tier,
                             LocalDate startsOn, LocalDate endsOn, boolean active,
                             String notes, BigDecimal savedAmount, Integer activityCount, Integer missedPrizeCount) {}

    public record EntitlementInput(@NotBlank @Size(max = 100) String name, @Min(1) @Max(100000) int quantity) {}
    public record Entitlement(String id, String membershipId, String name, int quantity, long used) {}
    public record UsageInput(@NotNull LocalDate usedOn, @Min(1) @Max(100000) int quantity,
                             @Size(max = 500) String notes, @Size(max = 36) String businessId,
                             UsageServiceStatus serviceStatus) {
        public UsageInput(LocalDate usedOn, int quantity, String notes) {
            this(usedOn, quantity, notes, null, UsageServiceStatus.COMPLETED);
        }
    }
    public record UsageUpdateInput(UsageServiceStatus serviceStatus, Boolean voided, @Size(max = 200) String voidReason) {}
    public record Usage(String id, String entitlementId, LocalDate usedOn, int quantity, String notes,
                        String businessId, String businessTitle, UsageServiceStatus serviceStatus,
                        String actorId, String actorName, boolean voided, String voidReason) {}
    public record CustomerStats(long businessCount, long completedBusinessCount, BigDecimal receivedTotal,
                                long totalEntitlements, long usedEntitlements) {}
    public record CustomerDetail(Customer customer, List<Membership> memberships, List<Entitlement> entitlements,
                                 List<Usage> usage, List<Business> business, CustomerStats stats,
                                 List<Business> serviceItems, List<Business> mallOrders) {
        public CustomerDetail(Customer customer, List<Membership> memberships, List<Entitlement> entitlements,
                              List<Usage> usage, List<Business> business, CustomerStats stats) {
            this(customer, memberships, entitlements, usage, business, stats,
                    business == null ? List.of() : business.stream().filter(b -> b.kind() != BusinessKind.MALL_ORDER).toList(),
                    business == null ? List.of() : business.stream().filter(b -> b.kind() == BusinessKind.MALL_ORDER).toList());
        }
    }

    public record BusinessInput(@Size(max = 36) String customerId, @NotNull BusinessKind kind,
                                @NotBlank @Size(max = 150) String title, @NotNull LocalDate businessDate,
                                @NotNull BusinessStatus status, @Size(max = 30) String ownerId,
                                @NotNull @Size(max = 100) Set<@NotBlank @Size(max = 30) String> participants,
                                @Size(max = 1000) String notes,
                                @Size(max = 60) String department,
                                @Size(max = 30) String recordedBy) {
        public BusinessInput(String customerId, BusinessKind kind, String title, LocalDate businessDate,
                             BusinessStatus status, String ownerId, Set<String> participants, String notes) {
            this(customerId, kind, title, businessDate, status, ownerId, participants, notes, null, ownerId);
        }
    }

    public record BusinessStaffInput(@Size(max = 30) String ownerId,
                                     @NotNull @Size(max = 100) Set<@NotBlank @Size(max = 30) String> participants) {}

    public record Business(String id, String customerId, String customerName, BusinessKind kind, String title,
                           LocalDate businessDate, BusinessStatus status, String ownerId, String ownerName,
                           String notes, boolean imported, String department, String recordedBy, String recordedByName) {
        public Business(String id, String customerId, String customerName, BusinessKind kind, String title,
                        LocalDate businessDate, BusinessStatus status, String ownerId, String ownerName,
                        String notes, boolean imported) {
            this(id, customerId, customerName, kind, title, businessDate, status, ownerId, ownerName,
                    notes, imported, "", ownerId, ownerName);
        }
        public String getItemNumber() { return itemNumber(id); }
    }

    public record BusinessDetail(Business business, List<Employee> participants, boolean canEdit,
                                 boolean canViewCustomer, List<BusinessPayment> payments, Employee responsible,
                                 StoreOrderDetail storeOrder, Employee successor) {
        public BusinessDetail(Business business, List<Employee> participants, boolean canEdit,
                              boolean canViewCustomer, List<BusinessPayment> payments, Employee responsible) {
            this(business, participants, canEdit, canViewCustomer, payments, responsible, null, null);
        }
    }
    public record BusinessPayment(RevenueStatus status, BigDecimal amount) {}

    public record RevenueInput(@Size(max = 36) String businessId, @NotNull LocalDate entryDate,
                               @NotNull @DecimalMin("0.00") @Digits(integer = 12, fraction = 2) BigDecimal amount,
                               @NotNull RevenueStatus status, @Size(max = 100) String referenceNo,
                               RevenueSourceType sourceType, @Size(max = 36) String customerId,
                               @Size(max = 200) String description,
                               @Size(max = 36) String originalRevenueId, @Size(max = 200) String refundReason) {
        public RevenueInput(String businessId, LocalDate entryDate, BigDecimal amount, RevenueStatus status,
                            String referenceNo, RevenueSourceType sourceType, String customerId, String description) {
            this(businessId, entryDate, amount, status, referenceNo, sourceType, customerId, description, null, null);
        }
        public RevenueInput(String businessId, LocalDate entryDate, BigDecimal amount, RevenueStatus status, String referenceNo) {
            this(businessId, entryDate, amount, status, referenceNo, RevenueSourceType.SERVICE_ITEM, null, null);
        }
    }

    public record RefundConfirmation(@NotNull @Positive @Digits(integer = 12, fraction = 2) BigDecimal amount,
                                     @NotBlank @Size(max = 200) String reason) {}

    public record Revenue(String id, String businessId, BusinessKind kind, LocalDate entryDate, BigDecimal amount,
                          RevenueStatus status, String referenceNo, boolean imported,
                          String orderNo, BigDecimal orderAmount,
                          RevenueSourceType sourceType, String customerId, String description,
                          String originalRevenueId, BigDecimal confirmedRefund, String refundReason) {
        public Revenue(String id, String businessId, BusinessKind kind, LocalDate entryDate, BigDecimal amount,
                       RevenueStatus status, String referenceNo, boolean imported,
                       String orderNo, BigDecimal orderAmount) {
            this(id, businessId, kind, entryDate, amount, status, referenceNo, imported, orderNo, orderAmount,
                    imported ? RevenueSourceType.MALL_ORDER : RevenueSourceType.SERVICE_ITEM, null, null, null, null, null);
        }
        public String getBusinessNumber() {
            if (sourceType == RevenueSourceType.MALL_ORDER && orderNo != null && !orderNo.isBlank()) return orderNo;
            if (businessId != null && !businessId.isBlank()) return itemNumber(businessId);
            if (sourceType == RevenueSourceType.MEMBERSHIP_FEE) {
                return customerId != null && !customerId.isBlank() ? "HY-" + shortCode(customerId) : "会员费";
            }
            if (sourceType == RevenueSourceType.OTHER) return "其他收入";
            return "—";
        }
    }

    public record RevenueBusiness(String id, BusinessKind kind, LocalDate businessDate, String title) {
        public RevenueBusiness(String id, BusinessKind kind, LocalDate businessDate) {
            this(id, kind, businessDate, null);
        }
        public String getBusinessNumber() { return itemNumber(id); }
    }

    public static String itemNumber(String id) {
        if (id == null || id.isBlank()) return "—";
        return "SX-" + shortCode(id);
    }

    static String businessNumber(String id) {
        return itemNumber(id);
    }

    private static String shortCode(String id) {
        String code = id.length() == 36 && id.charAt(8) == '-' && id.charAt(13) == '-'
                ? id.substring(0, 13).replace("-", "") : id;
        return code.toUpperCase(Locale.ROOT);
    }

    public record RevenueTotal(BusinessKind kind, RevenueSourceType sourceType, String label,
                               BigDecimal received, BigDecimal refunded, BigDecimal pending, BigDecimal net, long reviewCount) {
        public RevenueTotal(BusinessKind kind, BigDecimal received, BigDecimal refunded, BigDecimal pending, BigDecimal net) {
            this(kind, kind == BusinessKind.MALL_ORDER ? RevenueSourceType.MALL_ORDER : RevenueSourceType.SERVICE_ITEM,
                    null, received, refunded, pending, net, 0);
        }
    }

    public record RevenueReport(List<Revenue> entries, List<RevenueTotal> totals,
                                long total, int page, int size, int totalPages) {
        public RevenueReport(List<Revenue> entries, List<RevenueTotal> totals) {
            this(entries, totals, entries.size(), 1, Math.max(1, entries.size()), 1);
        }
    }

    public record StaffOverview(String id, String name, String department, boolean enabled, String positionName,
                                String duties, LocalDate hiredOn, String contractStatus, Set<Job> jobs,
                                String role, String phone, String gender, String idNumber, String directReviewerId,
                                ContractType contractType, boolean missingContractPdf,
                                List<PermissionGrant> permissions, long customerGrantCount) {
        public StaffOverview(String id, String name, String department, boolean enabled, String positionName,
                             String duties, LocalDate hiredOn, String contractStatus, Set<Job> jobs) {
            this(id, name, department, enabled, positionName, duties, hiredOn, contractStatus, jobs,
                    "EMPLOYEE", null, null, null, null, ContractType.LABOR, false, List.of(), 0);
        }
    }

    public record StaffInput(@NotBlank @Size(max = 100) String positionName, @Size(max = 1000) String duties,
                             LocalDate hiredOn) {
        public StaffInput(String positionName, String duties) {
            this(positionName, duties, null);
        }
    }

    public record Staff(String id, String name, String department, boolean enabled, String positionName,
                        String duties, LocalDate hiredOn, String phone,
                        String role, String gender, String idNumber, String directReviewerId) {
        public Staff(String id, String name, String department, boolean enabled, String positionName,
                     String duties, LocalDate hiredOn, String phone) {
            this(id, name, department, enabled, positionName, duties, hiredOn, phone, null, null, null, null);
        }
    }

    public record ContractInput(@NotBlank @Size(max = 150) String title, @NotNull LocalDate startsOn,
                                LocalDate endsOn, boolean active, ContractType contractType, Boolean indefinite) {
        public ContractInput(String title, LocalDate startsOn, LocalDate endsOn, boolean active) {
            this(title, startsOn, endsOn, active, ContractType.LABOR, Boolean.FALSE);
        }
    }

    public record ContractAttachment(String id, String contractId, String fileName) {}

    public record Contract(String id, String userId, String employeeName, String title, LocalDate startsOn,
                           LocalDate endsOn, boolean active, String fileName, String renewedFromId,
                           List<ContractAttachment> attachments, ContractType contractType, boolean indefinite) {
        public Contract(String id, String userId, String employeeName, String title, LocalDate startsOn,
                        LocalDate endsOn, boolean active, String fileName) {
            this(id, userId, employeeName, title, startsOn, endsOn, active, fileName, null, List.of(), ContractType.LABOR, false);
        }
        public Contract(String id, String userId, String employeeName, String title, LocalDate startsOn,
                        LocalDate endsOn, boolean active, String fileName, String renewedFromId,
                        List<ContractAttachment> attachments) {
            this(id, userId, employeeName, title, startsOn, endsOn, active, fileName, renewedFromId, attachments, ContractType.LABOR, false);
        }
    }

    public record ParticipationSummary(long total, long responsibleCount, long participantCount,
                                       long completedCount, Map<BusinessKind, Long> byKind) {}
    public record StaffDetail(Staff staff, List<Contract> contracts, List<StaffParticipation> participation,
                              ParticipationSummary summary, List<PermissionGrant> permissions, long customerGrantCount) {
        public StaffDetail(Staff staff, List<Contract> contracts, List<StaffParticipation> participation,
                           ParticipationSummary summary) {
            this(staff, contracts, participation, summary, List.of(), 0);
        }
    }
    public record StaffParticipation(String businessId, BusinessKind kind, BusinessStatus status, LocalDate businessDate,
                                     boolean responsible) {
        public String getBusinessNumber() { return itemNumber(businessId); }
    }
    public record AppParticipation(String businessId, String businessNumber, BusinessKind kind, BusinessStatus status,
                                   LocalDate businessDate, boolean responsible, String title, boolean canOpenDetail) {}
    public record DateRangeInput(LocalDate from, LocalDate to) {}

    public record OnboardingInput(
            @NotBlank @Size(max = 30) String name,
            @NotBlank @Size(max = 24) String phone,
            @NotBlank @Size(max = 8) String gender,
            @NotBlank @Size(max = 18) String idNumber,
            @NotBlank @Size(max = 40) String department,
            @NotBlank @Size(max = 30) String role,
            @NotBlank @Size(max = 100) String positionName,
            @NotNull LocalDate hiredOn,
            @Size(max = 1000) String duties,
            @Size(max = 30) String directReviewerId,
            @NotNull ContractType contractType,
            @NotBlank @Size(max = 150) String contractTitle,
            @NotNull LocalDate startsOn,
            LocalDate endsOn,
            boolean indefinite,
            List<@Valid PermissionItemInput> initialPermissions,
            Set<@NotBlank @Size(max = 36) String> customerIds) {}

    public record OnboardingResult(String userId, String name, String phone, String department, String role,
                                   String contractId, String temporaryPassword) {}

    public record OffboardInput(@Size(max = 30) String successorUserId, boolean archiveActiveContracts, boolean temporary, LocalDate departedOn) {}

    public record MemberMetricItem(String customerId, CustomerType customerType, String department,
                                   CustomerTier customerTier, String membershipTier, LocalDate endsOn,
                                   boolean active, Integer activityCount, Integer missedPrizeCount,
                                   BigDecimal savedAmount) {}

    public record MemberMetricsOverview(long memberCount, Long totalActivityCount, Long totalMissedPrizeCount,
                                        BigDecimal totalSavedAmount, PageResult<MemberMetricItem> page) {}

    public record StoreImport(@NotBlank @Size(max = 40) String source,
                              @NotNull @Size(max = 20000) List<@NotNull @Valid StoreMember> members,
                              @NotNull @Size(max = 20000) List<@NotNull @Valid StoreOrder> orders) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StoreMember(@NotBlank @Size(max = 100) String externalId, @Size(max = 36) String customerId,
                              @NotBlank @Size(max = 100) String name, @Size(max = 40) String phone,
                              @NotBlank @Size(max = 100) String tier, LocalDate startsOn,
                              LocalDate endsOn, boolean active,
                              @Size(max = 500) String notes,
                              @DecimalMin("0.00") @Digits(integer = 12, fraction = 2) BigDecimal savedAmount,
                              @Min(0) Integer activityCount,
                              @Min(0) Integer missedPrizeCount) {
        public StoreMember(String externalId, String customerId, String name, String phone, String tier,
                           LocalDate startsOn, LocalDate endsOn, boolean active) {
            this(externalId, customerId, name, phone, tier, startsOn, endsOn, active, null, null, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StoreOrder(@NotBlank @Size(max = 100) String externalId,
                             @NotBlank @Size(max = 100) String memberExternalId, @NotBlank @Size(max = 150) String title,
                             @NotNull LocalDate orderedOn, @NotNull BusinessStatus status,
                             @NotNull @DecimalMin("0.00") @Digits(integer = 12, fraction = 2) BigDecimal amount,
                             @NotNull RevenueStatus paymentStatus,
                             @Size(max = 100) String tradeNo,
                             @Size(max = 100) String consignee,
                             @Size(max = 40) String phone,
                             @Size(max = 500) String shippingAddress,
                             @Size(max = 80) String expressCompany,
                             @Size(max = 100) String trackingNo,
                             String productInfo,
                             @DecimalMin("0.00") @Digits(integer = 12, fraction = 2) BigDecimal orderAmount,
                             @DecimalMin("0.00") @Digits(integer = 12, fraction = 2) BigDecimal paidAmount,
                             @Size(max = 40) String orderStatusRaw,
                             @Size(max = 40) String paymentStatusRaw,
                             LocalDateTime orderedAt) {
        public StoreOrder(String externalId, String memberExternalId, String title, LocalDate orderedOn,
                          BusinessStatus status, BigDecimal amount, RevenueStatus paymentStatus) {
            this(externalId, memberExternalId, title, orderedOn, status, amount, paymentStatus,
                    null, null, null, null, null, null, null, null, null, null, null, null);
        }
    }

    /** 20 列单表线上商城订单解析行。 */
    public record FlatMallOrder(int rowNumber, String seqNo, String userName, LocalDate membershipEndsOn,
                                String memberNotes, BigDecimal memberSavedAmount, Integer activityCount, Integer missedPrizeCount,
                                String orderNo, String consignee, String phone, String shippingAddress,
                                String tradeNo, String expressCompany, String trackingNo, String productInfo,
                                BigDecimal orderAmount, BigDecimal paidAmount,
                                BusinessStatus status, String orderStatusRaw,
                                LocalDateTime orderedAt,
                                RevenueStatus paymentStatus, String paymentStatusRaw) {}

    public record ImportResult(int membersCreated, int membersUpdated, int ordersCreated, int ordersUpdated) {}
    public record SyncApplyResult(ImportResult imported, int skipped) {}
}
