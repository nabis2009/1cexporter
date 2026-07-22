package com.onec.log.converter;

import com.onec.log.model.BracketsNode;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class EventPresentationMapperTest {

    private EventPresentationMapper mapper;

    @BeforeEach
    void setUp() {
        mapper = new EventPresentationMapper();
    }

    @ParameterizedTest
    @CsvSource({
        "U, COMMITTED",
        "C, ROLLED_BACK",
        "R, IN_PROCESS",
        "N, NONE"
    })
    void shouldMapTransactionStatus(String input, TransactionStatus expected) {
        assertEquals(expected, EventPresentationMapper.getTransactionStatus(input));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "X", "unknown", " "})
    void shouldReturnNoneForUnknownTransactionStatus(String input) {
        assertEquals(TransactionStatus.NONE, EventPresentationMapper.getTransactionStatus(input));
    }

    @Test
    void shouldReturnNoneForNullTransactionStatus() {
        assertEquals(TransactionStatus.NONE, EventPresentationMapper.getTransactionStatus(null));
    }

    @ParameterizedTest
    @CsvSource({
        "I, INFORMATION",
        "E, ERROR",
        "W, WARNING",
        "N, NOTE"
    })
    void shouldMapSeverity(String input, Severity expected) {
        assertEquals(expected, EventPresentationMapper.getSeverity(input));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "X", "unknown", " "})
    void shouldReturnNoteForUnknownSeverity(String input) {
        assertEquals(Severity.NOTE, EventPresentationMapper.getSeverity(input));
    }

    @Test
    void shouldReturnNoteForNullSeverity() {
        assertEquals(Severity.NOTE, EventPresentationMapper.getSeverity(null));
    }

    @ParameterizedTest
    @CsvSource({
        "1CV8, Толстый клиент",
        "1CV8C, Тонкий клиент",
        "WebClient, Веб-клиент",
        "Designer, Конфигуратор",
        "BackgroundJob, Фоновое задание",
        "RAS, Сервер администрирования"
    })
    void shouldMapApplicationPresentation(String input, String expected) {
        assertEquals(expected, mapper.getApplicationPresentation(input));
    }

    @Test
    void shouldReturnOriginalForUnknownApplication() {
        assertEquals("UnknownApp", mapper.getApplicationPresentation("UnknownApp"));
    }

    @ParameterizedTest
    @CsvSource({
        "_$Session$_.Start, Сеанс.Начало",
        "_$Session$_.Finish, Сеанс.Завершение",
        "_$Session$_.Authentication, Сеанс.Аутентификация",
        "_$Transaction$_.Begin, Транзакция.Начало",
        "_$Transaction$_.Commit, Транзакция.Фиксация",
        "_$Transaction$_.Rollback, Транзакция.Отмена",
        "_$Data$_.New, Данные.Добавление",
        "_$Data$_.Update, Данные.Изменение",
        "_$Data$_.Delete, Данные.Удаление",
        "_$User$_.New, Пользователи.Добавление",
        "_$Job$_.Start, Фоновое задание.Запуск",
        "_$Job$_.Fail, Фоновое задание.Ошибка выполнения"
    })
    void shouldMapEventPresentation(String input, String expected) {
        assertEquals(expected, mapper.getEventPresentation(input));
    }

    @Test
    void shouldReturnOriginalForUnknownEvent() {
        assertEquals("CustomEvent", mapper.getEventPresentation("CustomEvent"));
    }

    @Test
    void shouldReturnEmptyStringForNullDataNode() {
        assertEquals("", EventPresentationMapper.getData(null));
    }

    @Test
    void shouldReturnEmptyStringForEmptyDataNode() {
        BracketsNode emptyNode = new BracketsNode();
        assertEquals("", EventPresentationMapper.getData(emptyNode));
    }

    @ParameterizedTest(name = "type={0}, value={1} -> {2}")
    @MethodSource("provideSimpleDataTypes")
    void shouldParseSimpleDataTypes(String dataType, String inputValue, String expected) {
        BracketsNode node = new BracketsNode();
        node.addNode(new BracketsNode(dataType));
        node.addNode(new BracketsNode(inputValue));

        assertEquals(expected, EventPresentationMapper.getData(node));
    }

    private static Stream<Arguments> provideSimpleDataTypes() {
        return Stream.of(
            // String type
            Arguments.of("S", "Test String Value", "Test String Value"),
            // Reference type
            Arguments.of("R", "Reference Value", "Reference Value"),
            // Undefined type
            Arguments.of("U", "ignored", ""),
            // Boolean true
            Arguments.of("B", "1", "true"),
            // Boolean false
            Arguments.of("B", "0", "false"),
            // Unknown type
            Arguments.of("X", "ignored", "")
        );
    }

    @Test
    void shouldParseComplexData() {
        BracketsNode node = new BracketsNode();
        node.addNode(new BracketsNode("P"));

        BracketsNode container = new BracketsNode();
        container.addNode(new BracketsNode("2"));

        BracketsNode item1 = new BracketsNode();
        item1.addNode(new BracketsNode("S"));
        item1.addNode(new BracketsNode("First"));
        container.addNode(item1);

        BracketsNode item2 = new BracketsNode();
        item2.addNode(new BracketsNode("S"));
        item2.addNode(new BracketsNode("Second"));
        container.addNode(item2);

        node.addNode(container);

        String result = EventPresentationMapper.getData(node);
        assertTrue(result.contains("Item 1: First"));
        assertTrue(result.contains("Item 2: Second"));
    }

    @Test
    void shouldHandleMaxRecursionDepth() {
        BracketsNode deepNode = createDeeplyNestedStructure(15);

        String result = EventPresentationMapper.getData(deepNode);
        assertTrue(result.contains("[max depth exceeded]"));
    }

    private BracketsNode createDeeplyNestedStructure(int depth) {
        return TestDataFactory.createDeeplyNestedStructure(depth);
    }

    @ParameterizedTest
    @MethodSource("provideInfoBaseEvents")
    void shouldMapInfoBaseEvents(String input, String expected) {
        assertEquals(expected, mapper.getEventPresentation(input));
    }

    private static Stream<Arguments> provideInfoBaseEvents() {
        return Stream.of(
            Arguments.of("_$InfoBase$_.ConfigUpdate", "Информационная база.Изменение конфигурации"),
            Arguments.of("_$InfoBase$_.DBConfigUpdate", "Информационная база.Изменение конфигурации базы данных"),
            Arguments.of("_$InfoBase$_.EventLogReduce", "Информационная база.Сокращение журнала регистрации"),
            Arguments.of("_$InfoBase$_.DumpStart", "Информационная база.Начало выгрузки в файл"),
            Arguments.of("_$InfoBase$_.DumpFinish", "Информационная база.Окончание выгрузки в файл"),
            Arguments.of("_$InfoBase$_.RestoreStart", "Информационная база.Начало загрузки из файла"),
            Arguments.of("_$InfoBase$_.RestoreFinish", "Информационная база.Окончание загрузки из файла")
        );
    }

    @ParameterizedTest
    @MethodSource("provideAccessEvents")
    void shouldMapAccessEvents(String input, String expected) {
        assertEquals(expected, mapper.getEventPresentation(input));
    }

    private static Stream<Arguments> provideAccessEvents() {
        return Stream.of(
            Arguments.of("_$Access$_.Access", "Доступ.Доступ"),
            Arguments.of("_$Access$_.AccessDenied", "Доступ.Отказ в доступе")
        );
    }

    @Test
    void shouldUseCustomMappingsFromConstructor() {
        var customEvents = Map.of("CUSTOM_EVT", "Custom Event Name");
        var customApps = Map.of("CUSTOM_APP", "Custom Application");
        var customMapper = new EventPresentationMapper(customEvents, customApps);

        assertEquals("Custom Event Name", customMapper.getEventPresentation("CUSTOM_EVT"));
        assertEquals("Custom Application", customMapper.getApplicationPresentation("CUSTOM_APP"));
        assertEquals("unknown", customMapper.getEventPresentation("unknown"));
        assertEquals("unknown", customMapper.getApplicationPresentation("unknown"));
    }

    @Test
    void shouldRejectNullEventPresentations() {
        var appPresentations = Map.<String, String>of();
        assertThrows(NullPointerException.class,
                () -> new EventPresentationMapper(null, appPresentations));
    }

    @Test
    void shouldRejectNullApplicationPresentations() {
        var eventPresentations = Map.<String, String>of();
        assertThrows(NullPointerException.class,
                () -> new EventPresentationMapper(eventPresentations, null));
    }

    @Test
    void shouldReturnNullForNullApplicationInput() {
        assertNull(mapper.getApplicationPresentation(null));
    }

    @Test
    void shouldReturnNullForNullEventInput() {
        assertNull(mapper.getEventPresentation(null));
    }
}
