# AGENTS.md — Cascade Engineering Guide

This repository implements **Cascade** (`com.mindphunk.cascade`), a Kotlin K2 compiler plugin, coroutine runtime, Gradle plugin, and Lean 4 formal verification suite.

## Documentation Index

- **[Architecture](docs/architecture.md)**: Module layout, K2 FIR checkers, `CascadePureDagLowering` (`cascadeLeaf`, `LazyProduct`, `cascadeMap`, `tapWithLazy`, `@Memoize`, `verifyIr`), and runtime concurrency primitives.
- **[Testing & Verification Strategy](docs/testing-strategy.md)**: 6-layer verification pyramid (Lean 4, K2 compiler integration, Kotest Property, Lincheck 3.7, error-recovery tests, and JVM 25 micro/macro benchmarks) plus test commands.
- **[Examples](docs/examples.md)**: Practical Kotlin examples for pure `@Cascade` / `cascadeLeaf`, `LazyProduct` pruning, `cascadeMap`, `WarmStream`, `BatchLoader`, `@Memoize`, error recovery, and Gradle `verifyIr` / `cascadeDagDiagram` setup.
- **[Lean 4 Verification](docs/lean-verification.md)**: Detailed breakdown of what `verifyIr` and `CascadeProof.lean` formally prove, plus the Trusted Computing Base (TCB) and non-goals.
- **[Formal Proof Library](cascade-proof/CascadeProof.lean)**: Standalone Lean 4 (`4.36.0`) soundness, concurrency, and Pure DAG translation-validation formalization (`pure_dag_verify` & `cascade_verify` tactics).
- **[README](README.md)**: Quickstart toolchain overview and local publishing commands.

## Toolchain & Build Commands

- **Gradle**: `9.9.3` (`./gradlew`)
- **Kotlin**: `2.4.21` (K2 FIR + IR, `allWarningsAsErrors = true` across all modules)
- **JVM Toolchain**: `25` (`JvmTarget.JVM_21` bytecode, `explicitApi()` + `-Werror`)
- **Test & Verification Stack**: JUnit Jupiter `6.1.3`, Kotest Property `6.2.7`, [JetBrains Lincheck](https://github.com/JetBrains/lincheck) `3.7`, Lean `4.36.0`

```bash
# Build Lean 4 proof library (required before running verifyIr tests)
lean -o cascade-proof/CascadeProof.olean cascade-proof/CascadeProof.lean

# Run full build + all tests (multiplatform runtime, compiler, property, Lincheck, Lean verifyIr, benchmarks, Gradle plugin, petshop, spotless)
./gradlew clean check
```

## Non-Negotiable Engineering Invariants

1. **Red-Green TDD**: Always write a failing test first, verify it fails for the right reason, then implement the fix and confirm `./gradlew clean check` is 100% green under `-Werror`.
2. **Zero `sorry`s in Lean 4**: `cascade-proof/CascadeProof.lean` must compile cleanly with zero `sorry`s and zero warnings. Whenever you change an IR lowering rule or concurrency protocol, update the matching Lean 4 theorem and `CascadeIrVerifier` obligation.
3. **1-to-1 Runtime-to-Proof Correspondence**: Keep shared-state concurrency transitions isolated inside `LazyValueImpl`, `ValueGateImpl`, `MemoSlot`, `GatedEvictingLog`, and `BatchGroupScheduler` so each atomic transition matches `CascadeProof.lean`:
   - Never hold `synchronized(lock)` across recursive dependency calls (`LazyValueImpl.prefetchWithTrace`).
   - Always use single-CAS `AtomicReference<GateState>` transitions in `ValueGateImpl`.
   - Always propagate/cancel waiters on `CancellationException` (`BatchGroupScheduler`, `WarmStreamBlueprint`) and evict cancelled `MemoSlot`s so live callers can recover.
   - Never swallow `CancellationException` anywhere in runtime or generated IR.
4. **Keep Benchmarks Honest**: Do not weaken the first-principles SLAs in `CascadePerformanceBenchmarkTest` to hide regressions; profile and optimize hot paths instead.
