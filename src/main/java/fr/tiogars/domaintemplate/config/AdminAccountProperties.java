package fr.tiogars.domaintemplate.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotBlank;

/** Explicitly configured credentials for the only account allowed to authenticate. */
@Validated
@ConfigurationProperties(prefix = "app.admin")
public record AdminAccountProperties(
        @NotBlank String username,
        @NotBlank String password) {
}