package com.onec.log.exporter.spill;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * Структурированное имя файла буфера спилла:
 * {@code spill-<timestampMillis>-<sequence>[-released].jsonl[.tmp]} (#121).
 *
 * <p>Единая точка разбора и сборки имени, а также глоб-шаблонов каталога. Раньше правила были
 * размазаны по пяти разным разборщикам в {@link DiskSpillWriter}, и любой новый признак (как
 * метка {@code -released} в ADR-0008) приходилось протягивать в каждый из них отдельно.
 *
 * @param timestampMillis метка времени создания файла (wall-clock, мс; &ge; 0)
 * @param sequence        порядковый номер файла внутри писателя (&ge; 0)
 * @param released        {@code true}, если переезд в карантин отпустил курсор сессии (ADR-0008)
 * @param temp            {@code true} для временного файла {@code .jsonl.tmp} до атомарной публикации
 */
public record SpillFileName(long timestampMillis, long sequence, boolean released, boolean temp) {

    public static final String PREFIX = "spill-";
    public static final String SUFFIX = ".jsonl";
    public static final String TEMP_SUFFIX = ".tmp";
    public static final String RELEASED_MARKER = "-released";
    public static final String SPILL_FILE_GLOB = PREFIX + "*" + SUFFIX;
    public static final String TEMP_FILE_GLOB = SPILL_FILE_GLOB + TEMP_SUFFIX;

    public SpillFileName {
        if (timestampMillis < 0) {
            throw new IllegalArgumentException("timestampMillis must be >= 0, got: " + timestampMillis);
        }
        if (sequence < 0) {
            throw new IllegalArgumentException("sequence must be >= 0, got: " + sequence);
        }
    }

    /** Создаёт имя нового публикуемого файла спилла ({@code spill-<timestamp>-<sequence>.jsonl}). */
    public static SpillFileName published(long timestampMillis, long sequence) {
        return new SpillFileName(timestampMillis, sequence, false, false);
    }

    /** Проверяет, подходит ли имя файла под глоб опубликованных файлов {@value #SPILL_FILE_GLOB}. */
    public static boolean matchesSpillGlob(Path path) {
        Objects.requireNonNull(path, "path must not be null");
        Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        return name.startsWith(PREFIX) && name.endsWith(SUFFIX);
    }

    /** Проверяет, подходит ли имя файла под глоб временных файлов {@value #TEMP_FILE_GLOB}. */
    public static boolean matchesTempGlob(Path path) {
        Objects.requireNonNull(path, "path must not be null");
        Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        return name.startsWith(PREFIX) && name.endsWith(SUFFIX + TEMP_SUFFIX);
    }

    /** Разбирает имя файла из {@link Path}; для корня без имени файла возвращает {@link Optional#empty()}. */
    public static Optional<SpillFileName> parse(Path path) {
        Objects.requireNonNull(path, "path must not be null");
        Path fileName = path.getFileName();
        return fileName == null ? Optional.empty() : parse(fileName.toString());
    }

    /**
     * Разбирает имя файла по схеме {@code spill-<timestampMillis>-<sequence>[-released].jsonl[.tmp]}.
     *
     * @param fileName имя файла без каталогов
     * @return разобранное имя или {@link Optional#empty()}, если имя не соответствует схеме
     */
    public static Optional<SpillFileName> parse(String fileName) {
        if (fileName == null || !fileName.startsWith(PREFIX)) {
            return Optional.empty();
        }
        int end = fileName.length();
        boolean temp = false;
        if (fileName.endsWith(TEMP_SUFFIX)) {
            temp = true;
            end -= TEMP_SUFFIX.length();
        }
        if (end < PREFIX.length() + SUFFIX.length() || !fileName.startsWith(SUFFIX, end - SUFFIX.length())) {
            return Optional.empty();
        }
        end -= SUFFIX.length();

        boolean released = false;
        if (end >= PREFIX.length() + RELEASED_MARKER.length()
                && fileName.startsWith(RELEASED_MARKER, end - RELEASED_MARKER.length())) {
            released = true;
            end -= RELEASED_MARKER.length();
        }

        String core = fileName.substring(PREFIX.length(), end);
        int dash = core.indexOf('-');
        if (dash <= 0 || dash >= core.length() - 1 || core.indexOf('-', dash + 1) >= 0) {
            return Optional.empty();
        }

        long timestamp = parseNonNegativeLong(core, 0, dash);
        if (timestamp < 0) {
            return Optional.empty();
        }
        long sequence = parseNonNegativeLong(core, dash + 1, core.length());
        if (sequence < 0) {
            return Optional.empty();
        }
        return Optional.of(new SpillFileName(timestamp, sequence, released, temp));
    }

    private static long parseNonNegativeLong(String source, int start, int end) {
        if (start >= end) {
            return -1L;
        }
        for (int i = start; i < end; i++) {
            char c = source.charAt(i);
            if (c < '0' || c > '9') {
                return -1L;
            }
        }
        try {
            return Long.parseLong(source, start, end, 10);
        } catch (NumberFormatException _) {
            return -1L;
        }
    }

    /** Возвращает имя с установленной меткой {@value #RELEASED_MARKER}. */
    public SpillFileName asReleased() {
        return released ? this : new SpillFileName(timestampMillis, sequence, true, temp);
    }

    /** Возвращает временное имя с суффиксом {@value #TEMP_SUFFIX}. */
    public SpillFileName asTemp() {
        return temp ? this : new SpillFileName(timestampMillis, sequence, released, true);
    }

    /**
     * Возвращает имя со сдвинутым на {@code offset} порядковым номером, сохраняя метку времени,
     * признак {@code released} и признак {@code temp}.
     *
     * @throws ArithmeticException      при переполнении {@code long}
     * @throws IllegalArgumentException если новый номер окажется отрицательным
     */
    public SpillFileName withSequenceShifted(long offset) {
        long shifted = Math.addExact(sequence, offset);
        if (shifted < 0) {
            throw new IllegalArgumentException("shifted sequence must be >= 0, got: " + shifted);
        }
        return new SpillFileName(timestampMillis, shifted, released, temp);
    }

    /** Собирает строковое имя файла без каталога. */
    public String toFileName() {
        return PREFIX + timestampMillis + "-" + sequence
                + (released ? RELEASED_MARKER : "")
                + SUFFIX
                + (temp ? TEMP_SUFFIX : "");
    }
}
