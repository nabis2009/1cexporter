package com.onec.log.server.security;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class JsonFileUserDetailsService implements UserDetailsService {

    private final UserCredentialsStore credentialsStore;

    public JsonFileUserDetailsService(UserCredentialsStore credentialsStore) {
        this.credentialsStore = credentialsStore;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        var credentials = credentialsStore.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + username));

        return new User(
                credentials.username(),
                credentials.password(),
                credentials.isEnabled(),
                true,
                true,
                true,
                List.of(new SimpleGrantedAuthority("ROLE_" + credentials.effectiveRole().name()))
        );
    }
}
