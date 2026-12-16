package edu.labpool;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class LabPoolApplication {
    public static void main(String[] args) {
        SpringApplication.run(LabPoolApplication.class, args);
    }
}
