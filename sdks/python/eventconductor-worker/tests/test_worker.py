import threading
import time

import pytest

from eventconductor_worker import TaskError, Worker
from eventconductor_worker.worker import Task


def make_worker(engine, **kwargs):
    defaults = dict(api_key="key", worker_id="py-test", concurrency=2, lease_ms=3_000, wait_ms=200,
                    backoff_base=0.01, backoff_max=0.05, shutdown_grace=5)
    defaults.update(kwargs)
    return Worker(engine.url, **defaults)


def test_a_handler_completes_its_tasks_with_its_output(engine):
    worker = make_worker(engine)
    seen = []

    @worker.task("payments")
    def charge(task):
        seen.append((task.id, task.step_id, task.variables["amount"], task.attempt))
        return {"chargeId": "ch-" + task.id}

    engine.add("t1", "payments", {"amount": "10"})
    engine.add("t2", "payments", {"amount": "20"}, attempt=3)
    worker.start()
    try:
        engine.wait_for(lambda e: len(e.completed) == 2)
    finally:
        worker.stop()

    assert sorted(seen) == [("t1", "step", "10", 1), ("t2", "step", "20", 3)]
    assert sorted((c["id"], c["attempt"], c["variables"]["chargeId"]) for c in engine.completed) == [
        ("t1", 1, "ch-t1"), ("t2", 3, "ch-t2")]
    assert all(a["workerId"] == "py-test" and a["topics"] == ["payments"] for a in engine.activations)


def test_a_task_error_fails_with_its_code_and_retryability(engine):
    worker = make_worker(engine)

    @worker.task("payments")
    def charge(task):
        raise TaskError("CARD_INVALID", "bad number", retryable=False)

    engine.add("t1", "payments")
    worker.start()
    try:
        engine.wait_for(lambda e: e.failed)
    finally:
        worker.stop()
    assert engine.failed[0] == {"id": "t1", "attempt": 1, "code": "CARD_INVALID", "message": "bad number",
                                "retryable": False}


def test_any_other_exception_fails_the_task_retryably(engine):
    worker = make_worker(engine)

    @worker.task("payments")
    def charge(task):
        raise ValueError("boom")

    engine.add("t1", "payments")
    worker.start()
    try:
        engine.wait_for(lambda e: e.failed)
    finally:
        worker.stop()
    assert engine.failed[0]["code"] == "ValueError"
    assert engine.failed[0]["message"] == "boom"
    assert engine.failed[0]["retryable"] is True


def test_a_cancellation_arrives_through_the_heartbeat_and_nothing_is_reported(engine):
    worker = make_worker(engine, heartbeat_every=0.05)
    observed = threading.Event()

    @worker.task("payments")
    def charge(task):
        engine.cancel(task.id)
        assert task.wait_cancelled(5)
        observed.set()
        return {"never": "sent"}

    engine.add("t1", "payments")
    worker.start()
    try:
        assert observed.wait(5)
        engine.wait_for(lambda e: worker.in_flight() == 0)
    finally:
        worker.stop()
    assert engine.completed == []
    assert any(h["id"] == "t1" for h in engine.heartbeats)


def test_long_tasks_keep_their_lease_with_heartbeats(engine):
    worker = make_worker(engine, lease_ms=1_000, heartbeat_every=0.1)
    other = make_worker(engine, worker_id="other", lease_ms=1_000)
    other_seen = []

    @worker.task("payments")
    def slow(task):
        time.sleep(1.6)  # longer than the lease: only the heartbeats keep it ours
        return {}

    @other.task("payments")
    def steal(task):
        other_seen.append(task.id)
        return {}

    engine.add("t1", "payments")
    worker.start()
    engine.wait_for(lambda e: worker.in_flight() == 1)
    other.start()
    try:
        engine.wait_for(lambda e: len(e.completed) == 1)
    finally:
        worker.stop()
        other.stop()
    assert other_seen == []


def serve_one(engine, handler, settle=1.5, **kwargs):
    """Runs ``handler`` for one task of a short lease and returns the deliveries it saw, past several leases."""
    worker = make_worker(engine, lease_ms=300, max_reply_attempts=2, **kwargs)
    deliveries = []

    def counted(task):
        deliveries.append(task.delivery)
        return handler(task)

    worker.handle("payments", counted)
    engine.add("t1", "payments", {"amount": "10"})
    worker.start()
    try:
        engine.wait_for(lambda e: "t1" not in e.tasks)
        time.sleep(settle)
    finally:
        worker.stop()
    return deliveries


@pytest.mark.parametrize("output, said", [
    ({"when": __import__("datetime").datetime(2026, 1, 1)}, "output variable 'when' cannot be written as JSON"),
    ({"total": __import__("decimal").Decimal("1.5")}, "output variable 'total' cannot be written as JSON"),
    ("ch-1", "a handler returns a mapping of output variables (or None), not str"),
    ([("chargeId", "ch-1")], "not list"),
    ({1: "one"}, "output variable names are strings, not int"),
])
def test_an_output_that_cannot_be_sent_fails_the_task_instead_of_running_it_again(engine, output, said):
    """It used to be given up on as network trouble: the lease expired and the handler ran again, for ever."""
    deliveries = serve_one(engine, lambda task: output)

    assert deliveries == [1]
    assert engine.completed == []
    assert len(engine.failed) == 1
    failure = engine.failed[0]
    assert (failure["code"], failure["retryable"], failure["attempt"]) == ("INVALID_OUTPUT", False, 1)
    assert said in failure["message"]


def test_a_handler_may_return_nothing_or_any_json_values(engine):
    serve_one(engine, lambda task: None, settle=0)
    assert engine.completed[0]["variables"] == {}

    serve_one(engine, lambda task: {"n": 3, "tags": ["a"], "meta": {"k": None}, "ok": True}, settle=0)
    assert engine.completed[1]["variables"] == {"n": 3, "tags": ["a"], "meta": {"k": None}, "ok": True}


def test_a_completion_the_engine_refuses_for_its_content_is_not_sent_again(engine):
    """The engine answers 422 and fails the task itself: the worker's own failure finds it gone."""
    engine.max_value_length = 1_000

    deliveries = serve_one(engine, lambda task: {"blob": "x" * 2_000})

    assert deliveries == [1]
    assert len(engine.refused) == 1
    assert engine.completed == [] and engine.failed == []


def test_a_completion_an_older_engine_refuses_fails_the_task(engine):
    """An engine that only refuses (400) leaves the task queued: the worker fails it, finally, with the refusal."""
    engine.max_value_length = 1_000
    engine.fails_refused_tasks = False

    deliveries = serve_one(engine, lambda task: {"blob": "x" * 2_000})

    assert deliveries == [1]
    assert len(engine.failed) == 1
    failure = engine.failed[0]
    assert (failure["code"], failure["retryable"]) == ("WORKER_REPLY_REJECTED", False)
    assert "a worker reply carries a variable over the limit" in failure["message"]


def test_a_failure_message_too_long_for_the_engine_is_cut(engine):
    def charge(task):
        raise RuntimeError("x" * 2_000_000)

    serve_one(engine, charge, settle=0)

    message = engine.failed[0]["message"]
    assert len(message) < 1_048_576 and message.endswith("... [truncated]")


def test_a_reply_the_engine_cannot_take_is_retried(engine):
    worker = make_worker(engine)
    worker.handle("payments", lambda task: {"ok": "yes"})
    engine.unavailable_replies = 2
    engine.add("t1", "payments")
    worker.start()
    try:
        engine.wait_for(lambda e: e.completed)
    finally:
        worker.stop()
    assert engine.completed[0]["variables"] == {"ok": "yes"}


def test_a_reply_the_engine_no_longer_wants_is_dropped(engine):
    worker = make_worker(engine)
    replied = threading.Event()

    @worker.task("payments")
    def charge(task):
        engine.tasks[task.id].attempt = 2  # the step ran again meanwhile: this attempt is stale
        replied.set()
        return {}

    engine.add("t1", "payments")
    worker.start()
    try:
        assert replied.wait(5)
        engine.wait_for(lambda e: worker.in_flight() == 0)
    finally:
        worker.stop()
    assert engine.completed == []


def test_the_worker_asks_only_for_what_it_has_room_for(engine):
    worker = make_worker(engine, concurrency=2)
    release = threading.Event()
    running = []

    @worker.task("payments")
    def charge(task):
        running.append(task.id)
        release.wait(5)
        return {}

    for i in range(5):
        engine.add(f"t{i}", "payments")
    worker.start()
    try:
        engine.wait_for(lambda e: len(running) == 2)
        time.sleep(0.3)
        assert len(running) == 2
        assert all(a["maxTasks"] <= 2 for a in engine.activations)
        release.set()
        engine.wait_for(lambda e: len(e.completed) == 5)
    finally:
        release.set()
        worker.stop()


def test_an_overloaded_engine_is_retried(engine):
    worker = make_worker(engine)
    worker.handle("payments", lambda task: None)
    engine.overloaded_activations = 1
    engine.add("t1", "payments")
    worker.start()
    try:
        engine.wait_for(lambda e: e.completed, timeout=10)
    finally:
        worker.stop()
    assert engine.completed[0]["variables"] == {}


def test_stop_waits_for_running_tasks(engine):
    worker = make_worker(engine)
    started = threading.Event()

    @worker.task("payments")
    def charge(task):
        started.set()
        time.sleep(0.5)
        return {"done": "yes"}

    engine.add("t1", "payments")
    worker.start()
    assert started.wait(5)
    worker.stop(grace=5)
    assert engine.completed and engine.completed[0]["variables"] == {"done": "yes"}
    assert not worker.running


def test_stop_ends_the_long_poll_on_the_engine(engine):
    engine.max_wait_ms = 20_000
    worker = make_worker(engine, wait_ms=20_000)
    worker.handle("payments", lambda task: {})
    worker.start()
    engine.wait_for(lambda e: e.activations)
    time.sleep(0.1)
    started = time.monotonic()
    worker.stop(grace=5)
    assert engine.deactivated == ["py-test"]
    assert time.monotonic() - started < 2, "not the 20 s wait"


def test_a_task_that_arrives_after_shutdown_is_given_back(engine):
    worker = make_worker(engine)
    worker.handle("payments", lambda task: {})
    engine.add("t1", "payments")
    from eventconductor_worker.worker import Task
    task = Task.from_json({"id": "t1", "topic": "payments", "attempt": 1, "leaseToken": "tok"}, worker.client)
    worker._dispatch(task)  # never started: no executor, as after stop
    assert engine.released == [{"id": "t1", "leaseToken": "tok"}]


def test_a_dynamic_handler_injects_then_completes(engine):
    worker = make_worker(engine)

    @worker.task("planning")
    def plan(task):
        task.inject([{"id": "extra", "type": "ACTION", "preconditionStepId": task.step_id}])
        return {}

    engine.add("t1", "planning")
    worker.start()
    try:
        engine.wait_for(lambda e: e.completed)
    finally:
        worker.stop()
    assert engine.injected[0]["steps"][0]["id"] == "extra"


def test_run_blocks_until_stopped(engine):
    worker = make_worker(engine)
    worker.handle("payments", lambda task: {})
    runner = threading.Thread(target=worker.run, kwargs={"install_signal_handlers": False})
    runner.start()
    engine.wait_for(lambda e: e.activations)
    worker._stopping.set()
    runner.join(5)
    assert not runner.is_alive()


def test_misconfiguration_is_reported_early(engine):
    with pytest.raises(ValueError):
        Worker(engine.url, concurrency=0)
    with pytest.raises(RuntimeError):
        make_worker(engine).start()
    with pytest.raises(ValueError):
        make_worker(engine).handle("", lambda task: None)


def test_a_task_carries_who_its_process_runs_for():
    with_one = Task.from_json({"id": "t1", "initiator": {"type": "user", "subject": "ana", "roles": ["agent"]}})
    without = Task.from_json({"id": "t2"})

    assert with_one.initiator["subject"] == "ana"
    assert with_one.initiator["roles"] == ["agent"]
    assert without.initiator is None


def test_a_task_carries_the_engines_assertion_and_none_when_it_sent_none():
    signed = Task.from_json({"id": "t1", "assertion": "eyJ.a.b"})
    unsigned = Task.from_json({"id": "t2"})

    assert signed.assertion == "eyJ.a.b"
    assert unsigned.assertion is None
    assert Task.from_json({"id": "t3", "initiatorToken": "eyJ.c.d"}).initiator_token == "eyJ.c.d"
    assert unsigned.initiator_token is None
