package com.onec.log.cli.commands;

import java.nio.file.Path;

record VictoriaLogsWriterParams(
        String url,
        String bearerToken,
        String user,
        String password,
        String accountId,
        String projectId,
        boolean insecure,
        Path cursorFile,
        boolean gzipEnabled,
        String msgField,
        String timeField,
        String streamFields
) {}
