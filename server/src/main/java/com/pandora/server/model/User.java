package com.pandora.server.model;

import jakarta.persistence.*;

@Entity
@Table(name = "users")
public class User {
    @Id
    private String id;
    @Column(nullable = false)
    private String name;
    @Column(unique = true, length = 20)
    private String phone;
    @Column(length = 8)
    private String gender;
    @Column(name = "id_number", length = 18, unique = true)
    private String idNumber;
    @Column(nullable = false)
    private String department;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Role role;
    private String avatar;
    @Lob
    @Column(name = "avatar_data")
    private String avatarData;
    @Column(name = "avatar_storage_key", length = 255)
    private String avatarStorageKey;
    @Column(name = "avatar_mime", length = 64)
    private String avatarMime;
    @Column(name = "avatar_sha256", length = 64)
    private String avatarSha256;
    private String color;
    @Column(name = "password_hash", nullable = false)
    private String passwordHash;
    @Column(name = "created_at", insertable = false, updatable = false)
    private java.time.LocalDateTime createdAt;

    @Column(nullable = false)
    private boolean enabled = true;
    @Column(name = "auth_version", nullable = false)
    private long authVersion = 0;

    @Column(name = "direct_reviewer_id", length = 30)
    private String directReviewerId;

    public String getDirectReviewerId() { return directReviewerId; }
    public void setDirectReviewerId(String id) { directReviewerId = id; }

    public boolean isEnabled() { return enabled; }
    public boolean isOrganizationMember() {
        return enabled && department != null && !department.isBlank() && !"待分配".equals(department);
    }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public long getAuthVersion() { return authVersion; }
    public void setAuthVersion(long authVersion) { this.authVersion = authVersion; }

    public enum Role {
        ADMIN, FOUNDER, SHAREHOLDER, PARTNER, OPERATIONS_PARTNER, RESOURCE_PARTNER, DEPT_MANAGER, TEAM_LEAD, EMPLOYEE
    }

    public boolean isManager() {
        return role == Role.ADMIN || role == Role.FOUNDER || role == Role.DEPT_MANAGER || role == Role.TEAM_LEAD;
    }

    public boolean isGlobal() {
        return role == Role.ADMIN || role == Role.FOUNDER;
    }

    public boolean isShareholder() {
        return role == Role.SHAREHOLDER;
    }

    public boolean isPartner() {
        return role == Role.PARTNER || role == Role.OPERATIONS_PARTNER || role == Role.RESOURCE_PARTNER;
    }

    public boolean isOperationsPartner() {
        return role == Role.OPERATIONS_PARTNER;
    }

    public boolean isResourcePartner() {
        return role == Role.RESOURCE_PARTNER;
    }

    /** 资料是否完善（手机号、姓名、性别、身份证号、部门均已填写） */
    public boolean isProfileComplete() {
        return phone != null && !phone.isBlank()
            && name != null && !name.isBlank()
            && gender != null && !gender.isBlank()
            && idNumber != null && !idNumber.isBlank()
            && department != null && !department.isBlank()
            && !"待分配".equals(department);
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getPhone() { return phone; }
    public void setPhone(String phone) { this.phone = phone; }
    public String getGender() { return gender; }
    public void setGender(String gender) { this.gender = gender; }
    public String getIdNumber() { return idNumber; }
    public void setIdNumber(String idNumber) { this.idNumber = idNumber; }
    public String getDepartment() { return department; }
    public void setDepartment(String department) { this.department = department; }
    public Role getRole() { return role; }
    public void setRole(Role role) { this.role = role; }
    public String getAvatar() { return avatar; }
    public void setAvatar(String avatar) { this.avatar = avatar; }
    public String getAvatarData() { return avatarData; }
    public void setAvatarData(String avatarData) { this.avatarData = avatarData; }
    public String getAvatarStorageKey() { return avatarStorageKey; }
    public void setAvatarStorageKey(String avatarStorageKey) { this.avatarStorageKey = avatarStorageKey; }
    public String getAvatarMime() { return avatarMime; }
    public void setAvatarMime(String avatarMime) { this.avatarMime = avatarMime; }
    public String getAvatarSha256() { return avatarSha256; }
    public void setAvatarSha256(String avatarSha256) { this.avatarSha256 = avatarSha256; }
    public String getColor() { return color; }
    public void setColor(String color) { this.color = color; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public java.time.LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(java.time.LocalDateTime createdAt) { this.createdAt = createdAt; }
}
