package com.onec.log.exporter;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class ExceptionsTest {

    @Test
    void testInvalidExportConfigurationException() {
        InvalidExportConfigurationException ex = new InvalidExportConfigurationException("msg");
        Assertions.assertEquals("msg", ex.getMessage());
    }

    @Test
    void testExportConnectionException() {
        ExportConnectionException ex = new ExportConnectionException("msg", new RuntimeException("cause"));
        Assertions.assertEquals("msg", ex.getMessage());
        Assertions.assertNotNull(ex.getCause());
    }

    @Test
    void testEventLogExporterException() {
        EventLogExporterException ex = new EventLogExporterException("msg");
        Assertions.assertEquals("msg", ex.getMessage());
        
        EventLogExporterException ex2 = new EventLogExporterException("msg", new RuntimeException("cause"));
        Assertions.assertEquals("msg", ex2.getMessage());
        Assertions.assertNotNull(ex2.getCause());
    }
}
