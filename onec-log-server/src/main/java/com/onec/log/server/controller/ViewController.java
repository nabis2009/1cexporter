package com.onec.log.server.controller;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class ViewController {

    private static final String ATTR_ACTIVE_PAGE = "activePage";
    private static final String ATTR_PAGE_TITLE = "pageTitle";
    private static final String ATTR_PAGE_SUBTITLE = "pageSubtitle";

    @GetMapping("/")
    public String dashboard(Model model) {
        model.addAttribute(ATTR_ACTIVE_PAGE, "dashboard");
        model.addAttribute(ATTR_PAGE_TITLE, "Дашборд");
        model.addAttribute(ATTR_PAGE_SUBTITLE, "Мониторинг экспорта журналов регистрации 1С");
        return "dashboard";
    }

    @GetMapping("/exporters")
    public String exporters(Model model) {
        model.addAttribute(ATTR_ACTIVE_PAGE, "exporters");
        model.addAttribute(ATTR_PAGE_TITLE, "Экспортеры");
        model.addAttribute(ATTR_PAGE_SUBTITLE, "Управление экспортерами журналов регистрации");
        return "exporters";
    }

    @GetMapping("/storages")
    public String storages(Model model) {
        model.addAttribute(ATTR_ACTIVE_PAGE, "storages");
        model.addAttribute(ATTR_PAGE_TITLE, "Хранилища");
        model.addAttribute(ATTR_PAGE_SUBTITLE, "Управление хранилищами данных");
        return "storages";
    }

    @GetMapping("/settings")
    public String settings(Model model) {
        model.addAttribute(ATTR_ACTIVE_PAGE, "config");
        model.addAttribute(ATTR_PAGE_TITLE, "Настройки");
        model.addAttribute(ATTR_PAGE_SUBTITLE, "Конфигурация параметров экспорта");
        return "settings";
    }

    @GetMapping("/health")
    public String health(Model model) {
        model.addAttribute(ATTR_ACTIVE_PAGE, "health");
        model.addAttribute(ATTR_PAGE_TITLE, "Health Check");
        model.addAttribute(ATTR_PAGE_SUBTITLE, "Состояние компонентов системы");
        return "health";
    }

    @GetMapping("/config")
    public String configRedirect() {
        return "redirect:/settings";
    }

    @GetMapping("/users")
    public String users(Model model) {
        model.addAttribute(ATTR_ACTIVE_PAGE, "users");
        model.addAttribute(ATTR_PAGE_TITLE, "Пользователи");
        model.addAttribute(ATTR_PAGE_SUBTITLE, "Управление учётными записями системы");
        return "users";
    }

    @GetMapping("/login")
    public String login() {
        return "login";
    }

    @GetMapping("/user")
    public String user(Model model) {
        model.addAttribute(ATTR_ACTIVE_PAGE, "user");
        model.addAttribute(ATTR_PAGE_TITLE, "Профиль");
        model.addAttribute(ATTR_PAGE_SUBTITLE, "Управление учётной записью");
        return "user";
    }
}
