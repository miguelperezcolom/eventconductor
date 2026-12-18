package io.mateu.workflow.chaos;

import io.mateu.workflow.autoconfigure.WorkflowEmbeddedApplication;
import org.springframework.boot.SpringApplication;

/**
 * The embedded engine of the chaos campaign: nothing of its own. Its workers are remote (HTTP), its store is
 * whatever {@code workflow.persistence} and the datasource / MongoDB URI name, its definitions come from a
 * directory. Several of these share one database in a cell, and the campaign kills them at random.
 */
@WorkflowEmbeddedApplication
public class ChaosEngineApplication {

    public static void main(String[] args) {
        SpringApplication.run(ChaosEngineApplication.class, args);
    }
}
