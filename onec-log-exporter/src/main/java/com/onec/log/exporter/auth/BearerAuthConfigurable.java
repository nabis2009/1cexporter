package com.onec.log.exporter.auth;

import org.jetbrains.annotations.Nullable;

public interface BearerAuthConfigurable extends AuthConfigurable {
    void setBearerToken(String bearerToken);

    /**
     * Returns the configured bearer token, or null/blank when none is usable.
     *
     * <p>Exists so {@code AbstractHttpStorage#checkSettings} can reject
     * {@code BEARER} without a usable token at construction time instead of letting every request go
     * out unauthenticated. The three node types already provide it through Lombok.
     */
    @Nullable
    String getBearerToken();
}
