# ADR 0008 — Profiles shared by the nodes of a cluster

- **Status:** Accepted, implemented
- **Date:** 2027-01-02
- **Related:** [ADR 0007](0007-true-active-active.md) (D1 stated that Profiles are per node),
  [Profile programming model](../en/profile-programming-model.md)

## Context

In JSR-240 the Profile is the place for user data. Each node kept its own: a balance charged
on node A was unknown to node B, and after a failover the user had the values B started with.
GMLC and USSDGW worked around it with a `DurableProfileStore` on a replicated cache. That
copies rows out, but the other node's tables do not follow, and `addToLong` is atomic on one
node only.

## Decision

`SharedProfileStore` (`jainslee-api`) is the seam, `ClusteredProfileStore`
(`jainslee-cluster`) the implementation: one `REPL_SYNC` cache with every row on every node.
The in-memory tables become a local copy of it. SBB code does not change.

| Operation | Behaviour |
|---|---|
| read, `findProfilesByAttribute` | local memory |
| field write | visible on this node at once; replicated after the delivery commits, a few ms later; never waits for the network. A rollback returns to the cluster's values |
| create, remove, `addToLong`, `updateField`, `compareAndSetField` | atomic on the cluster; waits for one replicated write |

- **Only written fields travel.** Two nodes writing different fields of one row keep both.
- **Exactly once.** Every write has an id that the row remembers; after a lost answer the
  store looks whether the write happened instead of repeating it.
- **The listener is not trusted alone.** Infinispan repairs rows after a split, and transfers
  state, without entry events. After each topology change all rows are compared.
- **Opt-in:** `sharedProfiles(true)` / `...container.shared-profiles=true`. Existing
  applications with their own replicated store keep working unchanged.

### Split network: `-Dmicrojainslee.profile.split`

- `available` (default): both sides go on. Afterwards the newest version of each **row** stays;
  what the other side changed in that row meanwhile is lost.
- `fenced`: a node without a majority reads but cannot change shared rows (the SBB gets an
  exception and the delivery is rolled back). Use it for balances and quotas. It needs the
  witness: with two nodes only, losing one stops the writes of the other. The witness votes but
  holds no rows (capacity factor 0). Set the same value on every member.

Until a cut is detected (about 4.5 s, ADR 0007 §6) a field write of the minority can be
accepted and then lost; it is logged as an error.

### With a durable store

Every node saves the whole table, with the version of each row (`_stamp`) and the run of the
cluster (`_epoch`). A node that returns to a running cluster takes the cluster's rows and
discards its own. After all nodes were down, each puts back what it saved and the newest
version stays. Limit: a row that was removed while a node was down returns if the whole
cluster then restarts and that node still has it.

## Measured (two nodes in one JVM, loopback, 2027-01-02)

| | |
|---|---|
| field write | about 1 µs on the SBB thread |
| atomic operation | about 0.3 ms |
| atomic operation on one row, both nodes at once | about 1.9 ms, so about 530/s for that row |
| 20,000 field writes on 2,000 rows | replicated 80 ms after the last one |

Not measured: two hosts, and large tables.

## Consequences

- A row all traffic changes (a global counter) is limited to hundreds of changes per second.
  Keep such counters per node and add them up when reading.
- Every node needs memory for all shared rows, twice: cache and table. Tables only the local
  node uses, such as one row per dialog, belong in `-Dmicrojainslee.profile.local-tables`.
- While a peer is frozen, an atomic operation waits until it is excluded (about 4.5 s).
- Row classes must extend `ProfileAbstractCmp`; a class with its own fields is refused.
- Profile events are raised only on the node that made the change.
- Native image: not tested with a cluster.
