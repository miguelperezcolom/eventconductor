# Results of 30 December 2026

| Files | What it is | Engine |
|---|---|---|
| `s1d` | 1 shard | 2.63.1 |
| `s2d` | 2 shards | 2.63.1 |
| `s4d` | 4 shards | 2.63.1 |
| `s8` | 8 shards | 2.63.0 |
| `s7solo` | the slow machine of the 4-shard run, on its own | 2.63.1 |
| `n1` | 1 node, 4-core database | 2.63.0 |
| `n2` | 2 nodes, 4-core database | 2.63.0 |
| `m4` | 4 nodes, 4-core database | 2.63.0 |
| `m8` | 8 nodes, 4-core database | 2.63.0 |
| `b2` | 8-core database, 2 nodes | 2.63.0 |
| `b4` | 8-core database, 4 nodes | 2.63.0 |
| `history.jsonl` | one shard at 125 processes per second: first with 480,000 finished processes in the database, then empty | 2.63.0 |

- 2.63.1 was measured before it was released: 2.63.0 with its change to the search for the live steps of a process.
- `s7solo` was stopped once it had failed at 143 and at 131, so it has no `.verify`.
- While 1, 2 and 4 shards were measured, other tests used the same Kafka and the same shared index. Their CPU in those three points
  includes that load.
- The machines were rented and of the same type, and not equally fast.
