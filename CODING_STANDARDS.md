# Coding Standards (Review Checklist)

Judgement-call invariants checked during code review. Mechanical boundaries live in `ArchitectureTest`.

- **Atomic cleanup snapshots**: Any cleanup or compensation flow that queries stale candidates and checks active leases/state before deleting external artifacts must read both candidates and lease state inside a single read-only snapshot transaction (e.g., `REPEATABLE_READ`) and perform external deletes outside the transaction.
- **Cache coalescing and metric fidelity**: When extracting or refactoring shared cache or read wrappers, preserve `SingleFlight` coalescing on cold-key read paths (avoid fanning out Redis/DB reads before entering the flight) and keep existing Micrometer and read-budget `kind` tag values intact.
- **Deterministic concurrency tests**: Write concurrency and race-condition tests with `CountDownLatch`, controlled callbacks, or barriers rather than `Thread.sleep`.
- **Branch-accurate architecture docs**: When updating `docs/architecture.md`, verify every behavioral claim against each code branch (for example, `Draft` vs. `Published` authorization and SSE revocation behavior) rather than summarizing loosely.
- **Real SQL verification for `JdbcClient`**: When adding or changing custom `JdbcClient` SQL, format dynamic fragments with `.formatted(...)` or named parameters instead of trailing `+` concatenation on text blocks, and cover the query with an H2-backed SQL unit test rather than mocking `JdbcClient`.
