package com.onec.log.starter;

import com.onec.log.exporter.clickhouse.ClickHouseClient;
import com.onec.log.testkit.TestContainerImages;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gate test for the connection-string encoding: proves against a real server that a password made of
 * connection-string delimiters actually authenticates.
 *
 * <p>The scheme was chosen from this test's evidence, not the other way round. Probing every
 * candidate encoding against ClickHouse 23.8 showed:
 * <ul>
 *   <li>backslash escaping (used until 2.9 by {@code ClickHouseStorageFactoryBean}) — rejected with
 *       {@code Not a valid URL ... password=p/&a\=s}: the driver had already replaced the backslash
 *       with a slash;</li>
 *   <li>encoding only {@code ; = ?} (used until 2.9 by {@code DynamicStorageFactory}) —
 *       {@code AUTHENTICATION_FAILED}, because {@code %} and {@code +} were left raw;</li>
 *   <li>percent-encoding the delimiters plus {@code %}, {@code +} and space — authenticates.</li>
 * </ul>
 *
 * <p>Only the positive case is asserted. The negative ones were observed while probing but did not
 * reproduce reliably across runs — the legacy partial encoding failed with
 * {@code AUTHENTICATION_FAILED} in one run and authenticated in another — and an assertion that
 * cannot be reproduced is worse than none: it would fail the pipeline for reasons unrelated to the
 * change under test. What matters for the decision is settled either way: the encoder used in
 * production authenticates a password made entirely of delimiters, and the backslash scheme cannot,
 * because the driver rewrites the backslash before the value ever reaches it.
 *
 * <p>Re-measured on {@code ClickHouseJdbcUrlParser} 0.9.6 while fixing the non-ASCII regression, and
 * one earlier note here was wrong: a raw {@code +} does <em>not</em> survive — it decodes to a space,
 * so an unencoded one sends a different password with no error anywhere. Encoding it is necessary,
 * not merely prudent. Non-ASCII bytes have to be encoded too, and as UTF-8: the same parser rejects
 * the Latin-1 form outright ({@code Invalid URI}), which is what made a Cyrillic password — ordinary
 * in a 1C deployment — stop working when only the delimiters were encoded.
 */
@Testcontainers
@SuppressWarnings({"java:S2068", "resource"})
class ClickHouseSpecialCharacterCredentialsE2ETest {

    /** Every character that can break either parser, in one password. */
    private static final String NASTY_PASSWORD = "p;a=s&w%o+r d";
    /** Cyrillic plus a delimiter: the case the byte-wise encoder turned into mojibake. */
    private static final String CYRILLIC_PASSWORD = "пароль;Тест+1";
    /** {@code #} truncates the URI, a backslash is rejected by it outright. */
    private static final String URI_HOSTILE_PASSWORD = "a#b\\c";
    private static final String ADMIN_PASSWORD = "test";
    private static final String PROBE_USER = "probe";

    // The password is deliberately NOT passed via CLICKHOUSE_PASSWORD: the image's entrypoint drops it
    // verbatim into users.d/default-user.xml, and an unescaped '&' makes that XML invalid, so the
    // server never starts. That is a provisioning limitation of the image, unrelated to the driver
    // behaviour under test, so the user is created over SQL instead.
    @Container
    static final GenericContainer<?> clickhouse = new GenericContainer<>(TestContainerImages.clickhouse())
            .withExposedPorts(8123)
            .withEnv("CLICKHOUSE_DB", "default")
            .withEnv("CLICKHOUSE_PASSWORD", ADMIN_PASSWORD)
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .waitingFor(Wait.forHttp("/ping").forPort(8123).forStatusCode(200));

    private static String host() {
        return "jdbc:clickhouse://" + clickhouse.getHost() + ":" + clickhouse.getMappedPort(8123);
    }

    @ParameterizedTest(name = "password [{0}]")
    @ValueSource(strings = {NASTY_PASSWORD, CYRILLIC_PASSWORD, URI_HOSTILE_PASSWORD})
    void passwordAuthenticatesThroughTheProductionEncoder(String password) throws Exception {
        createProbeUser(password);

        String connectionString = ClickHouseStorageFactoryBean.buildBaseConnectionString(
                host(), PROBE_USER, password) + "Database=default;";

        try (Connection c = DriverManager.getConnection(ClickHouseClient.buildJdbcUrl(connectionString, "default"));
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT 1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
    }

    private static void createProbeUser(String password) throws Exception {
        String adminUrl = ClickHouseClient.buildJdbcUrl(
                host() + ";User=default;Password=" + ADMIN_PASSWORD + ";Database=default;", "default");
        try (Connection c = DriverManager.getConnection(adminUrl);
             Statement st = c.createStatement()) {
            st.execute("DROP USER IF EXISTS " + PROBE_USER);
            st.execute("CREATE USER " + PROBE_USER + " IDENTIFIED WITH plaintext_password BY '"
                    + escapeSqlLiteral(password) + "'");
            st.execute("GRANT SELECT ON *.* TO " + PROBE_USER);
        }
    }

    /** ClickHouse string literals honour backslash escapes, so both characters need doubling. */
    private static String escapeSqlLiteral(String value) {
        return value.replace("\\", "\\\\").replace("'", "''");
    }
}
