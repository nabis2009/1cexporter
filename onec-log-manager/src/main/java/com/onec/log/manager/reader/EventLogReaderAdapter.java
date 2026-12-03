package com.onec.log.manager.reader;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogReader;
import com.onec.log.manager.watch.FolderWatchHub;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.parser.reader.ParserMetrics;
import org.jetbrains.annotations.Nullable;

import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

public class EventLogReaderAdapter implements EventLogReader {

    private final EventLogFileReader delegate;

    /** @apiNote Exposed for tests only; production always supplies converter/metrics via the full constructor. */
    public EventLogReaderAdapter(EventLogExporterSettings settings, EventLogPosition position) {
        this(settings, position, null, null, null, null);
    }

    /**
     * Creates an adapter with all optional dependencies; the reader creates its own folder watch.
     *
     * @param settings exporter settings
     * @param position resume position, may be null
     * @param converter optional external converter
     * @param parserMetrics optional parser metrics
     * @param converterMetrics optional converter metrics
     * @param presentationMapper optional shared presentation mapper
     */
    public EventLogReaderAdapter(EventLogExporterSettings settings, EventLogPosition position,
                                 @Nullable EventLogConverter converter, @Nullable ParserMetrics parserMetrics,
                                 @Nullable ConverterMetrics converterMetrics,
                                 @Nullable EventPresentationMapper presentationMapper) {
        this(settings, position, converter, parserMetrics, converterMetrics, presentationMapper, null);
    }

    /**
     * Creates an adapter whose reader watches its log folder through a shared folder watch.
     *
     * @param settings exporter settings
     * @param position resume position, may be null
     * @param converter optional external converter
     * @param parserMetrics optional parser metrics
     * @param converterMetrics optional converter metrics
     * @param presentationMapper optional shared presentation mapper
     * @param folderWatch the process-wide folder watch, owned by the caller; {@code null} — the reader creates its
     *                    own
     */
    public EventLogReaderAdapter(EventLogExporterSettings settings, EventLogPosition position,
                                 @Nullable EventLogConverter converter, @Nullable ParserMetrics parserMetrics,
                                 @Nullable ConverterMetrics converterMetrics,
                                 @Nullable EventPresentationMapper presentationMapper,
                                 @Nullable FolderWatchHub folderWatch) {
        EventLogReaderSettings readerSettings = new EventLogReaderSettings();
        readerSettings.setLogFolder(settings.getLogFolder());
        readerSettings.setLiveMode(!settings.isLoadArchive());
        // Снаружи таймаут задаётся в секундах, читатель работает в миллисекундах.
        readerSettings.setReadingTimeoutMs(TimeUnit.SECONDS.toMillis(settings.getReadingTimeout()));
        readerSettings.setRotationDrainTimeoutMs(settings.getRotationDrainTimeoutMs());
        readerSettings.setTimeZone(settings.getTimeZone());
        readerSettings.setReferenceResolutionTimeoutSec(settings.getReferenceResolutionTimeoutSec());
        readerSettings.setLgfCacheMaxSize(settings.getLgfCacheMaxSize());
        readerSettings.setLgfCacheTtlSec(settings.getLgfCacheTtlSec());
        readerSettings.setPoisonPositions(settings.getPoisonPositions());

        if (settings.getSkipEventsBeforeDate() != null) {
            readerSettings.setSkipEventsBeforeDate(
                    LocalDateTime.ofInstant(settings.getSkipEventsBeforeDate(), settings.getTimeZone()));
        }

        if (position != null) {
            readerSettings.setLgpFileName(position.getFileName());
            readerSettings.setLgpStartPosition(position.getEndPosition());
            readerSettings.setLgfStartPosition(position.getLgfEndPosition());
            readerSettings.getItemId().set(position.getId());
        }

        this.delegate = new EventLogFileReader(readerSettings, converter, parserMetrics, converterMetrics,
                presentationMapper, folderWatch);
    }

    @Override
    public EventLogItem readNextEventLogItem(CancellationToken cancellationToken) {
        return delegate.readNextEventLogItem(cancellationToken);
    }

    /** @return {@code null}, пока читатель не выбрал файл — см. {@link EventLogFileReader#getLgpFileName()}. */
    @Override
    @Nullable
    public String getLgpFileName() {
        return delegate.getLgpFileName();
    }

    @Override
    public void close() {
        delegate.close();
    }
}
