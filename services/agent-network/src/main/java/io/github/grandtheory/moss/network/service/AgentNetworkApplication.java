package io.github.grandtheory.moss.network.service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
@EnableScheduling
public class AgentNetworkApplication {
    public static void main(String[] args) {
        SpringApplication.run(AgentNetworkApplication.class, args);
    }
}
