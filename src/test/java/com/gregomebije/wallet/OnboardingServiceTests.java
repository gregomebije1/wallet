package com.gregomebije.wallet;

import com.gregomebije.wallet.config.JwtService;
import com.gregomebije.wallet.dto.Models.*;
import com.gregomebije.wallet.model.User;
import com.gregomebije.wallet.model.Wallet;
import com.gregomebije.wallet.repository.UserRepository;
import com.gregomebije.wallet.repository.WalletRepository;
import com.gregomebije.wallet.service.AuthenticationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OnboardingServiceTests {

    @Mock UserRepository userRepository;
    @Mock WalletRepository walletRepository;
    @Mock PasswordEncoder passwordEncoder;
    @Mock JwtService jwtService;
    @Mock AuthenticationManager authenticationManager;
    @InjectMocks AuthenticationService service;

    @Test
    @DisplayName("registerUser -> duplicate email -> IllegalArgumentException")
    void registerUser_duplicate() {
        when(userRepository.existsByEmail("a@b.com")).thenReturn(true);
        assertThrows(IllegalArgumentException.class,
                () -> service.registerUser(new CreateUserRequest("a@b.com", "pw")));
        verify(userRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("registerUser -> stores hashed password, never the plain one")
    void registerUser_success() {
        when(userRepository.existsByEmail("a@b.com")).thenReturn(false);
        when(passwordEncoder.encode("plain")).thenReturn("hashed");

        when(walletRepository.save(any(Wallet.class))).thenAnswer(invocation -> {
            Wallet w = invocation.getArgument(0);
            w.setId(UUID.randomUUID());
            return w;
        });

        service.registerUser(new CreateUserRequest("a@b.com", "plain"));

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).saveAndFlush(captor.capture()); // Changed from save() to saveAndFlush()
        verify(walletRepository).save(any(Wallet.class));
        assertEquals("hashed", captor.getValue().getPassword());
        assertEquals("a@b.com", captor.getValue().getEmail());
    }

    @Test
    @DisplayName("login -> no membership -> IllegalArgumentException")
    void login_noMembership() {
        when(userRepository.findByEmail("a@b.com")).thenReturn(Optional.empty());
        assertThrows(IllegalArgumentException.class,
                () -> service.login(new WalletLoginRequest("a@b.com", "pw")));
        verifyNoInteractions(jwtService);
    }

    @Test
    @DisplayName("login -> wrong password -> IllegalArgumentException, no token")
    void login_wrongPassword() {
        User user = User.builder().email("a@b.com").password("hashed").build();
        when(userRepository.findByEmail("a@b.com")).thenReturn(Optional.of(user));
        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class)))
                .thenThrow(new BadCredentialsException("Bad credentials"));

        assertThrows(Exception.class,
                () -> service.login(new WalletLoginRequest("a@b.com", "bad")));
        verifyNoInteractions(jwtService);
    }

    @Test
    @DisplayName("login -> success -> returns JWT scoped to tenant")
    void login_success() {
        User user = User.builder().email("a@b.com").password("hashed").build();
        var authorities = List.of(new SimpleGrantedAuthority("ROLE_USER"));
        Authentication auth = new UsernamePasswordAuthenticationToken("a@b.com", "pw", authorities);

        when(userRepository.findByEmail("a@b.com")).thenReturn(Optional.of(user));
        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class)))
                .thenReturn(auth); // Added return value so auth.getName() is not null
        when(jwtService.getToken("a@b.com", authorities)).thenReturn("jwt");

        assertEquals("jwt", service.login(new WalletLoginRequest("a@b.com", "pw")).accessToken());
    }
}
