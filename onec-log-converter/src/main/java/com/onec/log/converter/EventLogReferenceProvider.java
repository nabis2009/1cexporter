package com.onec.log.converter;

import com.onec.log.core.CancellationToken;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * SPI для резолюции идентификаторов из .lgf-файла в человекочитаемые значения.
 *
 * <p>1C хранит события в .lgp файлах с числовыми идентификаторами (users, computers, metadata),
 * а соответствия ID → Name хранятся в .lgf файлах. Этот интерфейс инкапсулирует логику
 * резолюции этих референсов.
 *
 * <p>Реализации должны быть thread-safe и эффективно кешировать результаты, так как
 * один и тот же ID может встречаться в тысячах событий.
 *
 * <h2>Контракт для реализаций:</h2>
 * <ul>
 *   <li>Все методы должны быть thread-safe</li>
 *   <li>При {@code id <= 0} методы возвращают пустой результат (пустая строка или empty {@link ReferencedObject})</li>
 *   <li>Token никогда не должен быть null — используйте {@link CancellationToken#NONE} для операций без отмены</li>
 *   <li>Реализации должны проверять {@link CancellationToken#isCancellationRequested()} в длительных операциях</li>
 *   <li>При отмене реализация может вернуть пустой результат, не дочитав: конвертер ответы, полученные
 *       после отмены, не использует — события из них он не собирает, и следующая сессия перечитывает
 *       его (#148)</li>
 *   <li>Ссылки нет в источнике — это пустой результат, а не исключение. Исключение реализации — сбой
 *       разрешения ссылок, а не битое событие: конвертер бросает
 *       {@link com.onec.log.core.exception.ReferenceResolutionException}, сессия отказывает, следующая
 *       перечитывает событие (ADR-0017)</li>
 * </ul>
 */
public interface EventLogReferenceProvider {

    /**
     * Резолвит ID пользователя в UUID и имя.
     *
     * @param id числовой идентификатор пользователя из события (должен быть положительным)
     * @param token токен для проверки отмены операции, не null
     * @return {@link ReferencedObject} с UUID и именем пользователя, никогда не null
     * @throws IllegalArgumentException если token == null
     */
    @NotNull
    ReferencedObject resolveUser(int id, @NotNull CancellationToken token);

    /**
     * Резолвит ID компьютера в имя хоста.
     *
     * @param id числовой идентификатор компьютера (должен быть положительным)
     * @param token токен для проверки отмены, не null
     * @return имя компьютера или пустая строка, если ID &lt;= 0 или не найден
     * @throws IllegalArgumentException если token == null
     */
    @NotNull
    String resolveComputer(int id, @NotNull CancellationToken token);

    /**
     * Резолвит ID приложения в его тип (1CV8, WebClient, Designer и т.д.).
     *
     * @param id числовой идентификатор приложения (должен быть положительным)
     * @param token токен для проверки отмены, не null
     * @return тип приложения или пустая строка, если ID &lt;= 0 или не найден
     * @throws IllegalArgumentException если token == null
     */
    @NotNull
    String resolveApplication(int id, @NotNull CancellationToken token);

    /**
     * Резолвит ID события в его символическое имя (_$Session$_.Start и т.д.).
     *
     * @param id числовой идентификатор типа события (должен быть положительным)
     * @param token токен для проверки отмены, не null
     * @return символическое имя события или пустая строка, если ID &lt;= 0 или не найден
     * @throws IllegalArgumentException если token == null
     */
    @NotNull
    String resolveEvent(int id, @NotNull CancellationToken token);

    /**
     * Резолвит ID метаданных (объект конфигурации) в UUID и имя.
     *
     * @param id числовой идентификатор метаданных (должен быть положительным)
     * @param token токен для проверки отмены, не null
     * @return {@link ReferencedObject} с UUID и именем метаданных, никогда не null
     * @throws IllegalArgumentException если token == null
     */
    @NotNull
    ReferencedObject resolveMetadata(int id, @NotNull CancellationToken token);

    /**
     * Резолвит ID сервера в его имя.
     *
     * @param id числовой идентификатор сервера (должен быть положительным)
     * @param token токен для проверки отмены, не null
     * @return имя сервера или пустая строка, если ID &lt;= 0 или не найден
     * @throws IllegalArgumentException если token == null
     */
    @NotNull
    String resolveServer(int id, @NotNull CancellationToken token);

    /**
     * Резолвит ID основного порта в строковое представление.
     *
     * @param id числовой идентификатор порта (должен быть положительным)
     * @param token токен для проверки отмены, не null
     * @return номер порта как строка или пустая строка, если ID &lt;= 0 или не найден
     * @throws IllegalArgumentException если token == null
     */
    @NotNull
    String resolveMainPort(int id, @NotNull CancellationToken token);

    /**
     * Резолвит ID дополнительного порта в строковое представление.
     *
     * @param id числовой идентификатор порта (должен быть положительным)
     * @param token токен для проверки отмены, не null
     * @return номер порта как строка или пустая строка, если ID &lt;= 0 или не найден
     * @throws IllegalArgumentException если token == null
     */
    @NotNull
    String resolveAddPort(int id, @NotNull CancellationToken token);

    default @Nullable ReferencedObject tryCachedUser(int id) { return null; }
    default @Nullable String tryCachedComputer(int id) { return null; }
    default @Nullable String tryCachedApplication(int id) { return null; }
    default @Nullable String tryCachedEvent(int id) { return null; }
    default @Nullable ReferencedObject tryCachedMetadata(int id) { return null; }
    default @Nullable String tryCachedServer(int id) { return null; }
    default @Nullable String tryCachedMainPort(int id) { return null; }
    default @Nullable String tryCachedAddPort(int id) { return null; }
}
