package com.onec.log.manager.reader;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.EventLogReader;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.parser.reader.ParserMetrics;
import org.jetbrains.annotations.Nullable;

import java.time.LocalDateTime;

public class EventLogReaderAdapter implements EventLogReader {

    private final EventLogFileReader delegate;

    /** @apiNote Exposed for tests only; production always supplies converter/metrics via the full constructor. */
    public EventLogReaderAdapter(EventLogExporterSettings settings, EventLogPosition position) {
        this(settings, position, null, null, null, null);
    }

    /**
     * Creates an adapter with all optional dependencies.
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
        EventLogReaderSettings readerSettings = new EventLogReaderSettings();
        readerSettings.setLogFolder(settings.getLogFolder());
        readerSettings.setLiveMode(!settings.isLoadArchive());
        readerSettings.setReadingTimeout(settings.getReadingTimeout());
        readerSettings.setTimeZone(settings.getTimeZone());
        readerSettings.setReferenceResolutionTimeoutSec(settings.getReferenceResolutionTimeoutSec());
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

        this.delegate = new EventLogFileReader(readerSettings, converter, parserMetrics, converterMetrics, presentationMapper);
    }

    @Override
    public EventLogItem readNextEventLogItem(CancellationToken cancellationToken) {
        return delegate.readNextEventLogItem(cancellationToken);
    }

    @Override
    public String getLgpFileName() {
        return delegate.getLgpFileName();
    }

    @Override
    public void close() {
        delegate.close();
    }
}
