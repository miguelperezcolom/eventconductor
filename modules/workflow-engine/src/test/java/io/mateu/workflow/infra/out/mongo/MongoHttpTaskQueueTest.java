package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.httpworkers.HttpTaskQueue;
import io.mateu.workflow.application.httpworkers.HttpTaskQueueContract;

/** The HTTP task queue contract every queue keeps, on MongoDB. */
class MongoHttpTaskQueueTest extends HttpTaskQueueContract {

    @Override
    protected HttpTaskQueue newQueue() {
        return new MongoHttpTaskQueue(MongoTestDatabase.fresh());
    }
}
