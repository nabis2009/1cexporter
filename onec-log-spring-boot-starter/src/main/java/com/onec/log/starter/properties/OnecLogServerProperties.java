package com.onec.log.starter.properties;

import com.onec.log.starter.validation.SafePath;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.util.ArrayList;
import java.util.List;

/**
 * Web-server specific configuration (timeouts, metadata file locations, revival interval).
 */
@Getter
@Setter
@ToString
public class OnecLogServerProperties {

    /** Потолок бюджета health-проверки: {@code MAX_HEALTH_CHECK_TIMEOUT_SEC * 1000} обязано влезать в int. */
    public static final int MAX_HEALTH_CHECK_TIMEOUT_SEC = 3600;

    /**
     * Бюджет одной health-проверки, секунды.
     *
     * <p>Верхняя граница — не вкусовщина: значение уходит в клиентские таймауты миллисекундами, а
     * у Apache HttpClient 4 (Elasticsearch) и у Logstash приёмник — {@code int}. Без {@code @Max}
     * конфиг больше ~24 суток молча переполнял бы произведение и давал отрицательный таймаут.
     * Час здесь — заведомо больше любого осмысленного бюджета проверки живости.
     */
    @Min(value = 1, message = "healthCheckTimeoutSec must be at least 1")
    @Max(value = MAX_HEALTH_CHECK_TIMEOUT_SEC,
            message = "healthCheckTimeoutSec must not exceed " + MAX_HEALTH_CHECK_TIMEOUT_SEC)
    private int healthCheckTimeoutSec = 5;

    @Min(value = 1, message = "testConnectionTimeoutSec must be at least 1")
    private int testConnectionTimeoutSec = 10;

    /**
     * Как часто фоновый поток обновляет health клиентских хранилищ (ClickHouse/ES/OpenSearch).
     *
     * <p>{@code /actuator/health} отдаёт последний снимок и никогда не ходит в бэкенд сам, поэтому
     * значение задаёт максимальный возраст ответа: он виден в детали {@code lastUpdateSeconds}.
     * Каждый виток ограничен {@code healthCheckTimeoutSec}, а если проверка ещё в полёте, виток
     * пропускается.
     */
    @Min(value = 1, message = "healthRefreshIntervalSec must be at least 1")
    private int healthRefreshIntervalSec = 15;

    @NotBlank(message = "storagesFile must not be blank")
    @SafePath
    private String storagesFile = "storages.json";

    @NotBlank(message = "configFile must not be blank")
    @SafePath
    private String configFile = "config.json";

    @NotBlank(message = "exportersFile must not be blank")
    @SafePath
    private String exportersFile = "exporters.json";

    private boolean trustForwardedHeaders = false;

    /**
     * Адреса и CIDR-блоки прокси, стоящих перед приложением.
     *
     * <p>Действует только при {@code trustForwardedHeaders=true}. Цепочка {@code X-Forwarded-For}
     * обходится справа налево, доверенные хопы пропускаются, первый недоверенный считается
     * клиентом. Пустой список — модель «ровно один прокси»: берётся крайний правый элемент,
     * который дописан нашим непосредственным пиром, а не клиентом.
     *
     * <p>Некорректная запись роняет старт: молчаливое «ничего не доверено» означало бы, что все
     * клиенты в аудите и в rate-limit схлопнулись в адрес прокси, и заметить это по логам нельзя.
     */
    private List<String> trustedProxies = new ArrayList<>();

    /**
     * Потолок длины цепочки {@code X-Forwarded-For}: более длинная отбрасывается целиком, и
     * клиентом считается непосредственный пир. Легитимное развёртывание имеет единицы хопов,
     * а длинная цепочка — это попытка увести обход влево или раздуть работу на каждый запрос.
     */
    @Min(value = 1, message = "maxForwardedHops must be at least 1")
    @Max(value = 50, message = "maxForwardedHops must not exceed 50")
    private int maxForwardedHops = 10;

    @Min(value = 0, message = "exporterRevivalIntervalMs must be >= 0")
    private long exporterRevivalIntervalMs = 60_000;
}
