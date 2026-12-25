package com.pandora.server.service;

import com.pandora.server.crm.CrmAccessService;
import com.pandora.server.model.User;
import com.pandora.server.storage.FileStorageService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import com.pandora.server.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;

import java.security.SecureRandom;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@Service
public class UserService {

    public record CreatedAccount(User user, String temporaryPassword) {}

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String LOWER = "abcdefghijkmnopqrstuvwxyz";
    private static final String DIGITS = "23456789";
    private static final String SYMBOLS = "!@#$%&*+-_";
    private static final String PASSWORD_CHARS = UPPER + LOWER + DIGITS + SYMBOLS;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final EntityManager entityManager;
    private final JdbcClient jdbcClient;
    private final FileStorageService fileStorageService;
    private final CrmAccessService crmAccessService;
    private NotificationStreamRegistry streamRegistry;

    @Autowired(required = false)
    void configureStreamRegistry(NotificationStreamRegistry streamRegistry) {
        this.streamRegistry = streamRegistry;
    }

    public UserService(UserRepository userRepository, PasswordEncoder passwordEncoder, EntityManager entityManager) {
        this(userRepository, passwordEncoder, entityManager, null, null, null);
    }

    public UserService(UserRepository userRepository, PasswordEncoder passwordEncoder, EntityManager entityManager,
                       JdbcClient jdbcClient) {
        this(userRepository, passwordEncoder, entityManager, jdbcClient, null, null);
    }

    @Autowired
    public UserService(UserRepository userRepository, PasswordEncoder passwordEncoder, EntityManager entityManager,
                       JdbcClient jdbcClient, @Autowired(required = false) FileStorageService fileStorageService,
                       @Autowired(required = false) CrmAccessService crmAccessService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.entityManager = entityManager;
        this.jdbcClient = jdbcClient;
        this.fileStorageService = fileStorageService;
        this.crmAccessService = crmAccessService;
    }

    public List<User> getAllUsers() {
        return userRepository.findAll();
    }

    @Transactional
    public void changePassword(User user, String currentPassword, String newPassword) {
        user = lockCurrentUser(user.getId());
        requireActive(user);
        if (currentPassword == null || !passwordEncoder.matches(currentPassword, user.getPasswordHash()))
            throw new IllegalArgumentException("原密码不正确");
        if (newPassword == null || newPassword.length() < 8 || newPassword.length() > 64
                || newPassword.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72
                || newPassword.isBlank())
            throw new IllegalArgumentException("新密码需为 8～64 位字符，最多 72 字节");
        if (passwordEncoder.matches(newPassword, user.getPasswordHash()))
            throw new IllegalArgumentException("新密码不能与原密码相同");
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepository.save(user);
        disconnectStreamsAfterCommit(user.getId());
    }

    @Transactional
    public CreatedAccount createUser(User admin, String name, String phone, String gender,
                                    String idNumber, String department, String role) {
        if (admin.getRole() != User.Role.ADMIN) throw new IllegalArgumentException("只有管理员可以创建账号");
        return createAccountInternal(name, phone, gender, idNumber, department, role, null, false);
    }

    /** 供「人事与账号」原子入职建号调用：强制校验性别、18 位身份证号与规范部门。 */
    @Transactional
    public CreatedAccount createAccountForOnboarding(String name, String phone, String gender,
                                                     String idNumber, String department, String role,
                                                     String directReviewerId) {
        return createAccountInternal(name, phone, gender, idNumber, department, role, directReviewerId, true);
    }

    private CreatedAccount createAccountInternal(String name, String phone, String gender,
                                                 String idNumber, String department, String role,
                                                 String directReviewerId, boolean requireIdentityDetails) {
        name = validateNewAccountName(name);
        phone = normalizePhone(phone);
        if (userRepository.existsByPhone(phone)) throw new IllegalArgumentException("手机号已被使用");
        gender = validateGender(gender);
        idNumber = validateIdNumber(idNumber);
        if (requireIdentityDetails) {
            if (gender == null) throw new IllegalArgumentException("请选择成员性别");
            if (idNumber == null) throw new IllegalArgumentException("入职建号必须填写 18 位有效身份证号");
        }
        if (idNumber != null && userRepository.existsByIdNumber(idNumber))
            throw new IllegalArgumentException("身份证号已被使用，一个身份证号只能创建一个账号");
        if (department == null || department.trim().isEmpty()) throw new IllegalArgumentException("请填写部门");
        String trimmedDept = department.trim();
        if (trimmedDept.length() > 40) throw new IllegalArgumentException("部门不能超过 40 个字");
        if (requireIdentityDetails && "待分配".equals(trimmedDept)) {
            throw new IllegalArgumentException("入职建号请填写正式归属部门，不能设为「待分配」");
        }
        User.Role r;
        try {
            r = User.Role.valueOf(role.toUpperCase());
        } catch (Exception e) {
            throw new IllegalArgumentException("请选择有效角色");
        }
        if (r == User.Role.ADMIN || r == User.Role.FOUNDER) throw new IllegalArgumentException("不能创建管理员或创始人账号");
        User u = new User();
        u.setId(newInternalId());
        u.setName(name);
        u.setPhone(phone);
        u.setGender(gender);
        u.setIdNumber(idNumber);
        u.setDepartment(trimmedDept);
        u.setRole(r);
        u.setAvatar(name.substring(name.length() - 1));
        u.setColor("blue");
        if (directReviewerId != null && !directReviewerId.isBlank()) {
            User reviewer = userRepository.findById(directReviewerId.trim()).orElse(null);
            if (!eligibleDirectReviewer(u, reviewer)) {
                throw new IllegalArgumentException("请选择符合部门和岗位要求的直属审核人");
            }
            u.setDirectReviewerId(reviewer.getId());
        }
        String temporaryPassword = generatePassword();
        u.setPasswordHash(passwordEncoder.encode(temporaryPassword));
        return new CreatedAccount(userRepository.saveAndFlush(u), temporaryPassword);
    }
    private void requireAccountAdmin(User actor, User target) {
        if (actor.getRole() != User.Role.ADMIN)
            throw new IllegalArgumentException("只有管理员可以维护账号");
        if (target.isGlobal())
            throw new IllegalArgumentException("管理员和创始人账号受保护，不能在此修改");
    }

    @Transactional
    public User updateUser(User actor, String id, String name, String phone, String gender,
                           String idNumber, String department, String role, boolean enabled) {
        return updateUser(actor, id, name, phone, gender, idNumber, department, role, enabled, null);
    }

    @Transactional
    public User updateUser(User actor, String id, String name, String phone, String gender,
                           String idNumber, String department, String role, boolean enabled, String reviewerId) {
        return updateUser(actor, id, name, phone, gender, idNumber, department, role, enabled, reviewerId, false);
    }

    @Transactional
    public User updateUser(User actor, String id, String name, String phone, String gender,
                           String idNumber, String department, String role, boolean enabled, String reviewerId,
                           boolean forceDisable) {
        User target = lockCurrentUser(id);
        requireAccountAdmin(actor, target);
        return applyUserUpdate(target, name, phone, gender, idNumber, department, role, enabled, reviewerId);
    }

    /** 供「人事与账号」中心更新非受保护成员信息（校验调用者权责后调用）。 */
    @Transactional
    public User updateMemberByHr(String id, String name, String phone, String gender,
                                 String idNumber, String department, String role, boolean enabled, String reviewerId) {
        User target = lockCurrentUser(id);
        if (target.isGlobal()) {
            throw new IllegalArgumentException("管理员和创始人账号受保护，不能在此修改");
        }
        return applyUserUpdate(target, name, phone, gender, idNumber, department, role, enabled, reviewerId);
    }

    @Transactional
    public int disableMemberAccount(String id, String successorId) {
        User target = lockCurrentUser(id);
        if (target.isGlobal()) {
            throw new IllegalArgumentException("管理员和创始人账号受保护，不能在此停用");
        }
        target.setEnabled(false);
        target.setAuthVersion(target.getAuthVersion() + 1);
        userRepository.saveAndFlush(target);
        disconnectStreamsAfterCommit(id);
        User successor = successorId == null ? null : userRepository.findById(successorId).orElse(null);
        repairReviewerAssignments(target, successor);
        return crmAccessService == null ? 0 : crmAccessService.revokeAllForOffboard(id);
    }

    private User applyUserUpdate(User target, String name, String phone, String gender,
                                 String idNumber, String department, String role, boolean enabled, String reviewerId) {
        String id = target.getId();
        name = validateName(name);
        phone = normalizePhone(phone);
        if (userRepository.existsByPhoneAndIdNot(phone, id)) throw new IllegalArgumentException("手机号已被使用");
        gender = validateGender(gender);
        idNumber = validateIdNumber(idNumber);
        if (idNumber != null && userRepository.existsByIdNumberAndIdNot(idNumber, id))
            throw new IllegalArgumentException("身份证号已被使用，一个身份证号只能创建一个账号");
        if (department == null || department.isBlank() || department.trim().length() > 40)
            throw new IllegalArgumentException("部门需为 1～40 个字");
        User.Role newRole;
        try { newRole = User.Role.valueOf(role); }
        catch (Exception e) { throw new IllegalArgumentException("请选择有效角色"); }
        if (newRole == User.Role.ADMIN || newRole == User.Role.FOUNDER)
            throw new IllegalArgumentException("不能通过此操作授予管理员或创始人身份");
        boolean disabling = target.isEnabled() && !enabled;
        String trimmedDept = department.trim();
        boolean orgChanged = !trimmedDept.equals(target.getDepartment()) || newRole != target.getRole();
        target.setName(name);
        target.setPhone(phone);
        target.setGender(gender);
        target.setIdNumber(idNumber);
        target.setDepartment(trimmedDept);
        target.setRole(newRole);
        target.setEnabled(enabled);
        if (reviewerId != null) {
            if (reviewerId.isBlank()) {
                target.setDirectReviewerId(null);
            } else {
                User reviewer = userRepository.findById(reviewerId).orElse(null);
                if (!eligibleDirectReviewer(target, reviewer))
                    throw new IllegalArgumentException("请选择符合部门和岗位要求的直属审核人");
                target.setDirectReviewerId(reviewerId);
            }
        } else if (orgChanged && target.getDirectReviewerId() != null && !target.getDirectReviewerId().isBlank()) {
            User existingReviewer = userRepository.findById(target.getDirectReviewerId()).orElse(null);
            if (!eligibleDirectReviewer(target, existingReviewer)) {
                target.setDirectReviewerId(null);
            }
        }
        target.setAvatar(name.substring(name.length() - 1));
        target.setAuthVersion(target.getAuthVersion() + 1);
        User saved = userRepository.saveAndFlush(target);
        if (disabling || orgChanged) {
            disconnectStreamsAfterCommit(id);
            repairReviewerAssignments(target, null);
            if (crmAccessService != null) {
                if (disabling) crmAccessService.revokeAllForOffboard(id);
                else crmAccessService.refreshDepartmentGrants(id);
            }
        }
        return saved;
    }

    private void repairReviewerAssignments(User reviewer, User successor) {
        for (User member : userRepository.findByDirectReviewerId(reviewer.getId())) {
            if (!eligibleDirectReviewer(member, reviewer)) {
                member.setDirectReviewerId(eligibleDirectReviewer(member, successor) ? successor.getId() : null);
            }
        }
    }

    // Each explicit edge moves strictly up the role hierarchy, so it cannot form a cycle.
    static boolean eligibleDirectReviewer(User member, User reviewer) {
        if (reviewer == null || !reviewer.isOrganizationMember() || reviewer.getId().equals(member.getId())) return false;
        return switch (member.getRole()) {
            case EMPLOYEE -> member.getDepartment().equals(reviewer.getDepartment())
                    && (reviewer.getRole() == User.Role.TEAM_LEAD || reviewer.getRole() == User.Role.DEPT_MANAGER);
            case TEAM_LEAD -> member.getDepartment().equals(reviewer.getDepartment()) && reviewer.getRole() == User.Role.DEPT_MANAGER;
            case DEPT_MANAGER -> reviewer.isGlobal();
            default -> false;
        };
    }

    @Transactional
    public User updateAvatar(User user, String avatarData) {
        if (avatarData == null || avatarData.length() > 350000 || !avatarData.matches("^data:image/jpeg;base64,[A-Za-z0-9+/]+={0,2}$"))
            throw new IllegalArgumentException("请选择有效的 JPEG 头像");
        String encoded = avatarData.substring("data:image/jpeg;base64,".length());
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length > 256 * 1024)
                throw new IllegalArgumentException("头像压缩后不能超过 256 KB");
            try (var input = javax.imageio.ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = javax.imageio.ImageIO.getImageReaders(input);
                if (!readers.hasNext()) throw new IllegalArgumentException("请选择有效的 JPEG 头像");
                var reader = readers.next();
                try {
                    reader.setInput(input);
                    if (!"JPEG".equalsIgnoreCase(reader.getFormatName()) || reader.getWidth(0) > 1024 || reader.getHeight(0) > 1024
                            || reader.read(0) == null) throw new IllegalArgumentException("请选择有效的 JPEG 头像");
                } finally { reader.dispose(); }
            }
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("请选择有效的 JPEG 头像");
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().contains("不能超过")) throw e;
            throw new IllegalArgumentException("请选择有效的 JPEG 头像");
        }
        user = lockCurrentUser(user.getId());
        requireActive(user);
        if (fileStorageService != null) {
            String previousKey = user.getAvatarStorageKey();
            try {
                FileStorageService.StoredObject stored = fileStorageService.put(
                        "avatars", user.getId() + ".jpg", "image/jpeg", new ByteArrayInputStream(bytes), bytes.length);
                user.setAvatarStorageKey(stored.storageKey());
                user.setAvatarMime(stored.contentType());
                user.setAvatarSha256(stored.sha256());
                user.setAvatarData(null);
                User saved = userRepository.save(user);
                if (previousKey != null && !previousKey.isBlank() && !previousKey.equals(stored.storageKey())) {
                    fileStorageService.delete(previousKey);
                }
                return saved;
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("头像保存失败，请重试");
            }
        }
        user.setAvatarData(avatarData);
        return userRepository.save(user);
    }

    // Refresh under the row lock even when OSIV has already cached an older User.
    private User lockCurrentUser(String id) {
        User current = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("账号不存在"));
        entityManager.refresh(current, LockModeType.PESSIMISTIC_WRITE);
        return current;
    }

    private void requireActive(User user) {
        if (!user.isOrganizationMember()) throw new IllegalArgumentException("账号已停用或组织归属已变更，请重新登录");
    }

    @Transactional
    public User updateProfile(User user, String name, String gender, String idNumber) {
        name = validateName(name);
        gender = validateGender(gender);
        idNumber = validateIdNumber(idNumber);
        if (gender == null) throw new IllegalArgumentException("请选择有效性别");
        if (idNumber == null) throw new IllegalArgumentException("身份证号需为 18 位有效格式");
        User current = lockCurrentUser(user.getId());
        requireActive(current);
        current.setName(name); current.setGender(gender); current.setIdNumber(idNumber);
        current.setAvatar(name.substring(name.length() - 1));
        return userRepository.save(current);
    }

    private String validateName(String name) {
        if (name == null || name.trim().isEmpty() || name.trim().length() > 30)
            throw new IllegalArgumentException("姓名需为 1～30 个字");
        return name.trim();
    }

    private String validateNewAccountName(String name) {
        String value = validateName(name);
        if (!value.matches("^[\\p{L}\\p{M}]+(?:[ \\u00B7\\u2027.'’\\-][\\p{L}\\p{M}]+)*$"))
            throw new IllegalArgumentException("姓名只能包含中文、英文字母、空格和姓名间隔点，不能包含表情或特殊符号");
        return value;
    }

    private String normalizePhone(String phone) {
        if (phone == null) throw new IllegalArgumentException("请填写手机号");
        String normalized = phone.trim().replaceAll("[\\s()-]", "");
        if (!normalized.matches("^\\+?[0-9]{7,15}$")) throw new IllegalArgumentException("请输入有效手机号");
        return normalized;
    }

    private String validateGender(String gender) {
        if (gender == null || gender.isBlank()) return null;
        String value = gender.trim();
        if (!List.of("男", "女", "其他").contains(value)) throw new IllegalArgumentException("请选择有效性别");
        return value;
    }

    private String validateIdNumber(String idNumber) {
        if (idNumber == null || idNumber.isBlank()) return null;
        String value = idNumber.trim().toUpperCase();
        if (!value.matches("^[0-9]{17}[0-9X]$")) throw new IllegalArgumentException("身份证号需为 18 位有效格式");
        try {
            LocalDate.of(Integer.parseInt(value.substring(6, 10)), Integer.parseInt(value.substring(10, 12)),
                    Integer.parseInt(value.substring(12, 14)));
        } catch (DateTimeException | NumberFormatException e) {
            throw new IllegalArgumentException("身份证号中的出生日期无效");
        }
        return value;
    }

    private String newInternalId() {
        String id;
        do { id = UUID.randomUUID().toString().replace("-", "").substring(0, 30); }
        while (userRepository.existsById(id));
        return id;
    }

    private String generatePassword() {
        char[] password = new char[18];
        password[0] = pick(UPPER);
        password[1] = pick(LOWER);
        password[2] = pick(DIGITS);
        password[3] = pick(SYMBOLS);
        for (int i = 4; i < password.length; i++) password[i] = pick(PASSWORD_CHARS);
        for (int i = password.length - 1; i > 0; i--) {
            int j = RANDOM.nextInt(i + 1);
            char value = password[i]; password[i] = password[j]; password[j] = value;
        }
        return new String(password);
    }

    private char pick(String chars) { return chars.charAt(RANDOM.nextInt(chars.length())); }

    @Transactional
    public void resetPassword(User actor, String id, String password) {
        User target = lockCurrentUser(id);
        requireAccountAdmin(actor, target);
        if (password == null || password.isBlank() || password.length() < 8 || password.length() > 64
                || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72)
            throw new IllegalArgumentException("新密码需为 8～64 位字符，最多 72 字节");
        target.setPasswordHash(passwordEncoder.encode(password));
        target.setAuthVersion(target.getAuthVersion() + 1);
        userRepository.save(target);
        disconnectStreamsAfterCommit(id);
    }

    private void disconnectStreamsAfterCommit(String userId) {
        if (streamRegistry == null || userId == null) return;
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            streamRegistry.disconnectUser(userId);
                        }
                    });
        } else {
            streamRegistry.disconnectUser(userId);
        }
    }

}
