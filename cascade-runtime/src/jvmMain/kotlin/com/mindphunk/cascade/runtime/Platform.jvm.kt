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

import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

internal actual class CascadeLock actual constructor() {
    private val delegate = ReentrantLock()

    actual fun lock() {
        delegate.lock()
    }

    actual fun unlock() {
        delegate.unlock()
    }
}

internal actual class CascadeAtomicInt actual constructor(initial: Int) {
    private val delegate = AtomicInteger(initial)

    actual fun get(): Int = delegate.get()

    actual fun incrementAndGet(): Int = delegate.incrementAndGet()

    actual fun getAndIncrement(): Int = delegate.getAndIncrement()
}

internal actual class CascadeAtomicBoolean actual constructor(initial: Boolean) {
    private val delegate = AtomicBoolean(initial)

    actual fun get(): Boolean = delegate.get()

    actual fun compareAndSet(expected: Boolean, newValue: Boolean): Boolean = delegate.compareAndSet(expected, newValue)
}

internal actual class CascadeAtomicRef<T> actual constructor(initial: T) {
    private val delegate = AtomicReference(initial)

    actual fun get(): T = delegate.get()

    actual fun compareAndSet(expected: T, newValue: T): Boolean = delegate.compareAndSet(expected, newValue)
}

internal actual fun monotonicTimeNanos(): Long = System.nanoTime()

internal actual class CascadeConcurrentMap<K : Any, V : Any> actual constructor() {
    private val delegate = ConcurrentHashMap<K, V>()

    actual operator fun get(key: K): V? = delegate[key]

    actual operator fun set(key: K, value: V) {
        delegate[key] = value
    }

    actual fun computeIfAbsent(key: K, mappingFunction: (K) -> V): V = delegate.computeIfAbsent(key, mappingFunction)

    actual fun putIfAbsent(key: K, value: V): V? = delegate.putIfAbsent(key, value)

    actual fun remove(key: K, value: V): Boolean = delegate.remove(key, value)

    actual fun valuesSnapshot(): List<V> = delegate.values.toList()
}

internal actual class CascadeConcurrentSet<T : Any> actual constructor() {
    private val delegate: MutableSet<T> = ConcurrentHashMap.newKeySet()

    actual fun add(element: T): Boolean = delegate.add(element)

    actual fun snapshot(): Set<T> = delegate.toSet()
}

internal actual class CascadeIdentitySet<T : Any> actual constructor() {
    private val delegate: MutableSet<T> = Collections.newSetFromMap(IdentityHashMap())

    actual fun add(element: T): Boolean = delegate.add(element)

    actual fun isEmpty(): Boolean = delegate.isEmpty()

    actual fun drainAll(): List<T> {
        val drained = delegate.toList()
        delegate.clear()
        return drained
    }
}

internal actual class CascadeCopyOnWriteList<T> actual constructor() {
    private val delegate = CopyOnWriteArrayList<T>()

    actual fun add(element: T) {
        delegate.add(element)
    }

    actual fun toList(): List<T> = delegate.toList()
}
