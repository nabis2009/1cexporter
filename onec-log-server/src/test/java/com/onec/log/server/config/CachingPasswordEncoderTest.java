package com.onec.log.server.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CachingPasswordEncoderTest {

    private PasswordEncoder delegate;
    private CachingPasswordEncoder encoder;

    @BeforeEach
    void setUp() {
        delegate = mock(PasswordEncoder.class);
        encoder = new CachingPasswordEncoder(delegate);
    }

    @Test
    void encodeDelegatesToWrapped() {
        when(delegate.encode("password")).thenReturn("encoded");

        String result = encoder.encode("password");

        assertEquals("encoded", result);
        verify(delegate).encode("password");
    }

    @Test
    void matchesCachesPositiveResult() {
        when(delegate.matches("pass", "$2a$12$hash")).thenReturn(true);

        assertTrue(encoder.matches("pass", "$2a$12$hash"));
        assertTrue(encoder.matches("pass", "$2a$12$hash"));

        verify(delegate, times(1)).matches("pass", "$2a$12$hash");
    }

    @Test
    void matchesDoesNotCacheNegativeResult() {
        when(delegate.matches("wrong", "$2a$12$hash")).thenReturn(false);

        assertFalse(encoder.matches("wrong", "$2a$12$hash"));
        assertFalse(encoder.matches("wrong", "$2a$12$hash"));

        verify(delegate, times(2)).matches("wrong", "$2a$12$hash");
    }

    @Test
    void differentPasswordsUseDifferentCacheEntries() {
        when(delegate.matches(eq("pass1"), any())).thenReturn(true);
        when(delegate.matches(eq("pass2"), any())).thenReturn(false);

        assertTrue(encoder.matches("pass1", "$2a$12$hash"));
        assertFalse(encoder.matches("pass2", "$2a$12$hash"));

        verify(delegate).matches("pass1", "$2a$12$hash");
        verify(delegate).matches("pass2", "$2a$12$hash");
    }

    @Test
    void differentEncodedPasswordsUseDifferentCacheEntries() {
        when(delegate.matches("pass", "$2a$12$hashA")).thenReturn(true);
        when(delegate.matches("pass", "$2a$12$hashB")).thenReturn(false);

        assertTrue(encoder.matches("pass", "$2a$12$hashA"));
        assertFalse(encoder.matches("pass", "$2a$12$hashB"));

        verify(delegate).matches("pass", "$2a$12$hashA");
        verify(delegate).matches("pass", "$2a$12$hashB");
    }
}
