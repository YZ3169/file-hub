package com.yuzhuo.filehub.auth;

import com.yuzhuo.filehub.entity.UserAccount;
import com.yuzhuo.filehub.mapper.UserAccountMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminBootstrapTest {

    @Test
    void promotesConfiguredAdminAndDemotesOtherAdmins() {
        UserAccountMapper userMapper = mock(UserAccountMapper.class);
        TokenService tokenService = mock(TokenService.class);
        PasswordEncoder encoder = new BCryptPasswordEncoder();
        AuthProperties props = new AuthProperties();
        props.setAdminUsername("aaa");
        props.setAdminPassword("12345678");

        UserAccount target = new UserAccount();
        target.setId(6L);
        target.setUsername("aaa");
        target.setRole(UserAccount.ROLE_USER);
        target.setEnabled(1);

        UserAccount oldAdmin = new UserAccount();
        oldAdmin.setId(1L);
        oldAdmin.setUsername("admin");
        oldAdmin.setRole(UserAccount.ROLE_ADMIN);
        oldAdmin.setEnabled(1);

        when(userMapper.findByUsername("aaa")).thenReturn(target);
        when(userMapper.findAdmins()).thenReturn(List.of(oldAdmin, target));

        new AdminBootstrap(userMapper, encoder, props, tokenService).run(new DefaultApplicationArguments());

        assertEquals(UserAccount.ROLE_ADMIN, target.getRole());
        assertEquals(UserAccount.ROLE_USER, oldAdmin.getRole());
        verify(userMapper).updateById(target);
        verify(userMapper).updateById(oldAdmin);
        verify(tokenService).revokeAllForUser(1L);
        verify(tokenService, never()).revokeAllForUser(6L);
    }

    @Test
    void skipsWhenPasswordNotConfigured() {
        UserAccountMapper userMapper = mock(UserAccountMapper.class);
        TokenService tokenService = mock(TokenService.class);
        AuthProperties props = new AuthProperties();
        props.setAdminUsername("aaa");
        props.setAdminPassword("");

        new AdminBootstrap(userMapper, new BCryptPasswordEncoder(), props, tokenService)
                .run(new DefaultApplicationArguments());

        verify(userMapper, never()).findByUsername(any());
        verify(userMapper, never()).findAdmins();
    }
}
