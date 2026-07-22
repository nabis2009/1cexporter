package com.onec.log.core.exception;

/**
 * Thrown when there is an error in the configuration or initialization of components.
 */
public class ConfigurationException extends OnecLogException {

    public ConfigurationException(String message) {
        super(message);
    }

    public ConfigurationException(String message, Throwable cause) {
        super(message, cause);
    }
}
