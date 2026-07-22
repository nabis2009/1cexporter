package com.onec.log.converter;

/**
 * Represents a reference to an object with its UUID and human-readable value.
 *
 * @param uuid  unique identifier of the object
 * @param value human-readable representation
 */
public record ReferencedObject(String uuid, String value) {

    public ReferencedObject {
        if (uuid == null) {
            uuid = "";
        }
        if (value == null) {
            value = "";
        }
    }
}
