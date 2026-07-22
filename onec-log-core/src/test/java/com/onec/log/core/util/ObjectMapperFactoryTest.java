package com.onec.log.core.util;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("ObjectMapperFactory")
class ObjectMapperFactoryTest {

    private JsonMapper mapper;

    @BeforeEach
    void setUp() {
        mapper = ObjectMapperFactory.createDefault();
    }

    @Nested
    @DisplayName("Сериализация LocalDateTime")
    class SerializeLocalDateTime {

        @Test
        @DisplayName("Должен сериализовать LocalDateTime в ISO-8601 формат")
        void shouldSerializeAsIsoFormat() throws JacksonException {
            var wrapper = new DateTimeWrapper(LocalDateTime.of(2024, 6, 15, 10, 0, 0));

            String json = mapper.writeValueAsString(wrapper);

            assertTrue(json.contains("\"2024-06-15T10:00:00\""),
                    "Expected ISO format but got: " + json);
            assertFalse(json.contains("[2024"),
                    "Should not contain array format: " + json);
        }

        @Test
        @DisplayName("Должен сериализовать LocalDateTime с миллисекундами")
        void shouldSerializeWithMilliseconds() throws JacksonException {
            var wrapper = new DateTimeWrapper(LocalDateTime.of(2024, 1, 1, 12, 30, 45, 123_000_000));

            String json = mapper.writeValueAsString(wrapper);

            assertTrue(json.contains("\"2024-01-01T12:30:45.123\""),
                    "Expected ISO format with millis but got: " + json);
        }

        @Test
        @DisplayName("Должен сериализовать null как null")
        void shouldSerializeNullAsNull() throws JacksonException {
            var wrapper = new DateTimeWrapper(null);

            String json = mapper.writeValueAsString(wrapper);

            assertTrue(json.contains("\"dateTime\":null"),
                    "Expected null field but got: " + json);
        }
    }

    @Nested
    @DisplayName("Десериализация LocalDateTime")
    class DeserializeLocalDateTime {

        @Test
        @DisplayName("Должен десериализовать ISO-8601 формат")
        void shouldDeserializeIsoFormat() throws JacksonException {
            String json = """
                    {"dateTime":"2024-06-15T10:00:00"}""";

            DateTimeWrapper result = mapper.readValue(json, DateTimeWrapper.class);

            assertEquals(LocalDateTime.of(2024, 6, 15, 10, 0, 0), result.dateTime());
        }

        @Test
        @DisplayName("Должен десериализовать массивный формат для обратной совместимости")
        void shouldDeserializeArrayFormat() throws JacksonException {
            String json = """
                    {"dateTime":[2024,6,15,10,0,0]}""";

            DateTimeWrapper result = mapper.readValue(json, DateTimeWrapper.class);

            assertEquals(LocalDateTime.of(2024, 6, 15, 10, 0, 0), result.dateTime());
        }

        @Test
        @DisplayName("Должен десериализовать массивный формат с наносекундами")
        void shouldDeserializeArrayFormatWithNanos() throws JacksonException {
            String json = """
                    {"dateTime":[2024,1,1,12,30,45,123000000]}""";

            DateTimeWrapper result = mapper.readValue(json, DateTimeWrapper.class);

            assertEquals(LocalDateTime.of(2024, 1, 1, 12, 30, 45, 123_000_000), result.dateTime());
        }

        @Test
        @DisplayName("Должен десериализовать null")
        void shouldDeserializeNull() throws JacksonException {
            String json = """
                    {"dateTime":null}""";

            DateTimeWrapper result = mapper.readValue(json, DateTimeWrapper.class);

            assertNull(result.dateTime());
        }
    }

    @Nested
    @DisplayName("Обработка неизвестных свойств")
    class UnknownProperties {

        @Test
        @DisplayName("Должен игнорировать неизвестные свойства при десериализации")
        void shouldIgnoreUnknownProperties() throws JacksonException {
            String json = """
                    {"dateTime":"2024-06-15T10:00:00","unknownField":"value","anotherUnknown":42}""";

            DateTimeWrapper result = mapper.readValue(json, DateTimeWrapper.class);

            assertEquals(LocalDateTime.of(2024, 6, 15, 10, 0, 0), result.dateTime());
        }
    }

    @Nested
    @DisplayName("Создание экземпляров")
    class FactoryBehavior {

        @Test
        @DisplayName("Должен создавать новый экземпляр при каждом вызове")
        void shouldCreateNewInstanceEachTime() {
            JsonMapper first = ObjectMapperFactory.createDefault();
            JsonMapper second = ObjectMapperFactory.createDefault();

            assertNotSame(first, second);
        }
    }

    record DateTimeWrapper(LocalDateTime dateTime) {}
}
