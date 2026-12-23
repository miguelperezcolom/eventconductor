"""The worker end to end with a fake engine client: one task leased, the handler run, the reply checked."""

import threading

from reservar_habitacion.worker import build_worker

# What ReservarHabitacionHandler.reference gives in the Java examples for the same request.
JAVA_REFERENCE = "R-C1C2C65F"

VARIABLES = {"roomType": "DOUBLE", "checkIn": "2027-05-01", "checkOut": "2027-05-04", "guests": "2",
             "extras": '["cot"]'}


class FakeClient:
    """Stands in for EngineClient: leases one task, then nothing; records what the worker reports."""

    base_url = "http://engine.invalid"

    def __init__(self, variables):
        self.tasks = [{"id": "t-1", "processId": "p-1", "stepId": "step", "topic": "reservas", "attempt": 1,
                       "leaseToken": "lease", "variables": variables}]
        self.completed = {}
        self.failed = None
        self.done = threading.Event()

    def activate(self, worker_id, topics, max_tasks=1, lease_ms=60000, wait_ms=20000):
        if self.tasks:
            return [self.tasks.pop()]
        self.done.wait(0.05)
        return []

    def complete(self, task_id, attempt, variables=None, lease_token=None):
        assert lease_token == "lease"
        self.completed = dict(variables or {})
        self.done.set()

    def fail(self, task_id, attempt, code, message=None, retryable=True, lease_token=None):
        assert lease_token == "lease"
        self.failed = (code, message, retryable)
        self.done.set()

    def heartbeat(self, task_id, lease_token, extend_ms):
        return {"cancelled": False}


def test_serves_the_task():
    client = FakeClient(VARIABLES)
    worker = build_worker(url="http://engine.invalid", client=client)
    worker.start()
    try:
        assert client.done.wait(5), "the worker never reported the task"
    finally:
        worker.stop(grace=1)

    assert client.failed is None
    assert client.completed["nights"] == "3"
    assert client.completed["total"] == "360"
    assert client.completed["confirmed"] == "true"
    assert client.completed["reference"].startswith("R-")


def test_too_many_guests_fails_the_task_without_retries():
    client = FakeClient(dict(VARIABLES, roomType="STANDARD", guests="5"))
    worker = build_worker(url="http://engine.invalid", client=client)
    worker.start()
    try:
        assert client.done.wait(5), "the worker never reported the task"
    finally:
        worker.stop(grace=1)

    assert client.failed == ("TOO_MANY_GUESTS", "STANDARD takes at most 2 guests", False)


def test_the_reference_matches_the_other_languages():
    from datetime import date

    from reservar_habitacion.contract import Input
    from reservar_habitacion.handler import reference

    task_input = Input(room_type="DOUBLE", check_in=date(2027, 5, 1), check_out=date(2027, 5, 4), guests=2)
    assert reference("DOUBLE", task_input) == JAVA_REFERENCE
