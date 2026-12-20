package com.pandora.server.config;

import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Explicit first-deployment bootstrap; never overwrites an existing account. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(name = "pandora.bootstrap.enabled", havingValue = "true")
public class BootstrapAdmin implements ApplicationRunner {
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final String phone, password, founderPhone, founderPassword;

    public BootstrapAdmin(UserRepository users, PasswordEncoder encoder,
            @Value("${pandora.bootstrap.phone:}") String phone,
            @Value("${pandora.bootstrap.password:}") String password,
            @Value("${pandora.bootstrap.founder-phone:}") String founderPhone,
            @Value("${pandora.bootstrap.founder-password:}") String founderPassword) {
        this.users = users; this.encoder = encoder; this.phone = phone; this.password = password;
        this.founderPhone = founderPhone; this.founderPassword = founderPassword;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (users.count() != 0) return;
        boolean withFounder = !founderPhone.isEmpty() || !founderPassword.isEmpty();
        validate(phone, password, "管理员");
        if (withFounder) {
            validate(founderPhone, founderPassword, "创始人");
            if (phone.equals(founderPhone)) throw new IllegalStateException("管理员和创始人需使用不同手机号");
        }
        create(User.Role.ADMIN, "系统管理员", "管", phone, password);
        if (withFounder) create(User.Role.FOUNDER, "创始人", "创", founderPhone, founderPassword);
    }

    private void validate(String phone, String password, String role) {
        if (!phone.matches("^\\+?[0-9]{7,15}$") || password.length() < 12 || password.length() > 64
                || password.getBytes(StandardCharsets.UTF_8).length > 72 || password.isBlank())
            throw new IllegalStateException("首次初始化需配置" + role + "手机号及 12～64 位强密码");
    }

    private void create(User.Role role, String name, String avatar, String phone, String password) {
        User u = new User();
        u.setId(UUID.randomUUID().toString().replace("-", "").substring(0, 30));
        u.setName(name); u.setPhone(phone); u.setRole(role);
        u.setDepartment("管理中心"); u.setAvatar(avatar); u.setColor("gray");
        u.setPasswordHash(encoder.encode(password));
        users.save(u);
    }
}
