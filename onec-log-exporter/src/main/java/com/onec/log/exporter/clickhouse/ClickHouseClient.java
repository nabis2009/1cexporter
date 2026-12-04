package com.onec.log.exporter.clickhouse;

import com.onec.log.core.util.CredentialMasker;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ClickHouseClient implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(ClickHouseClient.class);
    private static final String JDBC_PREFIX = "jdbc:clickhouse://";
    // Order matters: longer explicit-scheme prefixes must precede shorter ones to avoid false prefix matches
    private static final List<String> JDBC_PREFIXES = List.of(
            "jdbc:clickhouse:https://",
            "jdbc:clickhouse:http://",
            JDBC_PREFIX,
            "jdbc:ch:https://",
            "jdbc:ch:http://",
            "jdbc:ch://"
    );
    private static final String DEFAULT_DATABASE = "default";
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private static final Pattern DB_PARAM_EXTRACT_PATTERN = Pattern.compile("(?i)(?:^|[;?&])Database=([^;?&]+)");
    private static final Pattern QUERY_PARAM_PATTERN = Pattern.compile("(?i)[;?&]([^=;?&]+)=([^;?&]*)");
    @SuppressWarnings({"java:S5869", "java:S6353"}) // ASCII-only character class is intentional for SQL identifier safety
    private static final Pattern VALID_DATABASE_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_]([a-zA-Z0-9_.\\-]*[a-zA-Z0-9_])?$");

    private static final ConcurrentMap<String, SharedDataSource> SHARED_POOLS = new ConcurrentHashMap<>();

    private final SharedDataSource sharedDataSource;
    private final String databaseName;
    private final String poolKey;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public record PoolSettings(
            int maxPoolSize,
            int minIdle,
            long connectionTimeoutMs,
            long idleTimeoutMs,
            long maxLifetimeMs,
            long leakDetectionThresholdMs
    ) {
        public static final PoolSettings DEFAULT = new PoolSettings(10, 2, 30_000, 600_000, 1_800_000, 60_000);
    }

    private final PoolSettings poolSettings;
    private final @Nullable MeterRegistry meterRegistry;

    public ClickHouseClient(String connectionString) {
        this(connectionString, PoolSettings.DEFAULT, null);
    }

    public ClickHouseClient(String connectionString, PoolSettings poolSettings) {
        this(connectionString, poolSettings, null);
    }

    public ClickHouseClient(String connectionString, PoolSettings poolSettings,
                            @Nullable MeterRegistry meterRegistry) {
        if (connectionString == null || connectionString.isBlank()) {
            throw new IllegalArgumentException("Connection string is not specified");
        }
        this.poolSettings = poolSettings;
        this.meterRegistry = meterRegistry;

        String trimmedUrl = connectionString.trim();

        boolean isJdbc = detectJdbcPrefix(trimmedUrl) != null;
        boolean hasDbParam = DB_PARAM_EXTRACT_PATTERN.matcher(trimmedUrl).find();

        if (!isJdbc && !hasDbParam) {
            throw new IllegalArgumentException("Invalid connection string format: " + connectionString);
        }

        this.databaseName = extractDatabaseName(trimmedUrl);
        ensureDatabaseExists(trimmedUrl, this.databaseName);

        this.poolKey = buildJdbcUrl(trimmedUrl, this.databaseName);
        this.sharedDataSource = SHARED_POOLS.compute(poolKey, (key, existing) -> {
            if (existing != null && !existing.isClosed()) {
                existing.incrementRefCount();
                logger.debug("Reusing existing pool for database '{}', refCount={}", databaseName, existing.getRefCount());
                return existing;
            }
            logger.info("Initializing new pool for database '{}' with URL: {}", databaseName, maskSecrets(poolKey));
            return new SharedDataSource(createDataSource(poolKey, databaseName));
        });
    }

    private HikariDataSource createDataSource(String jdbcUrl, String dbName) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setMaximumPoolSize(poolSettings.maxPoolSize());
        config.setMinimumIdle(poolSettings.minIdle());
        config.setConnectionTimeout(poolSettings.connectionTimeoutMs());
        config.setIdleTimeout(poolSettings.idleTimeoutMs());
        config.setMaxLifetime(poolSettings.maxLifetimeMs());
        config.setLeakDetectionThreshold(poolSettings.leakDetectionThresholdMs());
        config.setPoolName("ClickHousePool-" + dbName);
        config.setInitializationFailTimeout(10000);
        if (meterRegistry != null) {
            config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(meterRegistry));
        }
        return new HikariDataSource(config);
    }

    /**
     * Подключается к 'default' (или системной базе из URL) и выполняет CREATE DATABASE IF NOT EXISTS.
     */
    private void ensureDatabaseExists(String rawConnectionString, String targetDb) {
        validateDatabaseName(targetDb);
        String bootstrapUrl = buildJdbcUrl(rawConnectionString, DEFAULT_DATABASE);

        try (Connection conn = DriverManager.getConnection(bootstrapUrl);
             Statement stmt = conn.createStatement()) {

            stmt.execute("CREATE DATABASE IF NOT EXISTS `" + targetDb + "`");

        } catch (SQLException e) {
            throw new IllegalStateException(
                String.format("Failed to ensure database '%s' exists using URL '%s'", targetDb, maskSecrets(bootstrapUrl)), e);
        }
    }

    /**
     * Validates a ClickHouse database name.
     *
     * <p>Allowed characters: ASCII letters, digits, underscores, hyphens, and dots.
     * The name must start with a letter, digit, or underscore. All SQL in this project uses
     * backtick or double-quote quoting, so ClickHouse accepts these identifiers without issue.
     *
     * <p>If the 1C infobase name contains characters outside this set (e.g. Cyrillic, spaces),
     * use a template in the configuration to sanitize the database name:
     * {@code onec.log.templates[0].template=my_prefix_[IBNAME]}.
     *
     * @param name the database name to validate
     * @throws IllegalArgumentException if the name is null, blank, or contains invalid characters
     */
    public static void validateDatabaseName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Database name cannot be null or blank");
        }
        if (!VALID_DATABASE_NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException(
                "Invalid database name: " + name +
                ". Only ASCII letters, digits, underscores, hyphens and dots are allowed");
        }
    }

    /**
     * Извлекает имя базы данных из строки подключения.
     * Приоритет: Параметр "Database=" > Путь в URL > "default".
     */
    public static String extractDatabaseName(String connString) {
        if (connString == null) {
            return DEFAULT_DATABASE;
        }
        String normalized = connString.trim();

        String fromParam = extractDatabaseFromParam(normalized);
        if (fromParam != null) {
            return fromParam;
        }

        String fromPath = extractDatabaseFromUrlPath(normalized);
        if (fromPath != null) {
            return fromPath;
        }

        return DEFAULT_DATABASE;
    }

    /**
     * Returns {@code true} if the connection string explicitly contains a database name
     * (either as a {@code Database=} parameter or as a path segment after the host).
     */
    public static boolean hasDatabaseInUrl(String connectionString) {
        if (connectionString == null) {
            return false;
        }
        String normalized = connectionString.trim();
        return extractDatabaseFromParam(normalized) != null
                || extractDatabaseFromUrlPath(normalized) != null;
    }

    private static String extractDatabaseFromParam(String connString) {
        Matcher paramMatcher = DB_PARAM_EXTRACT_PATTERN.matcher(connString);
        if (paramMatcher.find()) {
            String val = paramMatcher.group(1).trim();
            if (!val.isBlank()) {
                return val;
            }
        }
        return null;
    }

    private static String extractDatabaseFromUrlPath(String connString) {
        String prefix = detectJdbcPrefix(connString);
        if (prefix == null) {
            return null;
        }

        String withoutPrefix = connString.substring(prefix.length());
        int firstSlash = withoutPrefix.indexOf('/');
        if (firstSlash == -1) {
            return null;
        }

        String afterSlash = withoutPrefix.substring(firstSlash + 1);
        String db = extractFirstPathSegment(afterSlash).trim();
        return db.isBlank() ? null : db;
    }

    private static String extractFirstPathSegment(String path) {
        int endIdx = findFirstIndexOf(path, '/', '?', ';');
        return endIdx != -1 ? path.substring(0, endIdx) : path;
    }

    private static int findFirstIndexOf(String str, char... chars) {
        int minIdx = -1;
        for (char c : chars) {
            int idx = str.indexOf(c);
            if (idx != -1 && (minIdx == -1 || idx < minIdx)) {
                minIdx = idx;
            }
        }
        return minIdx;
    }

    /**
     * Пересобирает URL, принудительно устанавливая имя базы в путь
     * и преобразуя все параметры в Query формат (?key=val).
     */
    /**
     * Приводит строку подключения к виду, который понимает JDBC-драйвер, и подставляет базу.
     *
     * <p>Конфигурация приходит в {@code ;}-форме ({@code <url>;User=…;Password=…;Database=…;}), а
     * драйверу нужен {@code prefix+host/db?key=val}: разбор {@code ;} против {@code ?},
     * отбрасывание дублирующего {@code Database=} и нормализация backslash-путей в
     * {@code trust_store} живут здесь. Метод статический, потому что этой же нормализацией должен
     * пользоваться health-индикатор, который собственный {@link ClickHouseClient} не создаёт —
     * иначе он либо ломал бы работающие сегодня конфигурации, отдав сырую строку в
     * {@code HikariConfig}, либо завёл бы второй пул в общем {@code SHARED_POOLS}.
     *
     * @param rawUrl   строка подключения в любой из поддерживаемых форм
     * @param targetDb имя базы, которое надо подставить в путь
     * @return JDBC-URL
     */
    public static String buildJdbcUrl(String rawUrl, String targetDb) {
        String cleanUrl = normalizeToJdbcFormat(rawUrl.trim());
        // normalizeToJdbcFormat guarantees a known JDBC prefix
        String prefix = Objects.requireNonNull(detectJdbcPrefix(cleanUrl));
        String withoutPrefix = cleanUrl.substring(prefix.length());

        HostAndRemainder parsed = splitHostAndRemainder(prefix, withoutPrefix);
        String queryParams = extractQueryParams(parsed.remainder);

        return parsed.hostPart + "/" + targetDb + queryParams;
    }

    private static String normalizeToJdbcFormat(String url) {
        if (detectJdbcPrefix(url) != null) {
            return url;
        }
        return JDBC_PREFIX + "localhost:8123/" + url;
    }

    public static String detectJdbcPrefix(String url) {
        Objects.requireNonNull(url, "url must not be null");
        for (String prefix : JDBC_PREFIXES) {
            if (url.startsWith(prefix)) {
                return prefix;
            }
        }
        return null;
    }

    private record HostAndRemainder(String hostPart, String remainder) {}

    private static HostAndRemainder splitHostAndRemainder(String prefix, String withoutPrefix) {
        int firstSlash = withoutPrefix.indexOf('/');
        int paramSepIdx = findParameterSeparatorIndex(withoutPrefix);

        // Only treat '/' as a path separator if it appears before any parameter separator (';' or '?').
        // Otherwise the '/' belongs to a parameter value (e.g. trust_store=/Volumes/...).
        if (firstSlash != -1 && (paramSepIdx == -1 || firstSlash < paramSepIdx)) {
            return new HostAndRemainder(
                prefix + withoutPrefix.substring(0, firstSlash),
                withoutPrefix.substring(firstSlash)
            );
        }

        if (paramSepIdx != -1) {
            return new HostAndRemainder(
                prefix + withoutPrefix.substring(0, paramSepIdx),
                withoutPrefix.substring(paramSepIdx)
            );
        }

        return new HostAndRemainder(prefix + withoutPrefix, "");
    }

    private static int findParameterSeparatorIndex(String str) {
        int questionIdx = str.indexOf('?');
        int semicolonIdx = str.indexOf(';');

        if (questionIdx == -1) return semicolonIdx;
        if (semicolonIdx == -1) return questionIdx;
        return Math.min(questionIdx, semicolonIdx);
    }

    /**
     * Percent-encodes a connection-string value so that neither {@link #QUERY_PARAM_PATTERN} nor the
     * driver's own URI parser can misread it. Lives next to the parser it is the inverse of.
     *
     * <p>Two parsers stand between a configured password and the server. This one splits on
     * {@code ; ? & =} and maps every backslash to {@code /}; the driver then parses the JDBC URL as a
     * URI and percent-decodes each parameter. Measured against
     * {@code com.clickhouse.jdbc.internal.ClickHouseJdbcUrlParser} 0.9.6, unencoded values fail in
     * three distinct ways: {@code #} silently truncates the value <em>and drops every parameter after
     * it</em>; a backslash, a double quote, angle brackets, braces, a pipe, a caret and a backtick are
     * rejected with {@code Invalid URI}; and a raw {@code +} decodes to a space, so the wrong password
     * is sent without any error at all.
     *
     * <p>Hence an allow-list rather than a list of known-bad characters: only RFC 3986 unreserved
     * characters plus {@code /} and {@code :} are emitted verbatim — enough to keep an ordinary
     * truststore path (including a Windows drive letter) readable in logs. Everything else, including
     * every non-ASCII byte, is percent-encoded from its UTF-8 bytes. The driver decodes those back as
     * UTF-8, so a Cyrillic password or path round-trips exactly; emitting the raw bytes as characters
     * instead would produce the mojibake form, which that parser rejects outright.
     *
     * @param value raw credential or path, never {@code null}
     * @return the value with everything outside the safe set percent-encoded
     */
    public static String encodeConnectionStringValue(String value) {
        StringBuilder encoded = new StringBuilder(value.length());
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if (isSafeConnectionStringChar(c)) {
                encoded.append((char) c);
            } else {
                encoded.append('%').append(HEX[c >>> 4]).append(HEX[c & 0x0F]);
            }
        }
        return encoded.toString();
    }

    private static boolean isSafeConnectionStringChar(int c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '-' || c == '_' || c == '.' || c == '~'
                || c == '/' || c == ':';
    }

    private static String extractQueryParams(String remainder) {
        StringBuilder params = new StringBuilder();
        Matcher matcher = QUERY_PARAM_PATTERN.matcher(remainder);

        while (matcher.find()) {
            String key = matcher.group(1).trim();
            String val = matcher.group(2).trim();
            if (key.equalsIgnoreCase("Database")) {
                continue;
            }
            if (!params.isEmpty()) {
                params.append("&");
            }
            // Normalize Windows backslashes to forward slashes in path-like values
            // to prevent URISyntaxException when ClickHouse JDBC driver parses the URL
            String normalizedVal = val.replace('\\', '/');
            params.append(key.toLowerCase(Locale.ROOT)).append("=").append(normalizedVal);
        }

        return params.isEmpty() ? "" : "?" + params;
    }

    /**
     * Redacts credentials before a connection string reaches a log line.
     *
     * <p>Delegates to {@link CredentialMasker} rather than keeping a second regex: this class used to
     * carry its own {@code password|key_store_password} pattern, so the project had two maskers that
     * could — and eventually would — drift apart. The existing tests pin the output, which is what
     * makes the delegation safe to assert rather than assume.
     */
    static String maskSecrets(String url) {
        return CredentialMasker.mask(url);
    }

    /**
     * Closes all shared connection pools. Intended for test cleanup (e.g. {@code @AfterAll})
     * to prevent stale pools pointing to terminated Testcontainers.
     */
    public static void closeAllPools() {
        SHARED_POOLS.keySet().forEach(key -> {
            SharedDataSource ds = SHARED_POOLS.remove(key);
            if (ds != null) {
                ds.close();
            }
        });
    }

    public Connection getConnection() throws SQLException {
        return sharedDataSource.getConnection();
    }

    public void execute(String sql) throws SQLException {
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
        }
    }

    public String getDatabaseName() {
        return databaseName;
    }

    /**
     * Effective HikariCP {@code maximumPoolSize} of the pool this client actually got.
     *
     * <p>Not the same as the {@code PoolSettings} passed to the constructor: pools are shared per
     * {@code (url, database)} and the <em>first</em> client to ask creates one — later clients only
     * bump the ref count, and their settings are ignored. Callers sizing their own concurrency
     * against the pool must therefore read the real number, not the requested one.
     */
    public int getEffectiveMaxPoolSize() {
        return sharedDataSource.getMaxPoolSize();
    }

    /** Number of {@link ClickHouseClient} instances currently sharing this pool. */
    public int getPoolRefCount() {
        return sharedDataSource.getRefCount();
    }

    public boolean isHealthy() {
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("SELECT 1");
            return true;
        } catch (SQLException e) {
            logger.warn("Health check failed for database '{}': {}", databaseName, e.getMessage());
            return false;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (sharedDataSource != null) {
            SHARED_POOLS.compute(poolKey, (key, existing) -> {
                if (existing == null) {
                    return null;
                }
                if (existing.decrementRefCount() <= 0) {
                    logger.info("Closing pool for database '{}', no more references", databaseName);
                    existing.close();
                    return null;
                }
                logger.debug("Decremented refCount for database '{}', refCount={}", databaseName, existing.getRefCount());
                return existing;
            });
        }
    }

    private static class SharedDataSource {
        private final HikariDataSource dataSource;
        private final AtomicInteger refCount = new AtomicInteger(1);

        SharedDataSource(HikariDataSource dataSource) {
            this.dataSource = dataSource;
        }

        Connection getConnection() throws SQLException {
            return dataSource.getConnection();
        }

        void incrementRefCount() {
            refCount.incrementAndGet();
        }

        int decrementRefCount() {
            return refCount.decrementAndGet();
        }

        int getRefCount() {
            return refCount.get();
        }

        int getMaxPoolSize() {
            return dataSource.getMaximumPoolSize();
        }

        boolean isClosed() {
            return dataSource.isClosed();
        }

        void close() {
            if (!dataSource.isClosed()) {
                dataSource.close();
            }
        }
    }
}