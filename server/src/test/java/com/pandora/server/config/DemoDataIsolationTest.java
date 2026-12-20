package com.pandora.server.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DemoDataIsolationTest {
    @Test
    void disablingDemoDataRemovesBothInitialAndScheduledSeeders() {
        new ApplicationContextRunner().withUserConfiguration(DataSeeder.class, DemoActivitySeeder.class)
            .withPropertyValues("pandora.demo-data.enabled=false").run(context -> {
                assertThat(context).doesNotHaveBean(DataSeeder.class).doesNotHaveBean(DemoActivitySeeder.class);
            });
    }

    @Test
    void bootstrapOnlyCreatesAdminInAnEmptyDatabase() {
        UserRepository users = mock(UserRepository.class);
        var encoder = new BCryptPasswordEncoder();
        var bootstrap = new BootstrapAdmin(users, encoder, "13800138000", "Strong-Initial-Password-123", "", "");
        bootstrap.run(null);
        var saved = org.mockito.ArgumentCaptor.forClass(User.class);
        verify(users).save(saved.capture());
        assertEquals(User.Role.ADMIN, saved.getValue().getRole());
        assertTrue(encoder.matches("Strong-Initial-Password-123", saved.getValue().getPasswordHash()));
        reset(users); when(users.count()).thenReturn(1L);
        bootstrap.run(null); verify(users, never()).save(any());
        when(users.count()).thenReturn(0L);
        assertThrows(IllegalStateException.class, () -> new BootstrapAdmin(users, encoder, "13800138000", "weak", "", "").run(null));
    }

    @Test
    void founderIsOptionalAndValidatedBeforeCreatingEitherAccount() {
        var users = mock(UserRepository.class);
        var encoder = new BCryptPasswordEncoder();
        String password = "Strong-Initial-Password-123";
        for (String[] pair : new String[][]{{"13800138001",""}, {"", password}, {"13800138000",password}}) {
            assertThrows(IllegalStateException.class, () -> new BootstrapAdmin(users, encoder,
                    "13800138000", password, pair[0], pair[1]).run(null));
        }
        verify(users, never()).save(any());
        var bootstrap = new BootstrapAdmin(users, encoder, "13800138000", password, "13800138001", "Founder-Initial-2026!");
        bootstrap.run(null);
        var saved = org.mockito.ArgumentCaptor.forClass(User.class);
        verify(users, times(2)).save(saved.capture());
        assertThat(saved.getAllValues()).extracting(User::getRole).containsExactly(User.Role.ADMIN, User.Role.FOUNDER);
        assertTrue(encoder.matches("Founder-Initial-2026!", saved.getValue().getPasswordHash()));
        when(users.count()).thenReturn(2L);
        bootstrap.run(null);
        verify(users, times(2)).save(any());
    }
}
