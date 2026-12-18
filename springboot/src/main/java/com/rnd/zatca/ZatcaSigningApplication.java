package com.rnd.zatca;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class ZatcaSigningApplication {
    public static void main(String[] args) {
        SpringApplication.run(ZatcaSigningApplication.class, args);
    }
}
