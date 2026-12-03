package com.onec.log.server.service;

import com.onec.log.manager.ExporterKey;
import com.onec.log.server.dto.ExporterRegistrationDto;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.onec.log.server.dto.ExporterRegistrationDto.TYPE_DIRECT;
import static com.onec.log.server.dto.ExporterRegistrationDto.TYPE_FOLDER;

/**
 * Какой регистрации принадлежит ключ экспортёра.
 *
 * <p>Правило одно на всех, кому это нужно знать: в какую регистрацию записывается подавление
 * ({@code /stop}), чья регистрация решает, можно ли поднимать ключ ({@code /start}), и статус какой
 * регистрации сводит отказ экспортёра ({@link RegistrationStatusService}). Два правила рядом
 * разъехались бы, и одна и та же инфобаза принадлежала бы разным регистрациям в зависимости от того,
 * кто спрашивает.
 *
 * <p>Композитный ключ — один экспортёр, и читается он всеми одинаково. Голый путь — нет, поэтому у
 * правила три входа, по одному на каждое прочтение:
 * <ul>
 *   <li>{@link #ownersOf} — для {@code /stop} и {@code /start}: голый путь является областью «все
 *       экспортёры пути», и возвращает все регистрации, которым принадлежит хотя бы один экспортёр
 *       этого пути (#102);</li>
 *   <li>{@link #ownerOf} — одиночный владелец по пути и (если есть) хранилищу;</li>
 *   <li>{@link #ownerOfExporter} — для снимка статуса: голый ключ — один экспортёр без собственного
 *       хранилища, и принадлежит он регистрации, только если она сама поднимает экспортёры голым
 *       путём.</li>
 * </ul>
 */
public final class RegistrationOwnership {

    private static final Logger log = LoggerFactory.getLogger(RegistrationOwnership.class);

    private RegistrationOwnership() {
    }

    /**
     * Находит регистрацию, которой принадлежит ключ экспортёра.
     *
     * <p>Для folder-регистраций сопоставление идёт по границе каталога и по <b>самой длинной</b>
     * совпавшей папке. Строковый {@code startsWith} сюда не годится: ключ из {@code /opt/cluster-bak}
     * попал бы в регистрацию {@code /opt/cluster}, и подавление уехало бы не туда — после рестарта
     * не поднялась бы невиновная инфобаза, а остановленная поднялась. Выбор самой длинной папки
     * нужен для вложенных регистраций ({@code /opt/cluster} и {@code /opt/cluster/prod} обе
     * корректно матчатся), иначе результат зависел бы от порядка записей в {@code exporters.json}.
     *
     * <p><b>Путь — не вся идентичность ключа.</b> Композитный ключ принадлежит только регистрации,
     * к которой привязано его хранилище: одна папка, зарегистрированная дважды с разными
     * хранилищами, — это разные экспортёры (менеджер заводит их разными привязками). Без этого
     * условия обе регистрации матчатся с равной длиной папки, и владельца выбирал бы порядок
     * {@code ConcurrentHashMap} — то есть подавление ложилось бы в чужую регистрацию, а её PUT снимал
     * бы его как ключ «выбывшего» хранилища (#99). Голый путь хранилища не несёт и матчится по пути.
     *
     * @param key           композитный ключ или путь инфобазы
     * @param registrations все регистрации реестра
     * @return регистрация-владелец или {@link Optional#empty()}, если ключ ничьей регистрации не
     *         принадлежит (так бывает у экспортёров, поднятых из {@code config.json})
     */
    public static Optional<ExporterRegistrationDto> ownerOf(String key,
                                                            Collection<ExporterRegistrationDto> registrations) {
        String path = ExporterKey.path(key);
        String storageId = ExporterKey.storageId(key);

        Optional<ExporterRegistrationDto> direct = registrations.stream()
                .filter(reg -> TYPE_DIRECT.equals(reg.getType()) && path.equals(reg.getPath()))
                .filter(reg -> binds(reg, storageId))
                .findFirst();
        if (direct.isPresent()) {
            return direct;
        }

        return registrations.stream()
                .filter(reg -> TYPE_FOLDER.equals(reg.getType()) && isUnderFolder(path, reg.getFolder()))
                .filter(reg -> binds(reg, storageId))
                .max(Comparator.comparingInt(reg -> reg.getFolder().length()));
    }

    /**
     * Находит регистрацию, которой принадлежит один экспортёр — строка снимка {@code /api/status}.
     *
     * <p>Композитный ключ ищется ровно как в {@link #ownerOf}. Голый ключ здесь — экспортёр без
     * собственного хранилища, и заводит такие только прямая регистрация без хранилищ: это старая
     * запись, и {@code /start} поднимает её экспортёр без хранилища. Регистрация папки без хранилищ
     * экспортёров не заводит вовсе — привязку ей не создают ни автостарт, ни {@code /start}, — а
     * экспортёры регистрации с хранилищами ключуются композитно. Голый ключ в области любой из них —
     * чужой экспортёр, поднятый из {@code config.json}: по одному пути он покрасил бы регистрацию своим
     * отказом.
     *
     * @param exporterKey   ключ экспортёра из снимка статуса
     * @param registrations все регистрации реестра
     * @return регистрация-владелец или {@link Optional#empty()}
     */
    public static Optional<ExporterRegistrationDto> ownerOfExporter(String exporterKey,
                                                                    Collection<ExporterRegistrationDto> registrations) {
        return ownerOf(exporterKey, registrations)
                .filter(owner -> ExporterKey.isComposite(exporterKey) || raisesBarePathExporters(owner));
    }

    /**
     * Находит все регистрации, которым принадлежит хотя бы один экспортёр в области ключа (#102).
     *
     * <p>Для композитного ключа владелец не больше одного — результат совпадает с {@link #ownerOf}.
     * Для голого пути область «все экспортёры пути» может покрывать несколько регистраций: одну
     * папку, заведённую с разными хранилищами; прямую регистрацию внутри папки; вложенные папки с
     * разными хранилищами. В результат входят {@code ownerOf(path|s)} по всем хранилищам реестра и
     * старые прямые регистрации этого пути без хранилищ. Каждая регистрация возвращается не больше
     * одного раза.
     *
     * @param key           композитный ключ или путь инфобазы
     * @param registrations все регистрации реестра
     * @return список регистраций в области ключа
     */
    public static List<ExporterRegistrationDto> ownersOf(String key,
                                                         Collection<ExporterRegistrationDto> registrations) {
        if (ExporterKey.isComposite(key)) {
            return ownerOf(key, registrations).map(List::of).orElse(List.of());
        }

        String path = ExporterKey.path(key);
        Set<ExporterRegistrationDto> owners = new LinkedHashSet<>();

        Set<String> allStorageIds = new LinkedHashSet<>();
        for (ExporterRegistrationDto reg : registrations) {
            if (reg.getStorageIds() != null) {
                for (String storageId : reg.getStorageIds()) {
                    if (storageId != null && !storageId.isBlank() && !ExporterKey.isComposite(storageId)) {
                        allStorageIds.add(storageId);
                    }
                }
            }
        }

        for (String storageId : allStorageIds) {
            ownerOf(new ExporterKey(path, storageId).toKey(), registrations).ifPresent(owners::add);
        }

        for (ExporterRegistrationDto reg : registrations) {
            if (raisesBarePathExporters(reg) && path.equals(reg.getPath())) {
                owners.add(reg);
            }
        }

        return List.copyOf(owners);
    }

    private static boolean raisesBarePathExporters(ExporterRegistrationDto registration) {
        return TYPE_DIRECT.equals(registration.getType())
                && (registration.getStorageIds() == null || registration.getStorageIds().isEmpty());
    }

    /** Привязано ли хранилище ключа к регистрации; у голого пути хранилища нет — подходит любая. */
    private static boolean binds(ExporterRegistrationDto registration, @Nullable String storageId) {
        return storageId == null
                || (registration.getStorageIds() != null && registration.getStorageIds().contains(storageId));
    }

    /**
     * Лежит ли путь внутри папки с учётом границы каталога.
     *
     * <p>{@code Path.startsWith} сравнивает поэлементно, поэтому {@code /opt/cluster-bak} не
     * считается лежащим в {@code /opt/cluster} — в отличие от {@code String.startsWith}.
     */
    private static boolean isUnderFolder(@Nullable String path, @Nullable String folder) {
        if (path == null || folder == null) {
            return false;
        }
        try {
            return Path.of(path).normalize().startsWith(Path.of(folder).normalize());
        } catch (InvalidPathException e) {
            log.debug("Cannot compare path '{}' with folder '{}': {}", path, folder, e.getMessage());
            return false;
        }
    }
}
