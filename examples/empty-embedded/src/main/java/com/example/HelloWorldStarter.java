package com.example;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class HelloWorldStarter implements ApplicationRunner {

    private final ProcessUpstreamEventUseCase processUpstreamEventUseCase;

    public HelloWorldStarter(ProcessUpstreamEventUseCase processUpstreamEventUseCase) {
        this.processUpstreamEventUseCase = processUpstreamEventUseCase;
    }

    @Override
    public void run(ApplicationArguments args) {
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
            new ProcessCreationRequested(
                "hello-world",
                "my-first-process",
                List.of(new Variable("name", "Alice"))
            )
        ));
    }
}
