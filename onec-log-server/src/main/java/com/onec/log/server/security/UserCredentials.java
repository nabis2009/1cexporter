package com.onec.log.server.security;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record UserCredentials(
        @JsonProperty("username") String username,
        @JsonProperty("password") String password,
        @JsonProperty("role") UserRole role,
        @JsonProperty("enabled") Boolean enabled) {

    public UserCredentials(String username, String password) {
        this(username, password, UserRole.USER, true);
    }

    public boolean isEnabled() {
        return enabled == null || enabled;
    }

    public UserRole effectiveRole() {
        return role == null ? UserRole.USER : role;
    }

    public static UserCredentials defaultAdmin(String encodedPassword) {
        return new UserCredentials("admin", encodedPassword, UserRole.ADMIN, true);
    }

    @Override
    public String toString() {
        return "UserCredentials[username=" + username + ", role=" + role + ", enabled=" + enabled + "]";
    }
}
