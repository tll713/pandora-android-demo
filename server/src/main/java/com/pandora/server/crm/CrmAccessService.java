package com.pandora.server.crm;

import com.pandora.server.model.User;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Set;

import static com.pandora.server.crm.CrmData.*;

@Service
public class CrmAccessService {
    private final JdbcClient db;

    public CrmAccessService(JdbcClient db) {
        this.db = db;
    }

    public record Actor(String id, Access access, User.Role userRole, String department) {
        public Actor(String id, Access access) {
            this(id, access, access.management() ? User.Role.ADMIN : User.Role.EMPLOYEE, "");
        }

        public boolean management() {
            return access.management();
        }

        public boolean managementRead() {
            return access.managementRead();
        }

        public boolean managementWrite() {
            return access.managementWrite();
        }

        public boolean isShareholder() {
            return userRole == User.Role.SHAREHOLDER;
        }

        public void require(Job job) {
            if (!managementWrite() && !access.jobs().contains(job)) throw forbidden();
        }

        public void requireRead(Job job) {
            if (!managementRead() && !access.jobs().contains(job)) throw forbidden();
        }

        public void requireManagement() {
            if (!managementWrite()) throw forbidden();
        }

        public void requireManagementRead() {
            if (!managementRead()) throw forbidden();
        }

        public void requireAssignments() {
            if (!access.assignJobs()) throw forbidden();
        }
    }

    private record UserIdentity(User.Role role, String department) {}

    public Actor actor(String id) {
        UserIdentity user = db.sql("SELECT role, department FROM users WHERE id = ? AND enabled = TRUE")
                .param(id).query((rs, row) -> new UserIdentity(User.Role.valueOf(rs.getString("role")),
                        rs.getString("department") == null ? "" : rs.getString("department")))
                .optional().orElseThrow(CrmAccessService::forbidden);
        User.Role role = user.role();
        boolean managementWrite = role == User.Role.ADMIN || role == User.Role.FOUNDER;
        boolean managementRead = managementWrite || role == User.Role.SHAREHOLDER;
        return new Actor(id, new Access(managementWrite, role == User.Role.ADMIN, jobs(id), managementRead, managementWrite),
                role, user.department());
    }

    public Set<Job> assignments(Actor actor, String userId) {
        actor.requireAssignments();
        return jobs(userId);
    }

    @Transactional
    public Set<Job> assign(Actor actor, String userId, Set<Job> jobs) {
        actor.requireAssignments();
        User.Role target = db.sql("SELECT role FROM users WHERE id = ? FOR UPDATE")
                .param(userId).query(User.Role.class).optional().orElseThrow(() -> missing("员工"));
        if (target == User.Role.ADMIN || target == User.Role.FOUNDER || target == User.Role.SHAREHOLDER) {
            throw invalid("管理员、创始人与股东无需单独分配运营/财务/人事岗位");
        }
        db.sql("DELETE FROM crm_roles WHERE user_id = ?").param(userId).update();
        for (Job job : jobs) {
            db.sql("INSERT INTO crm_roles (user_id, role) VALUES (?, ?)").params(userId, job.name()).update();
        }
        return jobs;
    }

    private Set<Job> jobs(String userId) {
        return db.sql("SELECT role FROM crm_roles WHERE user_id = ?").param(userId).query(Job.class).set();
    }

    static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    static ResponseStatusException missing(String resource) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, resource + "不存在或不在你的权限范围内");
    }

    static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "没有此操作的权限");
    }
}
