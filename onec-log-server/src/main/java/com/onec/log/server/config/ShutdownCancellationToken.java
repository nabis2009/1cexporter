package com.onec.log.server.config;

import com.onec.log.core.CancellationToken;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Сигнализирует начавшуюся остановку приложения тем, кто умеет прекращать работу кооперативно.
 *
 * <p>Поднимается по {@link ContextClosedEvent} и больше не опускается: перезапуска контекста в
 * жизни серверного приложения не бывает, а «отмена отменилась» — состояние, которого потребителям
 * токена не с чем сопоставить.
 *
 * <p><b>Почему именно это событие.</b> {@code AbstractApplicationContext.doClose()} публикует
 * {@link ContextClosedEvent} <b>до</b> {@code lifecycleProcessor.onClose()}, то есть до того, как
 * начнётся дренаж веб-сервера ({@code server.shutdown=graceful}). Значит флаг успевает подняться
 * раньше, чем стартует окно {@code spring.lifecycle.timeout-per-shutdown-phase}, и выгрузка
 * узнаёт об остановке в самом начале окна, а не в конце.
 *
 * <p>Состояние готовности из actuator ({@code ReadinessState.REFUSING_TRAFFIC}) дало бы примерно
 * тот же момент, но ценой предположения о том, кто и когда его публикует, — и перестало бы
 * работать при выключенном actuator. Событие контекста от таких допущений свободно.
 */
@Component
public class ShutdownCancellationToken implements CancellationToken, ApplicationListener<ContextClosedEvent> {

    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    @Override
    public boolean isCancellationRequested() {
        return shuttingDown.get();
    }

    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        shuttingDown.set(true);
    }
}
