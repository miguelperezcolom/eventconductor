"""Serves task reservar-habitacion@1: prices the stay and holds the room.

Idempotent - the reference is derived from the request, so a redelivered task holds the same room under the
same reference, never a second one. contract.py and worker.py are regenerated from the contract; this file is yours.
"""

import zlib
from decimal import Decimal

from eventconductor_worker import TaskError

from .contract import Input, NoAvailability, Output, TooManyGuests

RATES = {"STANDARD": Decimal("90"), "DOUBLE": Decimal("120"), "SUITE": Decimal("250")}
CAPACITY = {"STANDARD": 2, "DOUBLE": 3, "SUITE": 4}


def handle(task_input: Input) -> Output:
    room_type = task_input.room_type.upper()
    if room_type not in RATES:
        raise NoAvailability(f"no {task_input.room_type} rooms in this hotel")
    if task_input.guests > CAPACITY[room_type]:
        raise TooManyGuests(f"{room_type} takes at most {CAPACITY[room_type]} guests")
    nights = (task_input.check_out - task_input.check_in).days
    if nights < 1:
        raise TaskError("INVALID_DATES", "check-out must be after check-in", retryable=False)
    return Output(reference=reference(room_type, task_input), nights=nights, total=RATES[room_type] * nights,
                  confirmed=True)


def reference(room_type: str, task_input: Input) -> str:
    key = f"{room_type}|{task_input.check_in.isoformat()}|{task_input.check_out.isoformat()}|{task_input.guests}"
    return f"R-{zlib.crc32(key.encode('utf-8')):08X}"
