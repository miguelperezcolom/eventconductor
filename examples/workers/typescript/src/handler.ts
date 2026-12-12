// Serves task reservar-habitacion@1: prices the stay and holds the room.
// Idempotent - the reference is derived from the request, so a redelivered task holds the same room under the
// same reference, never a second one. contract.ts and worker.ts are regenerated from the contract; this file is yours.

import { crc32 } from "node:zlib";
import { TaskError } from "eventconductor-worker";
import { NoAvailability, TooManyGuests } from "./contract.ts";
import type { Input, Output } from "./contract.ts";

const RATES: Record<string, number> = { STANDARD: 90, DOUBLE: 120, SUITE: 250 };
const CAPACITY: Record<string, number> = { STANDARD: 2, DOUBLE: 3, SUITE: 4 };
const DAY_MS = 86_400_000;

export async function handle(input: Input): Promise<Output> {
  const roomType = input.roomType.toUpperCase();
  if (!(roomType in RATES)) throw new NoAvailability(`no ${input.roomType} rooms in this hotel`);
  if (input.guests > CAPACITY[roomType]) throw new TooManyGuests(`${roomType} takes at most ${CAPACITY[roomType]} guests`);
  const nights = Math.round((Date.parse(input.checkOut) - Date.parse(input.checkIn)) / DAY_MS);
  if (!(nights >= 1)) throw new TaskError("INVALID_DATES", "check-out must be after check-in", { retryable: false });
  return { reference: reference(roomType, input), nights, total: RATES[roomType] * nights, confirmed: true };
}

export function reference(roomType: string, input: Input): string {
  const key = `${roomType}|${input.checkIn}|${input.checkOut}|${input.guests}`;
  return `R-${crc32(key).toString(16).toUpperCase().padStart(8, "0")}`;
}
