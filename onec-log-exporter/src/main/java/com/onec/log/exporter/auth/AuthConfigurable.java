package com.onec.log.exporter.auth;

public interface AuthConfigurable {
    void setAuthenticationType(AuthenticationType authenticationType);
    void setUserName(String userName);
    void setPassword(String password);
}
