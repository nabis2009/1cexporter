package com.onec.log.cli.commands;

/**
 * SSL/TLS options for a CLI storage writer (GitLab #156).
 */
record SslOptions(boolean insecure, String truststorePath, String truststorePassword) {

    static final SslOptions DEFAULT = new SslOptions(false, null, null);

    static SslOptions insecureOnly(boolean insecure) {
        return new SslOptions(insecure, null, null);
    }
}
