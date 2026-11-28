# Cascade

Standalone Kotlin K2 compiler plugin (`cascade-compiler`) and coroutine runtime (`cascade-runtime`) that transforms sequential Kotlin syntax into a pull-based, lazily evaluated, proactively parallel Applicative DAG.

## Modules

- `cascade-runtime`: Core annotations (`@Cascade`, `@Memoize`, `@BatchGroup`), `GraphContext`, `LazyValue<T>`, `ValueGate<T>`, `WarmStream<T>`, `GatedEvictingLog<T>`, `StreamCursor<T>`, `SideTap`, and `cascade { ... }`.
- `cascade-compiler`: Kotlin K2 FIR checkers (`FirCascadeCallChecker`, `FirCascadeSafetyChecker`, `FirCascadeDescriptorGenerator`) and IR lowering (`CascadeSignatureLowering`, `CascadeDemandHoister`).

## Running Tests

```bash
gradle test
```
