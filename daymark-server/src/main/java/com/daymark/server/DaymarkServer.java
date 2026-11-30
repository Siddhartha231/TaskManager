package com.daymark.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Arrays;

@SpringBootApplication
public class DaymarkServer {
    public static void main(String[] args) {
        if (Arrays.asList(args).contains(SentryStagingVerification.COMMAND)) {
            if (args.length != 1) {
                throw new IllegalArgumentException("The Sentry verification command takes no additional arguments.");
            }
            SentryStagingVerification.run();
            return;
        }
        SpringApplication.run(DaymarkServer.class, args);
    }
}
