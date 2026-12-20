package com.pandora.server.crm;

import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.UserService;
import com.pandora.server.storage.FileStorageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Objects;

import static com.pandora.server.crm.CrmAccessService.*;
import static com.pandora.server.crm.CrmData.*;

/**
 * 「人事与账号」一体化服务：负责单事务原子入职建号（身份+岗位+首份合同+必传 PDF+初始授权）
 * 以及离职停用一键交接闭环。
 */
@Service
public class HrOnboardingService {
    private final UserService userService;
    private final UserRepository userRepository;
    private final CrmStaffService staffService;
    private final CrmAccessService accessService;
    private final FileStorageService fileStorage;
    private final TransactionTemplate transactions;

    @Autowired
    public HrOnboardingService(UserService userService, UserRepository userRepository,
                               CrmStaffService staffService, CrmAccessService accessService,
                               @Autowired(required = false) FileStorageService fileStorage,
                               TransactionTemplate transactions) {
        this.userService = userService;
        this.userRepository = userRepository;
        this.staffService = staffService;
        this.accessService = accessService;
        this.fileStorage = fileStorage;
        this.transactions = transactions;
    }

    public OnboardingResult onboard(Actor actor, OnboardingInput input, MultipartFile contractFile) throws IOException {
        actor.require(Permission.HR_ONBOARDING);
        User.Role targetRole;
        try {
            targetRole = User.Role.valueOf(input.role().strip().toUpperCase());
        } catch (Exception e) {
            throw invalid("请选择有效岗位身份");
        }
        requireManageableRole(actor, targetRole);
        if (contractFile == null || contractFile.isEmpty()) {
            throw invalid("入职建号必须上传已签合同 PDF 扫描件");
        }
        if (!input.indefinite() && input.endsOn() == null) {
            throw invalid("固定期限合同必须填写结束日期");
        }
        if (!input.indefinite() && input.endsOn().isBefore(input.startsOn())) {
            throw invalid("结束日期不能早于开始日期");
        }
        CrmStaffService.ContractFile pdf = staffService.validatePdf(contractFile);

        FileStorageService.StoredObject stored = null;
        if (fileStorage != null) {
            stored = fileStorage.put(
                    "contracts", pdf.fileName(), "application/pdf",
                    new ByteArrayInputStream(pdf.fileData()), pdf.fileData().length);
        }
        final FileStorageService.StoredObject finalStored = stored;

        try {
            return transactions.execute(status -> {
                UserService.CreatedAccount created = userService.createAccountForOnboarding(
                        input.name(), input.phone(), input.gender(), input.idNumber(),
                        input.department(), input.role(), input.directReviewerId());
                User createdUser = created.user();

                staffService.saveStaff(actor, createdUser.getId(),
                        new StaffInput(input.positionName(), input.duties(), input.hiredOn()));
                String contractId = staffService.insertContractWithStoredPdf(
                        createdUser.getId(), input.contractType(), input.contractTitle(),
                        input.startsOn(), input.endsOn(), input.indefinite(), pdf, finalStored);

                accessService.applyInitialOnboardingPermissions(
                        actor, createdUser.getId(), createdUser.getDepartment(),
                        input.initialPermissions(), input.customerIds());

                return new OnboardingResult(
                        createdUser.getId(),
                        createdUser.getName(),
                        createdUser.getPhone(),
                        createdUser.getDepartment(),
                        createdUser.getRole().name(),
                        contractId,
                        created.temporaryPassword()
                );
            });
        } catch (ResponseStatusException ex) {
            cleanupStoredFile(finalStored);
            throw ex;
        } catch (IllegalArgumentException ex) {
            cleanupStoredFile(finalStored);
            throw invalid(ex.getMessage());
        } catch (DataIntegrityViolationException ex) {
            cleanupStoredFile(finalStored);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "手机号或身份证号已被使用，一个身份证号只能创建一个账号");
        } catch (RuntimeException ex) {
            cleanupStoredFile(finalStored);
            throw ex;
        }
    }

    private void requireManageableRole(Actor actor, User.Role role) {
        if (role == User.Role.ADMIN || role == User.Role.FOUNDER
                || (!actor.managementWrite() && (role == User.Role.DEPT_MANAGER || role == User.Role.SHAREHOLDER))) {
            throw forbidden();
        }
    }

    @Transactional
    public User updateMember(Actor actor, String targetUserId, String name, String phone, String gender,
                             String idNumber, String department, String role, boolean enabled, String directReviewerId) {
        actor.require(Permission.HR_ONBOARDING);
        User target = userRepository.findForUpdate(targetUserId).orElseThrow(() -> missing("员工"));
        requireManageableRole(actor, target.getRole());
        if (role == null) throw invalid("请选择有效岗位身份");
        try {
            requireManageableRole(actor, User.Role.valueOf(role));
        } catch (IllegalArgumentException ex) {
            throw invalid("请选择有效岗位身份");
        }
        if (!actor.managementWrite() && !Objects.equals(target.getDepartment(), department == null ? null : department.trim())) {
            // 非全局管理员/创始人不得跨部门调岗
            throw forbidden();
        }
        try {
            return userService.updateMemberByHr(targetUserId, name, phone, gender, idNumber,
                    department, role, enabled, directReviewerId);
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        } catch (DataIntegrityViolationException e) {
            throw invalid("手机号或身份证号已被使用，一个身份证号只能创建一个账号");
        }
    }

    public HandoverResult offboard(Actor actor, String targetUserId, OffboardInput input) {
        actor.require(Permission.HR_ONBOARDING);
        boolean transfer = input != null && input.successorUserId() != null && !input.successorUserId().isBlank();
        if (transfer && !actor.canManagePermissions()) throw forbidden();
        return transactions.execute(status -> {
            User target = userRepository.findForUpdate(targetUserId).orElseThrow(() -> missing("员工"));
            requireManageableRole(actor, target.getRole());
            HandoverResult hr = new HandoverResult(0, 0, 0);
            if (transfer) {
                hr = accessService.handover(actor, new HandoverInput(
                        targetUserId, input.successorUserId().strip(), null, null, true));
            }
            if (input != null && input.archiveActiveContracts()) {
                staffService.archiveActiveContracts(targetUserId);
            }
            int extraCascaded = userService.disableMemberAccount(targetUserId,
                    transfer ? input.successorUserId().strip() : null);
            return new HandoverResult(
                    hr.transferredPermissions(),
                    hr.transferredCustomers(),
                    hr.cascadedRevocations() + extraCascaded
            );
        });
    }

    private void cleanupStoredFile(FileStorageService.StoredObject stored) {
        if (fileStorage != null && stored != null && stored.storageKey() != null) {
            try {
                fileStorage.delete(stored.storageKey());
            } catch (RuntimeException ignored) {
            }
        }
    }
}
