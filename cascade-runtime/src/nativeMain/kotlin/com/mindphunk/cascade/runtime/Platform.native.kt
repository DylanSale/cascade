/*
 * Copyright 2026 Dylan Sale
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.mindphunk.cascade.runtime

import platform.posix.sched_yield
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.native.concurrent.ThreadLocal
import kotlin.time.TimeSource

private val nativeMonotonicOrigin = TimeSource.Monotonic.markNow()

@ThreadLocal
private var nativeThreadIdLocal: Long = 0L

private val nextNativeThreadId = AtomicLong(1L)

private fun currentNativeThreadId(): Long {
    val existing = nativeThreadIdLocal
    if (existing != 0L) return existing
    val assigned = nextNativeThreadId.fetchAndAdd(1L)
    nativeThreadIdLocal = assigned
    return assigned
}

internal actual class CascadeLock actual constructor() {
    private val ownerThreadId = AtomicLong(0L)
    private var reentryCount: Int = 0

    actual fun lock() {
        val self = currentNativeThreadId()
        if (ownerThreadId.load() == self) {
            reentryCount++
            return
        }
        while (!ownerThreadId.compareAndSet(0L, self)) {
            sched_yield()
        }
        reentryCount = 1
    }

    actual fun unlock() {
        reentryCount--
        if (reentryCount == 0) {
            ownerThreadId.store(0L)
        }
    }
}

internal actual class CascadeAtomicInt actual constructor(initial: Int) {
    private val delegate = AtomicInt(initial)

    actual fun get(): Int = delegate.load()

    actual fun incrementAndGet(): Int = delegate.addAndFetch(1)

    actual fun getAndIncrement(): Int = delegate.fetchAndAdd(1)
}

internal actual class CascadeAtomicBoolean actual constructor(initial: Boolean) {
    private val delegate = AtomicBoolean(initial)

    actual fun get(): Boolean = delegate.load()

    actual fun compareAndSet(expected: Boolean, newValue: Boolean): Boolean = delegate.compareAndSet(expected, newValue)
}

internal actual class CascadeAtomicRef<T> actual constructor(initial: T) {
    private val delegate = AtomicReference(initial)

    actual fun get(): T = delegate.load()

    actual fun compareAndSet(expected: T, newValue: T): Boolean = delegate.compareAndSet(expected, newValue)
}

internal actual fun monotonicTimeNanos(): Long = nativeMonotonicOrigin.elapsedNow().inWholeNanoseconds

internal actual class CascadeConcurrentMap<K : Any, V : Any> actual constructor() {
    private val lock = CascadeLock()
    private val delegate = HashMap<K, V>()

    actual operator fun get(key: K): V? = withLock(lock) { delegate[key] }

    actual operator fun set(key: K, value: V) {
        withLock(lock) { delegate[key] = value }
    }

    actual fun computeIfAbsent(key: K, mappingFunction: (K) -> V): V = withLock(lock) {
        delegate[key]?.let { return it }
        val computed = mappingFunction(key)
        delegate[key] = computed
        computed
    }

    actual fun putIfAbsent(key: K, value: V): V? = withLock(lock) {
        val existing = delegate[key]
        if (existing != null) {
            existing
        } else {
            delegate[key] = value
            null
        }
    }

    actual fun remove(key: K, value: V): Boolean = withLock(lock) {
        val existing = delegate[key]
        if (existing == value) {
            delegate.remove(key)
            true
        } else {
            false
        }
    }

    actual fun valuesSnapshot(): List<V> = withLock(lock) { delegate.values.toList() }
}

internal actual class CascadeConcurrentSet<T : Any> actual constructor() {
    private val lock = CascadeLock()
    private val delegate = LinkedHashSet<T>()

    actual fun add(element: T): Boolean = withLock(lock) { delegate.add(element) }

    actual fun snapshot(): Set<T> = withLock(lock) { delegate.toSet() }
}

internal actual class CascadeIdentitySet<T : Any> actual constructor() {
    private val items = ArrayList<T>()

    actual fun add(element: T): Boolean {
        if (items.any { it === element }) return false
        items.add(element)
        return true
    }

    actual fun isEmpty(): Boolean = items.isEmpty()

    actual fun drainAll(): List<T> {
        val drained = items.toList()
        items.clear()
        return drained
    }
}

internal actual class CascadeCopyOnWriteList<T> actual constructor() {
    private val lock = CascadeLock()
    private val delegate = ArrayList<T>()

    actual fun add(element: T) {
        withLock(lock) { delegate.add(element) }
    }

    actual fun toList(): List<T> = withLock(lock) { delegate.toList() }
}
