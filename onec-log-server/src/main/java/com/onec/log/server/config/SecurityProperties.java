package com.onec.log.server.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "onec.log.security")
public class SecurityProperties {

    @NotBlank(message = "usersFile must not be blank")
    private String usersFile = "onec-log-server/users.json";

    public String getUsersFile() {
        return usersFile;
    }

    public void setUsersFile(String usersFile) {
        this.usersFile = usersFile;
    }
}
