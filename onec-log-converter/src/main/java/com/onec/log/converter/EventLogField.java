package com.onec.log.converter;

/**
 * Indices of fields in 1C event log parsed data structure.
 *
 * <p>Each enum constant represents a specific field position in the parsed
 * {@link com.onec.log.model.BracketsNode} array from the .lgp file format.
 */
public enum EventLogField {

    DATE_TIME(0),
    TRANSACTION_STATUS(1),
    TRANSACTION_DATA(2),
    USER_ID(3),
    COMPUTER_ID(4),
    APPLICATION_ID(5),
    CONNECTION(6),
    EVENT_ID(7),
    SEVERITY(8),
    COMMENT(9),
    METADATA_ID(10),
    DATA(11),
    DATA_PRESENTATION(12),
    SERVER_ID(13),
    MAIN_PORT_ID(14),
    ADD_PORT_ID(15),
    SESSION(16);

    public enum TransactionData {
        DATE(0),
        NUMBER(1);

        private final int index;

        TransactionData(int index) {
            this.index = index;
        }

        public int index() {
            return index;
        }
    }

    private final int index;

    EventLogField(int index) {
        this.index = index;
    }

    public int index() {
        return index;
    }
}
