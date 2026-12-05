package com.pandora.server.crm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class CrmData {
    private CrmData() {}

    public enum Job { OPERATIONS, FINANCE, HR }
    public enum CustomerType { PERSON, COMPANY }
    public enum CustomerTier { NORMAL, VIP, CONFIDENTIAL }
    public enum MembershipKind { MALL, TICKET_ANNUAL, SERVICE }
    public enum BusinessKind { MALL_ORDER, TICKETING, PRIVATE_BANQUET, BUSINESS_VISIT, SALON, MEMBER_SERVICE }
    public enum BusinessStatus { PLANNED, IN_PROGRESS, COMPLETED, CANCELLED }
    public enum UsageServiceStatus { SCHEDULED, IN_PROGRESS, COMPLETED, CANCELLED }
    public enum RevenueStatus { PENDING, RECEIVED, REFUNDED }

    public record PageResult<T>(List<T> items, long total, int page, int size, int totalPages) {}

    public record CustomerQueryInput(Integer page, Integer size, String keyword,
                                     CustomerType customerType, CustomerTier customerTier, Boolean expiringOnly) {}

    public record BusinessQueryInput(Integer page, Integer size, String keyword,
                                     BusinessKind businessKind, BusinessStatus businessStatus,
                                     LocalDate dateFrom, LocalDate dateTo) {}

    public record CustomerInput(@NotBlank @Size(max = 100) String name, @NotNull CustomerType type,
                                @Size(max = 40) String phone, @Size(max = 150) String company,
                                @Size(max = 1000) String notes, @Size(max = 30) String ownerId,
                                CustomerTier tier) {
        public CustomerInput(String name, CustomerType type, String phone, String company, String notes, String ownerId) {
            this(name, type, phone, company, notes, ownerId, CustomerTier.NORMAL);
        }
    }
    public record Customer(String id, String name, CustomerType type, CustomerTier tier, String phone, String company,
                           String notes, String ownerId, String ownerName, boolean hasExpiringMembership) {}
    public record CustomerSummary(String id, CustomerType type, boolean assigned) {}

    /** Web 端脱敏商城订单摘要：物理上不含收货人、手机号、收货地址或客户姓名等个人隐私字段。 */
    public record StoreOrderMaskedDetail(String businessId, String orderNo, String tradeNo,
                                         String expressCompany, String trackingNo, String productInfo,
                                         BigDecimal orderAmount, BigDecimal paidAmount,
                                         String orderStatusRaw, String paymentStatusRaw,
                                         LocalDateTime orderedAt) {}

    /** App 端受设备签名保护的完整商城订单明细（20 列订单扩展属性）。 */
    public record StoreOrderDetail(String businessId, String orderNo, String tradeNo,
                                   String consignee, String phone, String shippingAddress,
                                   String expressCompany, String trackingNo, String productInfo,
                                   BigDecimal orderAmount, BigDecimal paidAmount,
                                   String orderStatusRaw, String paymentStatusRaw,
                                   LocalDateTime orderedAt) {}

    public record BusinessSummary(String id, String customerId, BusinessKind kind, LocalDate businessDate,
                                  BusinessStatus status, StoreOrderMaskedDetail storeOrder) {
        public BusinessSummary(String id, String customerId, BusinessKind kind, LocalDate businessDate, BusinessStatus status) {
            this(id, customerId, kind, businessDate, status, null);
        }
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
                         boolean managementRead, boolean managementWrite) {
        public Access(boolean management, boolean assignJobs, Set<Job> jobs) {
            this(management, assignJobs, jobs, management, management);
        }
    }
    public record JobInput(@NotNull Set<@NotNull Job> jobs) {}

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
    public record Membership(String id, String customerId, MembershipKind kind, String tier,
                             LocalDate startsOn, LocalDate endsOn, boolean active,
                             String notes, BigDecimal savedAmount, int activityCount, int missedPrizeCount) {}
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
                                 List<Usage> usage, List<Business> business, CustomerStats stats) {}

    public record BusinessInput(@NotBlank @Size(max = 36) String customerId, @NotNull BusinessKind kind,
                                @NotBlank @Size(max = 150) String title, @NotNull LocalDate businessDate,
                                @NotNull BusinessStatus status, @NotBlank @Size(max = 30) String ownerId,
                                @NotNull @Size(max = 100) Set<@NotBlank @Size(max = 30) String> participants,
                                @Size(max = 1000) String notes) {}
    public record BusinessStaffInput(@NotBlank @Size(max = 30) String ownerId,
                                     @NotNull @Size(max = 100) Set<@NotBlank @Size(max = 30) String> participants) {}
    public record Business(String id, String customerId, String customerName, BusinessKind kind, String title,
                           LocalDate businessDate, BusinessStatus status, String ownerId, String ownerName,
                           String notes, boolean imported) {}
    public record BusinessDetail(Business business, List<Employee> participants, boolean canEdit,
                                 boolean canViewCustomer, List<BusinessPayment> payments, Employee responsible,
                                 StoreOrderDetail storeOrder) {
        public BusinessDetail(Business business, List<Employee> participants, boolean canEdit,
                              boolean canViewCustomer, List<BusinessPayment> payments, Employee responsible) {
            this(business, participants, canEdit, canViewCustomer, payments, responsible, null);
        }
    }
    public record BusinessPayment(RevenueStatus status, BigDecimal amount) {}
    public record RevenueInput(@NotBlank @Size(max = 36) String businessId, @NotNull LocalDate entryDate,
                               @NotNull @DecimalMin("0.00") @Digits(integer = 12, fraction = 2) BigDecimal amount,
                               @NotNull RevenueStatus status, @Size(max = 100) String referenceNo) {}
    public record Revenue(String id, String businessId, BusinessKind kind, LocalDate entryDate, BigDecimal amount,
                          RevenueStatus status, String referenceNo, boolean imported,
                          String orderNo, BigDecimal orderAmount) {
        public String getBusinessNumber() { return businessNumber(businessId); }
    }
    public record RevenueBusiness(String id, BusinessKind kind, LocalDate businessDate) {
        public String getBusinessNumber() { return businessNumber(id); }
    }

    static String businessNumber(String id) {
        String code = id.length() == 36 && id.charAt(8) == '-' && id.charAt(13) == '-'
                ? id.substring(0, 13).replace("-", "") : id;
        return "YW-" + code.toUpperCase(java.util.Locale.ROOT);
    }
    public record RevenueTotal(BusinessKind kind, BigDecimal received, BigDecimal refunded, BigDecimal pending,
                               BigDecimal net) {}
    public record RevenueReport(List<Revenue> entries, List<RevenueTotal> totals,
                                long total, int page, int size, int totalPages) {
        public RevenueReport(List<Revenue> entries, List<RevenueTotal> totals) {
            this(entries, totals, entries.size(), 1, Math.max(1, entries.size()), 1);
        }
    }

    public record StaffOverview(String id, String name, String department, boolean enabled, String positionName,
                                String duties, LocalDate hiredOn, String contractStatus, Set<Job> jobs) {}
    public record StaffInput(@NotBlank @Size(max = 100) String positionName, @Size(max = 1000) String duties,
                             LocalDate hiredOn) {
        public StaffInput(String positionName, String duties) {
            this(positionName, duties, null);
        }
    }
    public record Staff(String id, String name, String department, boolean enabled, String positionName,
                        String duties, LocalDate hiredOn, String phone) {}
    public record ContractInput(@NotBlank @Size(max = 150) String title, @NotNull LocalDate startsOn,
                                @NotNull LocalDate endsOn, boolean active) {}
    public record ContractAttachment(String id, String contractId, String fileName) {}
    public record Contract(String id, String userId, String employeeName, String title, LocalDate startsOn,
                           LocalDate endsOn, boolean active, String fileName, String renewedFromId,
                           List<ContractAttachment> attachments) {
        public Contract(String id, String userId, String employeeName, String title, LocalDate startsOn,
                        LocalDate endsOn, boolean active, String fileName) {
            this(id, userId, employeeName, title, startsOn, endsOn, active, fileName, null, List.of());
        }
    }
    public record ParticipationSummary(long total, long responsibleCount, long participantCount,
                                       long completedCount, Map<BusinessKind, Long> byKind) {}
    public record StaffDetail(Staff staff, List<Contract> contracts, List<StaffParticipation> participation,
                              ParticipationSummary summary) {}
    public record StaffParticipation(String businessId, BusinessKind kind, BusinessStatus status, LocalDate businessDate,
                                     boolean responsible) {
        public String getBusinessNumber() { return businessNumber(businessId); }
    }
    public record AppParticipation(String businessId, String businessNumber, BusinessKind kind, BusinessStatus status,
                                   LocalDate businessDate, boolean responsible, String title, boolean canOpenDetail) {}
    public record DateRangeInput(LocalDate from, LocalDate to) {}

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
                                String memberNotes, BigDecimal memberSavedAmount, int activityCount, int missedPrizeCount,
                                String orderNo, String consignee, String phone, String shippingAddress,
                                String tradeNo, String expressCompany, String trackingNo, String productInfo,
                                BigDecimal orderAmount, BigDecimal paidAmount,
                                BusinessStatus status, String orderStatusRaw,
                                LocalDateTime orderedAt,
                                RevenueStatus paymentStatus, String paymentStatusRaw) {}

    public record ImportResult(int membersCreated, int membersUpdated, int ordersCreated, int ordersUpdated) {}
    public record SyncApplyResult(ImportResult imported, int skipped) {}
}
