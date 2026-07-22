package com.onec.log.server.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ui.ExtendedModelMap;
import org.springframework.ui.Model;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ViewControllerTest {

    private ViewController viewController;

    @BeforeEach
    void setUp() {
        viewController = new ViewController();
    }

    @Test
    void dashboard_returnsCorrectView() {
        Model model = new ExtendedModelMap();
        String view = viewController.dashboard(model);

        assertEquals("dashboard", view);
        assertEquals("dashboard", model.getAttribute("activePage"));
    }

    @Test
    void exporters_returnsCorrectView() {
        Model model = new ExtendedModelMap();
        String view = viewController.exporters(model);

        assertEquals("exporters", view);
        assertEquals("exporters", model.getAttribute("activePage"));
    }

    @Test
    void storages_returnsCorrectView() {
        Model model = new ExtendedModelMap();
        String view = viewController.storages(model);

        assertEquals("storages", view);
        assertEquals("storages", model.getAttribute("activePage"));
    }

    @Test
    void settings_returnsCorrectView() {
        Model model = new ExtendedModelMap();
        String view = viewController.settings(model);

        assertEquals("settings", view);
        assertEquals("config", model.getAttribute("activePage"));
    }

    @Test
    void health_returnsCorrectView() {
        Model model = new ExtendedModelMap();
        String view = viewController.health(model);

        assertEquals("health", view);
        assertEquals("health", model.getAttribute("activePage"));
    }

    @Test
    void configRedirect_redirectsToSettings() {
        String view = viewController.configRedirect();

        assertEquals("redirect:/settings", view);
    }

    @Test
    void users_returnsCorrectView() {
        Model model = new ExtendedModelMap();
        String view = viewController.users(model);

        assertEquals("users", view);
        assertEquals("users", model.getAttribute("activePage"));
    }

    @Test
    void login_returnsCorrectView() {
        String view = viewController.login();

        assertEquals("login", view);
    }

    @Test
    void user_returnsCorrectView() {
        Model model = new ExtendedModelMap();
        String view = viewController.user(model);

        assertEquals("user", view);
        assertEquals("user", model.getAttribute("activePage"));
    }
}
