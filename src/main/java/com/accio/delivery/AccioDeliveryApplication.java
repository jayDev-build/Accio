package com.accio.delivery;

import com.accio.delivery.config.AppProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableAsync
@EnableConfigurationProperties(AppProperties.class)
public class AccioDeliveryApplication {

    public static void main(String[] args) {
        SpringApplication.run(AccioDeliveryApplication.class, args);
    }
}
