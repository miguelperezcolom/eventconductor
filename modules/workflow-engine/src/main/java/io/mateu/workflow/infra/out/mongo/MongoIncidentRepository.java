package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.infra.out.memory.InMemoryIncidentRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** The failed steps of failed processes, read through the Mongo stores' ports. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoIncidentRepository extends InMemoryIncidentRepository {

    public MongoIncidentRepository(ProcessRepository processRepository, StepExecutionRepository stepExecutionRepository,
                                   LogMessageRepository logMessageRepository) {
        super(processRepository, stepExecutionRepository, logMessageRepository);
    }
}
