package com.onec.log.server.validation;

import java.util.regex.Pattern;

public final class UserValidation {

    public static final int MIN_PASSWORD_LENGTH = 4;
    public static final int MAX_PASSWORD_LENGTH = 128;
    public static final int MAX_USERNAME_LENGTH = 64;
    public static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]+$");

    private UserValidation() {}

    public static String validateUsername(String username) {
        if (username == null || username.isBlank()) {
            return "Имя пользователя обязательно";
        }
        if (username.length() > MAX_USERNAME_LENGTH) {
            return "Имя пользователя не должно превышать " + MAX_USERNAME_LENGTH + " символов";
        }
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            return "Имя пользователя может содержать только латинские буквы, цифры, точку, дефис и подчёркивание";
        }
        return null;
    }

    public static String validatePassword(String password) {
        if (password == null || password.isBlank()) {
            return "Пароль обязателен";
        }
        if (password.length() < MIN_PASSWORD_LENGTH) {
            return "Пароль должен содержать минимум " + MIN_PASSWORD_LENGTH + " символа";
        }
        if (password.length() > MAX_PASSWORD_LENGTH) {
            return "Пароль не должен превышать " + MAX_PASSWORD_LENGTH + " символов";
        }
        return null;
    }
}
