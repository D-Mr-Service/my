package com.exchange.dmr.cn;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Map;

@SpringBootApplication
public class Main {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(Main.class);
        app.setDefaultProperties(Map.ofEntries(
                Map.entry("spring.datasource.hikari.pool-name", "AiPostgreSQLPool"),
                Map.entry("spring.datasource.hikari.minimum-idle", "2"),
                Map.entry("spring.datasource.hikari.maximum-pool-size", "6"),
                Map.entry("spring.datasource.hikari.connection-timeout", "30000"),
                Map.entry("spring.datasource.hikari.idle-timeout", "600000"),
                Map.entry("spring.datasource.hikari.max-lifetime", "1800000"),
                Map.entry("spring.servlet.multipart.enabled", "false"),
                Map.entry("spring.web.resources.add-mappings", "false"),
                Map.entry("spring.mvc.problemdetails.enabled", "false"),
                Map.entry("server.error.include-message", "never"),
                Map.entry("server.error.include-stacktrace", "never"),
                Map.entry("server.error.include-binding-errors", "never"),
                Map.entry("server.error.include-exception", "false"),
                Map.entry("server.error.whitelabel.enabled", "false"),
                Map.entry("spring.jmx.enabled", "false"),
                Map.entry("server.tomcat.max-swallow-size", "64KB"),
                Map.entry("logging.level.root", Log.isEnabled() ? "INFO" : "OFF"),
                Map.entry("logging.level.com.zaxxer.hikari", Log.isEnabled() ? "INFO" : "OFF")));
        Log.info("Application startup");
        try {
            app.run(args);
            Log.info("Application ready");
        } catch (RuntimeException e) {
            Log.error("Application startup failed", e);
            throw e;
        }
    }
}
