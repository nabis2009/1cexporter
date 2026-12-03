package com.onec.log.server.service;

import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.server.dto.ExporterRegistrationResponse;
import com.onec.log.server.dto.ExporterRegistrationResponse.Failure;
import com.onec.log.server.dto.ExporterStatusDto;
import org.jetbrains.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_DISABLED;
import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_ERROR;
import static com.onec.log.server.dto.ExporterRegistrationDto.STATUS_RUNNING;

/**
 * Статус регистрации экспортёра — сводка состояния экспортёров, которых она покрывает (термин в
 * {@code GLOSSARY.md}).
 *
 * <p><b>Источник — строки снимка {@code /api/status}</b> ({@link ExportStatusService#getStatus()}), а
 * не вторая деривация по менеджеру. Имя экспортёра, чей цикл вышел, маскирование причины и правило
 * «отказ сильнее выполнения» живут там в одном экземпляре, и два экрана про один экспортёр отвечают
 * одинаково по построению. Цена — снимок кеширован на секунду; страница экспортёров перечитывает
 * список сама. Строки читаются словарём строки экспортёра ({@link ExportStatusService}), а сводка
 * отдаётся словарём регистрации ({@link ExporterRegistrationDto}); токены {@code RUNNING} и
 * {@code ERROR} у них совпадают намеренно — фронтенд рисует их одной картой бейджей.
 *
 * <p><b>Порядок сводки:</b> выключена → в отказе (отказ хотя бы у одного её экспортёра) → работает
 * (хотя бы один её экспортёр выполняется или ждёт очереди) → иначе статус из реестра. Последний —
 * запасное значение, а не источник: это наблюдение, записанное при запуске, и оно устаревает, как
 * только экспортёр выходит из цикла. Держится ради того, чего в снимке нет вовсе, — несостоявшегося
 * запуска регистрации (#97) и регистрации без хранилища. Поэтому {@code ERROR} бывает и без отказов
 * экспортёров: запуск не состоялся, экспортёров не завелось, и отказывать было нечему.
 *
 * <p>Экспортёр относится к регистрации по {@link RegistrationOwnership} — тому же правилу, по которому
 * в регистрацию записывается его остановка.
 */
@Service
public class RegistrationStatusService {

    /** Статусы строк, при которых экспортёр жив: выполняется или ждёт очереди. */
    private static final Set<String> ALIVE =
            Set.of(ExportStatusService.STATUS_RUNNING, ExportStatusService.STATUS_WAITING);

    /** Тот же порядок, что у сводки отказов на дашборде: по имени, при совпадении имён — по ключу. */
    private static final Comparator<Failure> FAILURE_ORDER =
            Comparator.comparing(Failure::databaseName).thenComparing(Failure::key);

    private final ExporterRegistryService registryService;
    private final ExportStatusService statusService;
    private final Optional<RegistrationLaunchFailureStore> launchFailureStore;

    @Autowired
    public RegistrationStatusService(ExporterRegistryService registryService,
                                     ExportStatusService statusService,
                                     Optional<RegistrationLaunchFailureStore> launchFailureStore) {
        this.registryService = Objects.requireNonNull(registryService);
        this.statusService = Objects.requireNonNull(statusService);
        this.launchFailureStore = Objects.requireNonNull(launchFailureStore);
    }

    public RegistrationStatusService(ExporterRegistryService registryService, ExportStatusService statusService) {
        this(registryService, statusService, Optional.empty());
    }

    /**
     * Все регистрации реестра с выведенным статусом.
     *
     * @return представления регистраций
     */
    public List<ExporterRegistrationResponse> describeAll() {
        List<ExporterRegistrationDto> registrations = registryService.findAll();
        Map<String, List<ExporterStatusDto>> rows = rowsByOwner(registrations);
        Map<String, RegistrationLaunchFailureStore.Failure> launchFailures =
                launchFailureStore.map(RegistrationLaunchFailureStore::findAll).orElse(Map.of());
        return registrations.stream()
                .map(reg -> describe(reg, rows.getOrDefault(reg.getId(), List.of()),
                        launchFailures.get(reg.getId())))
                .toList();
    }

    /**
     * Одна регистрация с выведенным статусом.
     *
     * <p>Принадлежность считается по всему реестру, а не по одной регистрации: владельца ключа
     * решает сравнение с соседями (самая длинная папка).
     *
     * @param id идентификатор регистрации
     * @return представление или {@link Optional#empty()}, если регистрации нет
     */
    public Optional<ExporterRegistrationResponse> describe(String id) {
        List<ExporterRegistrationDto> registrations = registryService.findAll();
        RegistrationLaunchFailureStore.Failure launchFailure =
                launchFailureStore.flatMap(store -> store.findById(id)).orElse(null);
        return registrations.stream()
                .filter(reg -> id.equals(reg.getId()))
                .findFirst()
                .map(reg -> describe(reg, rowsByOwner(registrations).getOrDefault(id, List.of()), launchFailure));
    }

    /**
     * Строки снимка, разложенные по регистрациям-владельцам.
     *
     * <p>Строки простоя в раскладку не идут: они пришли из одного реестра метрик и ключуются именем
     * базы, а не путём, — ни живым, ни отказавшим такой экспортёр сводку не делает.
     *
     * <p>Владелец ищется как для одного экспортёра, а не как для области {@code /stop}: голый ключ в
     * снимке — экспортёр без хранилища, а не «все экспортёры пути» (см.
     * {@link RegistrationOwnership#ownerOfExporter}).
     */
    private Map<String, List<ExporterStatusDto>> rowsByOwner(List<ExporterRegistrationDto> registrations) {
        List<ExporterStatusDto> exporters = statusService.getStatus().getExporters();
        if (exporters == null) {
            return Map.of();
        }
        Map<String, List<ExporterStatusDto>> byOwner = new HashMap<>();
        for (ExporterStatusDto row : exporters) {
            if (!ExportStatusService.STATUS_ERROR.equals(row.getStatus()) && !ALIVE.contains(row.getStatus())) {
                continue;
            }
            RegistrationOwnership.ownerOfExporter(row.getKey(), registrations)
                    .ifPresent(owner -> byOwner.computeIfAbsent(owner.getId(), _ -> new ArrayList<>()).add(row));
        }
        return byOwner;
    }

    private static ExporterRegistrationResponse describe(ExporterRegistrationDto registration,
                                                         List<ExporterStatusDto> rows,
                                                         @Nullable RegistrationLaunchFailureStore.Failure launchFailure) {
        if (!Boolean.TRUE.equals(registration.getEnabled())) {
            return ExporterRegistrationResponse.of(registration, STATUS_DISABLED, List.of());
        }

        if (launchFailure != null) {
            return ExporterRegistrationResponse.of(registration, STATUS_ERROR,
                    List.of(new Failure(launchFailure.registrationId(), launchFailure.target(),
                            launchFailure.maskedReason(), launchFailure.since(), launchFailure.attempts())));
        }

        List<Failure> failures = rows.stream()
                .filter(row -> ExportStatusService.STATUS_ERROR.equals(row.getStatus()))
                .map(row -> new Failure(row.getKey(), row.getName(), row.getLastError(),
                        row.getFailureSince(), row.getConsecutiveFailures()))
                .sorted(FAILURE_ORDER)
                .toList();
        if (!failures.isEmpty()) {
            return ExporterRegistrationResponse.of(registration, STATUS_ERROR, failures);
        }

        boolean alive = rows.stream().anyMatch(row -> ALIVE.contains(row.getStatus()));
        return ExporterRegistrationResponse.of(registration, alive ? STATUS_RUNNING : registration.getStatus(),
                List.of());
    }
}
