# Cascade

Standalone Kotlin K2 compiler plugin and coroutine runtime that transforms sequential Kotlin syntax into a pull-based, lazily evaluated, proactively parallel Applicative Directed Acyclic Graph (DAG).

## Toolchain

- **Gradle**: `9.9.3` (wrapper included)
- **Kotlin**: `2.4.21` (K2 FIR + IR)
- **JVM Toolchain**: `25`
- **Kotlinx Coroutines**: `1.11.0`
- **JUnit Jupiter**: `6.1.3`

## Modules

- **`:cascade-runtime`**: Core annotations (`@Cascade`, `@Memoize`, `@BatchGroup`), `GraphContext`, `LazyValue<T>`, `ValueGate<T>`, `WarmStream<T>`, `GatedEvictingLog<T>`, `StreamCursor<T>`, `RandomAccessSource<T>`, `SideTap`, `BatchGroupScheduler`, `CascadeStackTrace`, stall detection watchdog, and `cascade { ... }` entry point DSL.
- **`:cascade-compiler`**: Kotlin K2 compiler plugin (`CascadePluginRegistrar`) featuring:
  - **FIR Checkers**: `FirCascadeCallChecker` (`@Cascade` call-graph coloring) and `FirCascadeSafetyChecker` (bans swallowing `CancellationException`, raw `withTimeout`, and `Flow.toList()`).
  - **FIR Descriptor Generator**: `FirCascadeDescriptorGenerator` (DI-agnostic extension hook for future `cascade-metro` / Dagger adapters).
  - **IR Lowering**: `CascadeDemandHoister` (Tier-1 unconditional prefetch hoisting, Tier-2 loop-invariant conditional hoisting, Tier-3 `ValueGate` reservation + monotonic latch early-prefetch injection + `else`/`finally` buffer flush) and `CascadeMemoizeLowering` (per-request `@Memoize` slot caching).
- **`:cascade-gradle-plugin`**: Gradle plugin (`id("io.cascade")`) implementing `KotlinCompilerPluginSupportPlugin` for drop-in project integration.

## Verification

All modules compile with `allWarningsAsErrors = true` and include unit, acceptance, and end-to-end in-process `K2JVMCompiler` integration tests:

```bash
./gradlew clean check
```

To publish locally for downstream projects:

```bash
./gradlew publishToMavenLocal
```
