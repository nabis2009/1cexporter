package com.onec.log.model;

/**
 * Types of reference objects in 1C:Enterprise event log dictionary (.lgf file).
 *
 * <p>Each type corresponds to a category of reference data that events may reference.
 * The numeric values match the binary format specification.
 */
public enum ObjectType {
    NONE(0),
    USERS(1),
    COMPUTERS(2),
    APPLICATIONS(3),
    EVENTS(4),
    METADATA(5),
    SERVERS(6),
    MAIN_PORTS(7),
    ADD_PORTS(8),
    UNKNOWN(-1);

    private static final ObjectType[] BY_VALUE;

    static {
        int maxValue = 0;
        for (ObjectType type : values()) {
            if (type.value > maxValue) {
                maxValue = type.value;
            }
        }
        BY_VALUE = new ObjectType[maxValue + 1];
        for (ObjectType type : values()) {
            if (type.value >= 0) {
                BY_VALUE[type.value] = type;
            }
        }
    }

    private final int value;

    ObjectType(int value) {
        this.value = value;
    }

    public int getValue() {
        return this.value;
    }

    /**
     * Returns the ObjectType for the given numeric value.
     *
     * @param value the numeric type identifier from the binary format
     * @return the matching ObjectType, or {@link #UNKNOWN} if not recognized
     */
    public static ObjectType fromInt(int value) {
        if (value >= 0 && value < BY_VALUE.length && BY_VALUE[value] != null) {
            return BY_VALUE[value];
        }
        return UNKNOWN;
    }
}
