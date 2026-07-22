package com.onec.log.cli.commands;

final class CliStringUtils {

    private CliStringUtils() {}

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
