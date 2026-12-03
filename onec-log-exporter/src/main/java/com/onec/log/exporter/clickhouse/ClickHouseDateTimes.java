package com.onec.log.exporter.clickhouse;

import org.jetbrains.annotations.Nullable;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * Граница между {@link LocalDateTime} журнала 1С и колонками {@code DateTime64(6, 'UTC')}.
 *
 * <p>{@code EventLogItem.dateTime} — «стенные часы» информационной базы: 1С пишет в журнал местное
 * время без смещения, и ровно эти цифры должны попасть в ClickHouse и вернуться обратно. Схема
 * (см. {@link ClickHouseSchemaManager}) объявляет колонки с таймзоной {@code 'UTC'}, поэтому
 * договор простой: <em>стенные часы события интерпретируются как UTC</em>. Таймзона JVM в этот
 * договор не входит вообще.
 *
 * <p>Явное смещение здесь, а не {@code setObject(LocalDateTime)}, потому что драйвер трактует
 * «время без зоны» по-разному от версии к версии. Замерено на живом контейнере:
 * {@code clickhouse-jdbc 0.9.6} писал {@code LocalDateTime} посимвольно, а начиная с {@code 0.9.7}
 * (проверено на 0.9.9 и 0.10.0) он считает его локальным временем JVM, переводит в момент времени
 * и уже момент кладёт в таймзону колонки — событие 10:00, записанное под {@code Asia/Kolkata}
 * (+05:30), оказывалось в базе как 04:30. {@link OffsetDateTime} с явным {@link ZoneOffset#UTC}
 * даёт одинаковый результат на всех трёх версиях, потому что переводить драйверу уже нечего.
 *
 * <p>Второй разобранный вариант — задать таймзону в JDBC-URL или в настройках клиента — отклонён:
 * он оставляет договор в строке подключения, которую разворачивание вправе переписать, и молча
 * ломается ровно там, где сегодня и сломалось. Явное смещение в коде, наоборот, снимает зависимость
 * и от таймзоны JVM, и от сессионной таймзоны соединения: драйверу передаётся момент времени, а не
 * то, что ему предстоит истолковать.
 *
 * <p>Сдвиг был именно на записи, а чтение возвращало то, что лежит в базе. Из-за этого дефект и не
 * ловился счётчиком: границы диапазона в {@code WHERE} уезжали ровно так же, как значения, —
 * выборка возвращала правильные строки с неправильными временами. Поэтому чтение тоже приведено к
 * явному UTC: контракт держится с обеих сторон, а не полагается на то, что драйвер и дальше будет
 * читать так же, как сегодня.
 *
 * <p>См. issue #71.
 */
final class ClickHouseDateTimes {

    private ClickHouseDateTimes() {
    }

    /**
     * Готовит время события к передаче в {@code PreparedStatement}.
     *
     * @param wallClock стенные часы события, допускается {@code null}
     * @return то же время с явным смещением UTC, либо {@code null}
     */
    static @Nullable OffsetDateTime toColumnValue(@Nullable LocalDateTime wallClock) {
        return wallClock != null ? wallClock.atOffset(ZoneOffset.UTC) : null;
    }

    /**
     * Читает колонку {@code DateTime64(6, 'UTC')} как стенные часы события.
     *
     * @param rs     результат запроса, спозиционированный на строке
     * @param column имя колонки
     * @return время события без зоны, либо {@code null}, если в колонке {@code NULL}
     * @throws SQLException если драйвер не смог прочитать колонку
     */
    static @Nullable LocalDateTime fromColumn(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value != null ? value.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime() : null;
    }
}
