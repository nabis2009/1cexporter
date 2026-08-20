package com.onec.log.server.health;

import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.starter.OnecLogProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.Statement;

/**
 * Health-индикатор ClickHouse на собственном пуле соединений.
 *
 * <p><b>Почему не {@link ClickHouseClient}.</b> Его пулы живут в общей карте, ключеванной парой
 * (URL, база), и создаёт пул первый пришедший — остальные только увеличивают счётчик ссылок и свои
 * настройки не применяют. Индикатор поднимается вместе с контекстом, то есть вполне может опередить
 * экспортёры и оставить им пул со своими параметрами. Ровно этот класс дефектов чинили в #10, так
 * что health не должен его воспроизводить. Плюс конструктор клиента делает
 * {@code CREATE DATABASE IF NOT EXISTS} — проверка живости не имеет права создавать базы.
 *
 * <p>Нормализацию строки подключения при этом забираем с собой: конфигурация приходит в
 * {@code ;}-форме, драйверу нужна другая, и сырая строка в {@code HikariConfig} сломала бы
 * работающие сегодня конфигурации. За это отвечает {@link ClickHouseClient#buildJdbcUrl}.
 */
@Component
@ConditionalOnProperty(prefix = "onec.log.clickhouse", name = "enabled", havingValue = "true")
public class ClickHouseHealthIndicator extends AbstractClientHealthIndicator<HikariDataSource> {

    private static final String SYSTEM_DATABASE = "system";
    private static final int HEALTH_POOL_MAX_SIZE = 2;

    private final OnecLogProperties properties;

    /**
     * Имя базы для детали {@code database}, посчитанное при создании пула.
     *
     * <p>Раньше {@code doHealthCheck} пересобирал строку подключения — вместе с паролем — на каждый
     * цикл только ради этой детали. Строка выводится из конфигурации, которая за время жизни бина не
     * меняется, так что считать её больше одного раза незачем.
     *
     * <p>Пишется и читается одним потоком worker'а ({@code createClient} и {@code doHealthCheck}
     * выполняются в нём же); {@code volatile} — за компанию с полем клиента в базовом классе.
     */
    private volatile String databaseName;

    public ClickHouseHealthIndicator(OnecLogProperties properties) {
        super(properties.getServer().getHealthCheckTimeoutSec(),
                properties.getServer().getHealthRefreshIntervalSec());
        this.properties = properties;
    }

    @Override
    protected HikariDataSource createClient() {
        if (properties.getClickhouse() == null
                || properties.getClickhouse().getUrl() == null
                || properties.getClickhouse().getUrl().trim().isEmpty()) {
            return null;
        }

        String connString = buildConnectionString();
        String database = ClickHouseClient.extractDatabaseName(connString);
        this.databaseName = database;

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(ClickHouseClient.buildJdbcUrl(connString, database));
        config.setPoolName("ClickHouseHealthPool");
        config.setMaximumPoolSize(HEALTH_POOL_MAX_SIZE);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(properties.getServer().getHealthCheckTimeoutSec() * 1000L);
        // Ленивая инициализация без fail-fast: недоступный ClickHouse не должен ронять создание
        // пула — иначе каждый неудачный цикл пересоздавал бы его заново.
        config.setInitializationFailTimeout(-1);

        HikariDataSource dataSource = new HikariDataSource(config);
        log.info("ClickHouse health indicator initialized with database: {}", database);
        return dataSource;
    }

    @Override
    protected Health doHealthCheck(HikariDataSource dataSource) throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
            // Деталь "database" вычисляется из конфигурации, а не спрашивается у драйвера: она
            // должна остаться той же, что отдавал ClickHouseClient.getDatabaseName(). Значение
            // посчитано в createClient — сюда мы попадаем только с созданным им пулом.
            return Health.up()
                    .withDetail("database", databaseName)
                    .build();
        }
    }

    @Override
    protected void closeClient(HikariDataSource dataSource) {
        dataSource.close();
    }

    @Override
    protected String storageName() {
        return "ClickHouse";
    }

    private String buildConnectionString() {
        String connString = properties.getClickhouse().getUrl();
        if (connString == null) connString = "";
        if (!connString.endsWith(";") && !connString.isEmpty()) connString += ";";

        if (properties.getClickhouse().getUsername() != null && !properties.getClickhouse().getUsername().isEmpty())
            connString += "User=" + properties.getClickhouse().getUsername() + ";";
        if (properties.getClickhouse().getPassword() != null && !properties.getClickhouse().getPassword().isEmpty())
            connString += "Password=" + properties.getClickhouse().getPassword() + ";";

        // Раньше здесь стояло сравнение extractDatabaseName(...) == null, а этот метод при
        // отсутствии базы в URL возвращает "default", а не null — ветка была мёртвой, и health
        // молча ходил в рабочую базу вместо системной. hasDatabaseInUrl отвечает ровно на нужный
        // вопрос: указана ли база явно.
        if (!ClickHouseClient.hasDatabaseInUrl(connString)) {
            connString += "Database=" + SYSTEM_DATABASE + ";";
        }

        return connString;
    }
}
