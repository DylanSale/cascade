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

internal expect class CascadeLock() {
    fun lock()
    fun unlock()
}

@OptIn(kotlin.contracts.ExperimentalContracts::class)
internal inline fun <T> withLock(lock: CascadeLock, block: () -> T): T {
    kotlin.contracts.contract {
        callsInPlace(block, kotlin.contracts.InvocationKind.EXACTLY_ONCE)
    }
    lock.lock()
    return try {
        block()
    } finally {
        lock.unlock()
    }
}

internal expect class CascadeAtomicInt(initial: Int) {
    fun get(): Int
    fun incrementAndGet(): Int
    fun getAndIncrement(): Int
}

internal expect class CascadeAtomicBoolean(initial: Boolean) {
    fun get(): Boolean
    fun compareAndSet(expected: Boolean, newValue: Boolean): Boolean
}

internal expect class CascadeAtomicRef<T>(initial: T) {
    fun get(): T
    fun compareAndSet(expected: T, newValue: T): Boolean
}

internal expect fun monotonicTimeNanos(): Long

internal expect class CascadeConcurrentMap<K : Any, V : Any>() {
    operator fun get(key: K): V?
    operator fun set(key: K, value: V)
    fun computeIfAbsent(key: K, mappingFunction: (K) -> V): V
    fun putIfAbsent(key: K, value: V): V?
    fun remove(key: K, value: V): Boolean
    fun valuesSnapshot(): List<V>
}

internal expect class CascadeConcurrentSet<T : Any>() {
    fun add(element: T): Boolean
    fun snapshot(): Set<T>
}

internal expect class CascadeIdentitySet<T : Any>() {
    fun add(element: T): Boolean
    fun isEmpty(): Boolean
    fun drainAll(): List<T>
}

internal expect class CascadeCopyOnWriteList<T>() {
    fun add(element: T)
    fun toList(): List<T>
}
