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
    private final org.springframework.jdbc.core.simple.JdbcClient db;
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
                               TransactionTemplate transactions, org.springframework.jdbc.core.simple.JdbcClient db) {
        this.db = db;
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
        if (actor.id().equals(targetUserId)) {
            throw forbidden();
        }
        User target = userRepository.findForUpdate(targetUserId).orElseThrow(() -> missing("员工"));
        requireManageableRole(actor, target.getRole());
        if (!actor.managementWrite() && target.isEnabled() != enabled) {
            throw forbidden();
        }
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

    private static final String OPEN_TASKS = """
            SELECT t.id FROM tasks t JOIN task_owners o ON o.task_id=t.id
            WHERE t.deleted=FALSE AND t.status<>'DONE' AND o.user_id=? ORDER BY t.id
            """;
    private static final String OPEN_ITEMS = """
            SELECT b.id FROM crm_business b LEFT JOIN crm_item_successors r ON r.business_id=b.id
            WHERE b.kind<>'MALL_ORDER' AND b.status IN ('PLANNED','IN_PROGRESS')
              AND COALESCE(r.user_id,b.recorded_by,b.owner_id)=? ORDER BY b.id
            """;

    public java.util.Map<String,Integer> checklist(Actor actor, String id) {
        actor.require(Permission.HR_ONBOARDING);
        requireManageableRole(actor,userRepository.findById(id).orElseThrow(() -> missing("员工")).getRole());
        int pending = db.sql("""
                SELECT COUNT(*) FROM change_requests WHERE status='PENDING'
                AND (reviewer_id=? OR reviewers_json LIKE ? OR proposer_id=?)
                """).params(id,"%\"" + id + "\"%",id).query(Integer.class).single();
        return java.util.Map.of("tasks",db.sql(OPEN_TASKS).param(id).query(String.class).list().size(),
                "items",db.sql(OPEN_ITEMS).param(id).query(String.class).list().size(), "pending",pending,
                "contracts",db.sql("SELECT COUNT(*) FROM crm_contracts WHERE user_id=? AND active=TRUE")
                        .param(id).query(Integer.class).single());
    }

    private void transferWork(String from, String to, Actor actor) {
        var items = db.sql(OPEN_ITEMS + " FOR UPDATE").param(from).query(String.class).list();
        if (!items.isEmpty() && db.sql("SELECT COUNT(*) FROM crm_permission_grants WHERE user_id=? AND permission='SERVICE_ITEM_MANAGE'")
                .param(to).query(Integer.class).single()==0) throw invalid("接任人需要事项登记权限");
        for (String item : items) {
            db.sql("DELETE FROM crm_item_successors WHERE business_id=?").param(item).update();
            db.sql("INSERT INTO crm_item_successors(business_id,user_id) VALUES(?,?)").params(item,to).update();
        }
        for (String task : db.sql(OPEN_TASKS + " FOR UPDATE").param(from).query(String.class).list()) {
            db.sql("DELETE FROM task_owners WHERE task_id=? AND user_id=?").params(task,from).update();
            if (db.sql("SELECT COUNT(*) FROM task_owners WHERE task_id=? AND user_id=?").params(task,to).query(Integer.class).single()==0)
                db.sql("INSERT INTO task_owners(task_id,user_id) VALUES(?,?)").params(task,to).update();
            db.sql("UPDATE tasks SET revision=revision+1 WHERE id=?").param(task).update();
            db.sql("INSERT INTO task_history(task_id,at,actor_id,text) VALUES(?,CURRENT_TIMESTAMP,?,?)")
                    .params(task,actor.id(),"离职交接：" + from + " → " + to).update();
        }
    }

    public HandoverResult offboard(Actor actor, String targetUserId, OffboardInput input) {
        actor.require(Permission.HR_ONBOARDING);
        boolean transfer = input != null && input.successorUserId() != null && !input.successorUserId().isBlank();
        if (transfer && !actor.managementWrite()) throw forbidden();
        if (actor.id().equals(targetUserId)) throw forbidden();
        if (input != null && input.temporary() && (transfer || input.archiveActiveContracts()))
            throw invalid("临时停用不办理交接或归档");
        if (input != null && input.departedOn()!=null && input.departedOn().isAfter(java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))))
            throw invalid("离职立即生效，请勿选择未来日期");
        return transactions.execute(status -> {
            User target = userRepository.findForUpdate(targetUserId).orElseThrow(() -> missing("员工"));
            requireManageableRole(actor, target.getRole());
            HandoverResult hr = new HandoverResult(0, 0, 0);
            if (!target.isEnabled()) throw invalid("该成员已停用");
            if (transfer) {
                hr = accessService.handover(actor, new HandoverInput(
                        targetUserId, input.successorUserId().strip(), null, null, true));
                transferWork(targetUserId,input.successorUserId().strip(),actor);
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
