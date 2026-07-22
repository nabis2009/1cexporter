package com.onec.log.exporter.auth;

public interface ApiKeyAuthConfigurable extends AuthConfigurable {
    void setId(String id);
    void setApiKey(String apiKey);
}
