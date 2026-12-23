package io.mateu.workflow.infra.out.mongo;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import io.mateu.workflow.application.httpworkers.HttpTaskQueue;
import io.mateu.workflow.application.httpworkers.HttpTaskQueueContract;

/** The HTTP task queue contract every queue keeps, on MongoDB. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-mongo")
class MongoHttpTaskQueueTest extends HttpTaskQueueContract {

    @Override
    protected HttpTaskQueue newQueue() {
        return new MongoHttpTaskQueue(MongoTestDatabase.fresh());
    }
}
