package com.example.remote;

import com.example.greetings.GreetingTasks;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

/** The same greeting tasks, served from this process to an engine elsewhere (worker-remote). */
@SpringBootApplication
@Import(GreetingTasks.class)
public class RemoteWorkerApplication {

    public static void main(String[] args) {
        SpringApplication.run(RemoteWorkerApplication.class, args);
    }
}
