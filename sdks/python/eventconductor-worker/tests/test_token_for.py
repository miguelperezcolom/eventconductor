import pytest

from eventconductor_worker import ApiError, EngineClient, NoInitiatorError, Task
from eventconductor_worker import worker as worker_module


def task(engine, initiator, assertion="jws"):
    return Task.from_json({"id": "t1", "topic": "calls", "variables": {}, "attempt": 1, "initiator": initiator,
                           "assertion": assertion}, EngineClient(engine.url, "key"))


@pytest.fixture(autouse=True)
def no_cached_tokens():
    worker_module._TOKENS.clear()


def test_token_for_exchanges_through_the_engine_and_caches(engine):
    ana = task(engine, {"type": "user", "subject": "ana"})

    assert ana.token_for("orders-api", "orders:read") == "at-orders-api"
    assert ana.token_for("orders-api", "orders:read") == "at-orders-api"
    assert engine.exchanges == [{"assertion": "jws", "audience": "orders-api", "scopes": ["orders:read"]}]


def test_no_user_is_a_final_no_initiator(engine):
    with pytest.raises(NoInitiatorError) as refused:
        task(engine, {"type": "system", "subject": "system"}).token_for("orders-api")
    assert refused.value.retryable is False
    with pytest.raises(NoInitiatorError):
        task(engine, None).token_for("orders-api")
    with pytest.raises(NoInitiatorError):
        task(engine, {"type": "user", "subject": "ana"}).token_for("nobody")
    assert engine.exchanges[-1]["audience"] == "nobody"


def test_an_unsigned_task_cannot_be_mediated(engine):
    with pytest.raises(RuntimeError, match="assertion"):
        task(engine, {"type": "user", "subject": "ana"}, assertion=None).token_for("orders-api")


def test_the_engine_reason_code_is_kept(engine):
    with pytest.raises(ApiError) as error:
        EngineClient(engine.url, "key").token_exchange("jws", "nobody")
    assert error.value.reason == "NO_INITIATOR"
