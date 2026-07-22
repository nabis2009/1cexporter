package com.onec.log.cli.commands;

sealed interface ResolvedAuth {
    record None() implements ResolvedAuth {}
    record Basic(String userName, String password) implements ResolvedAuth {}
    record ApiKey(String id, String apiKey) implements ResolvedAuth {}
    record Bearer(String token) implements ResolvedAuth {}

    static ResolvedAuth resolve(String apiKey, String bearerToken, String user, String password) {
        if (!CliStringUtils.isBlank(apiKey)) {
            if (apiKey.contains(":")) {
                String[] parts = apiKey.split(":", 2);
                return new ApiKey(parts[0], parts[1]);
            }
            return new ApiKey("", apiKey);
        }
        if (!CliStringUtils.isBlank(bearerToken)) {
            return new Bearer(bearerToken);
        }
        if (!CliStringUtils.isBlank(user)) {
            return new Basic(user, password != null ? password : "");
        }
        return new None();
    }
}
