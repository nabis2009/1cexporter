package com.onec.log.starter;

import com.onec.log.starter.properties.OnecLogShutdownProperties;
import org.apache.commons.logging.Log;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Выводит {@code spring.lifecycle.timeout-per-shutdown-phase} из бюджета остановки экспортёров,
 * если значение не задано явно.
 *
 * <p>Останавливает экспортёры {@code SmartLifecycle}, и {@code DefaultLifecycleProcessor} даёт на
 * фазу свои 30 секунд по умолчанию. Бюджет {@code ExportersManager.stop()} —
 * {@code onec.log.shutdown.graceful-timeout-sec + force-timeout-sec} — уже при значениях по
 * умолчанию длиннее (35 с), а при поднятом graceful (сценарий из документации при включённом
 * spill) расходится с ним на порядок. Разошедшись, процессор жизненного цикла бросает дренаж на
 * своём дедлайне, пишет {@code Failed to shut down bean ... within timeout} и закрывает контекст на
 * недописанных батчах — то самое обрывание graceful shutdown, только на границе Spring.
 *
 * <p>Связка «поднял один таймаут — не забудь поднять другой» документацией не удерживается,
 * поэтому значение выводится здесь: {@code graceful + force + }{@value #MARGIN_SEC} с запаса на
 * закрытие watcher'ов. Явно заданное пользователем значение не трогается никогда — вывод только
 * заполняет пропуск.
 *
 * @since 2.9.0
 * @see EnvironmentPostProcessor
 */
public class LifecycleTimeoutEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String LIFECYCLE_TIMEOUT_KEY = "spring.lifecycle.timeout-per-shutdown-phase";
    static final String GRACEFUL_TIMEOUT_KEY = "onec.log.shutdown.graceful-timeout-sec";
    static final String FORCE_TIMEOUT_KEY = "onec.log.shutdown.force-timeout-sec";
    static final String ENABLED_KEY = "onec.log.enabled";
    static final String PROPERTY_SOURCE_NAME = "onecLogLifecycleTimeout";

    /**
     * Запас поверх бюджета: закрытие watcher'ов и завершение самого контекста.
     *
     * <p>Держать согласованным с {@code ShutdownCoordinator.HOOK_MARGIN_SEC} из
     * {@code onec-log-manager}: та же величина считает тот же запас для standalone-пути. Класс там
     * package-private, поэтому общей константы нет и связь держится на этой ссылке.
     */
    static final int MARGIN_SEC = 5;

    private final Log log;

    public LifecycleTimeoutEnvironmentPostProcessor(DeferredLogFactory logFactory) {
        // Deferred: здесь логирование ещё не поднято, обычный логгер писал бы мимо logback.
        this.log = logFactory.getLog(LifecycleTimeoutEnvironmentPostProcessor.class);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        // Та же граница, что у OnecLogAutoConfiguration: без экспортёров выводить нечего, и лезть
        // в чужой жизненный цикл незачем.
        if ("false".equalsIgnoreCase(environment.getProperty(ENABLED_KEY))) {
            return;
        }

        if (environment.containsProperty(LIFECYCLE_TIMEOUT_KEY)) {
            // Явное значение всегда важнее выведенного, даже если оно короче бюджета: это
            // осознанный выбор оператора, а не пропуск.
            return;
        }

        OnecLogShutdownProperties defaults = new OnecLogShutdownProperties();
        Integer graceful = readSeconds(environment, GRACEFUL_TIMEOUT_KEY, defaults.getGracefulTimeoutSec());
        Integer force = readSeconds(environment, FORCE_TIMEOUT_KEY, defaults.getForceTimeoutSec());
        if (graceful == null || force == null) {
            // Значение непригодно для разбора; внятную диагностику даст биндер @ConfigurationProperties,
            // дублировать её отказом старта здесь не нужно.
            return;
        }

        long timeoutSec = Math.max(0, graceful) + Math.max(0, force) + (long) MARGIN_SEC;
        environment.getPropertySources().addLast(new MapPropertySource(PROPERTY_SOURCE_NAME,
                Map.of(LIFECYCLE_TIMEOUT_KEY, timeoutSec + "s")));

        log.info(LIFECYCLE_TIMEOUT_KEY + " derived as " + timeoutSec + "s from the exporter shutdown budget ("
                + GRACEFUL_TIMEOUT_KEY + "=" + graceful + ", " + FORCE_TIMEOUT_KEY + "=" + force
                + ", margin " + MARGIN_SEC + "s). Set the property explicitly to override.");
    }

    /** @return значение свойства в секундах, {@code fallback} если не задано, {@code null} если не разбирается */
    private Integer readSeconds(ConfigurableEnvironment environment, String key, int fallback) {
        try {
            return environment.getProperty(key, Integer.class, fallback);
        } catch (RuntimeException e) {
            log.debug("Cannot read " + key + ", leaving " + LIFECYCLE_TIMEOUT_KEY + " to Spring", e);
            return null;
        }
    }

    @Override
    public int getOrder() {
        // После загрузки config data: onec.log.shutdown.* и явное значение таймаута задаются
        // в application.yml/properties, и до этого момента их не видно.
        return ConfigDataEnvironmentPostProcessor.ORDER + 1;
    }
}
