package com.example.doors;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The door-card handler ({@link DoorTasks}) in a process of its own: worker-remote long-polls the engine over
 * HTTP for the tasks of topic "doors". No engine, no broker, no web server here; it only calls out.
 */
@SpringBootApplication
public class DoorWorkerApplication {

    public static void main(String[] args) {
        SpringApplication.run(DoorWorkerApplication.class, args);
    }
}
