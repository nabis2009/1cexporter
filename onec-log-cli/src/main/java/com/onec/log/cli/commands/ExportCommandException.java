package com.onec.log.cli.commands;

import com.onec.log.core.exception.OnecLogException;

public class ExportCommandException extends OnecLogException {
    public ExportCommandException(String message) {
        super(message);
    }

    public ExportCommandException(String message, Throwable cause) {
        super(message, cause);
    }
}
