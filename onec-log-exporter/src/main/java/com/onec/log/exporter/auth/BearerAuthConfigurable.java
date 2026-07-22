package com.onec.log.exporter.auth;

public interface BearerAuthConfigurable extends AuthConfigurable {
    void setBearerToken(String bearerToken);
}
