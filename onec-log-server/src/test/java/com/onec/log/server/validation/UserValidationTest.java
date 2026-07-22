package com.onec.log.server.validation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("UserValidation")
class UserValidationTest {

    @Nested
    @DisplayName("validateUsername()")
    class ValidateUsername {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   ", "\t", "\n"})
        @DisplayName("should reject null, empty or blank usernames")
        void shouldRejectNullEmptyOrBlankUsernames(String username) {
            String error = UserValidation.validateUsername(username);

            assertThat(error).isNotNull().contains("обязательно");
        }

        @Test
        @DisplayName("should reject username exceeding max length")
        void shouldRejectUsernameTooLong() {
            String longUsername = "a".repeat(UserValidation.MAX_USERNAME_LENGTH + 1);

            String error = UserValidation.validateUsername(longUsername);

            assertThat(error).isNotNull().contains(String.valueOf(UserValidation.MAX_USERNAME_LENGTH));
        }

        @Test
        @DisplayName("should accept username at max length")
        void shouldAcceptUsernameAtMaxLength() {
            String maxUsername = "a".repeat(UserValidation.MAX_USERNAME_LENGTH);

            String error = UserValidation.validateUsername(maxUsername);

            assertThat(error).isNull();
        }

        @ParameterizedTest
        @ValueSource(strings = {"user name", "user@name", "user#name", "user!name", "пользователь", "user/admin"})
        @DisplayName("should reject usernames with invalid characters")
        void shouldRejectUsernamesWithInvalidCharacters(String username) {
            String error = UserValidation.validateUsername(username);

            assertThat(error).isNotNull().contains("латинские буквы");
        }

        @ParameterizedTest
        @ValueSource(strings = {"admin", "user.name", "user-name", "user_name", "User123", "a", "test.user-1_2"})
        @DisplayName("should accept valid usernames")
        void shouldAcceptValidUsernames(String username) {
            String error = UserValidation.validateUsername(username);

            assertThat(error).isNull();
        }
    }

    @Nested
    @DisplayName("validatePassword()")
    class ValidatePassword {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   ", "\t", "\n"})
        @DisplayName("should reject null, empty or blank passwords")
        void shouldRejectNullEmptyOrBlankPasswords(String password) {
            String error = UserValidation.validatePassword(password);

            assertThat(error).isNotNull().contains("обязателен");
        }

        @Test
        @DisplayName("should reject password shorter than minimum length")
        void shouldRejectPasswordTooShort() {
            String shortPassword = "a".repeat(UserValidation.MIN_PASSWORD_LENGTH - 1);

            String error = UserValidation.validatePassword(shortPassword);

            assertThat(error).isNotNull().contains("минимум", String.valueOf(UserValidation.MIN_PASSWORD_LENGTH));
        }

        @Test
        @DisplayName("should accept password at minimum length")
        void shouldAcceptPasswordAtMinLength() {
            String minPassword = "a".repeat(UserValidation.MIN_PASSWORD_LENGTH);

            String error = UserValidation.validatePassword(minPassword);

            assertThat(error).isNull();
        }

        @Test
        @DisplayName("should reject password exceeding max length")
        void shouldRejectPasswordTooLong() {
            String longPassword = "a".repeat(UserValidation.MAX_PASSWORD_LENGTH + 1);

            String error = UserValidation.validatePassword(longPassword);

            assertThat(error).isNotNull().contains(String.valueOf(UserValidation.MAX_PASSWORD_LENGTH));
        }

        @Test
        @DisplayName("should accept password at max length")
        void shouldAcceptPasswordAtMaxLength() {
            String maxPassword = "a".repeat(UserValidation.MAX_PASSWORD_LENGTH);

            String error = UserValidation.validatePassword(maxPassword);

            assertThat(error).isNull();
        }

        @ParameterizedTest
        @ValueSource(strings = {"password", "12345678", "p@$$w0rd!", "пароль1234"})
        @DisplayName("should accept passwords with any characters within length bounds")
        void shouldAcceptPasswordsWithAnyCharacters(String password) {
            String error = UserValidation.validatePassword(password);

            assertThat(error).isNull();
        }
    }

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        @DisplayName("should have reasonable default values")
        void shouldHaveReasonableDefaults() {
            assertThat(UserValidation.MIN_PASSWORD_LENGTH).isPositive();
            assertThat(UserValidation.MAX_PASSWORD_LENGTH).isGreaterThan(UserValidation.MIN_PASSWORD_LENGTH);
            assertThat(UserValidation.MAX_USERNAME_LENGTH).isPositive();
            assertThat(UserValidation.USERNAME_PATTERN).isNotNull();
        }
    }
}
