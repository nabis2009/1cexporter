package com.onec.log.manager;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public record TemplateItem(
        @JsonProperty("mask") String mask,
        @JsonProperty("template") String template
) {
    @JsonCreator
    public TemplateItem {
        if (mask == null) mask = "";
        if (template == null) template = "";
    }

    public String getMask() {
        return mask;
    }

    public String getTemplate() {
        return template;
    }
}
