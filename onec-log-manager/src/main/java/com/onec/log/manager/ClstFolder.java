package com.onec.log.manager;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public class ClstFolder {

    private String folder = "";
    private List<TemplateItem> templates = new ArrayList<>();

    public String getFolder() {
        return folder;
    }

    public void setFolder(String folder) {
        this.folder = Objects.requireNonNull(folder, "folder must not be null");
    }

    public List<TemplateItem> getTemplates() {
        return templates;
    }

    public void setTemplates(List<TemplateItem> templates) {
        this.templates = Objects.requireNonNull(templates, "templates must not be null");
    }
}
