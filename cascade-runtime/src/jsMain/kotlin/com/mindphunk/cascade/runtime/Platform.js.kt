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

package com.mindphunk.cascade.runtime

import kotlin.time.TimeSource

private val jsMonotonicOrigin = TimeSource.Monotonic.markNow()

internal actual class CascadeLock actual constructor() {
    actual fun lock() {}

    actual fun unlock() {}
}

internal actual class CascadeAtomicInt actual constructor(initial: Int) {
    private var value: Int = initial

    actual fun get(): Int = value

    actual fun incrementAndGet(): Int {
        value += 1
        return value
    }

    actual fun getAndIncrement(): Int {
        val prev = value
        value += 1
        return prev
    }
}

internal actual class CascadeAtomicBoolean actual constructor(initial: Boolean) {
    private var value: Boolean = initial

    actual fun get(): Boolean = value

    actual fun compareAndSet(expected: Boolean, newValue: Boolean): Boolean {
        if (value == expected) {
            value = newValue
            return true
        }
        return false
    }
}

internal actual class CascadeAtomicRef<T> actual constructor(initial: T) {
    private var value: T = initial

    actual fun get(): T = value

    actual fun compareAndSet(expected: T, newValue: T): Boolean {
        if (value === expected) {
            value = newValue
            return true
        }
        return false
    }
}

internal actual fun monotonicTimeNanos(): Long = jsMonotonicOrigin.elapsedNow().inWholeNanoseconds

internal actual class CascadeConcurrentMap<K : Any, V : Any> actual constructor() {
    private val delegate = HashMap<K, V>()

    actual operator fun get(key: K): V? = delegate[key]

    actual operator fun set(key: K, value: V) {
        delegate[key] = value
    }

    actual fun computeIfAbsent(key: K, mappingFunction: (K) -> V): V {
        delegate[key]?.let { return it }
        val computed = mappingFunction(key)
        delegate[key] = computed
        return computed
    }

    actual fun putIfAbsent(key: K, value: V): V? {
        val existing = delegate[key]
        if (existing != null) return existing
        delegate[key] = value
        return null
    }

    actual fun remove(key: K, value: V): Boolean {
        val existing = delegate[key]
        if (existing == value) {
            delegate.remove(key)
            return true
        }
        return false
    }

    actual fun valuesSnapshot(): List<V> = delegate.values.toList()
}

internal actual class CascadeConcurrentSet<T : Any> actual constructor() {
    private val delegate = LinkedHashSet<T>()

    actual fun add(element: T): Boolean = delegate.add(element)

    actual fun snapshot(): Set<T> = delegate.toSet()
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
    private val delegate = ArrayList<T>()

    actual fun add(element: T) {
        delegate.add(element)
    }

    actual fun toList(): List<T> = delegate.toList()
}
