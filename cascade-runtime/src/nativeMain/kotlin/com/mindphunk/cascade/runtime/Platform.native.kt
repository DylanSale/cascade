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

@file:OptIn(
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class,
)

package com.mindphunk.cascade.runtime

import kotlinx.cinterop.alloc
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import platform.posix.PTHREAD_MUTEX_RECURSIVE
import platform.posix.pthread_mutex_destroy
import platform.posix.pthread_mutex_init
import platform.posix.pthread_mutex_lock
import platform.posix.pthread_mutex_t
import platform.posix.pthread_mutex_unlock
import platform.posix.pthread_mutexattr_destroy
import platform.posix.pthread_mutexattr_init
import platform.posix.pthread_mutexattr_settype
import platform.posix.pthread_mutexattr_t
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.native.ref.createCleaner
import kotlin.time.TimeSource

private val nativeMonotonicOrigin = TimeSource.Monotonic.markNow()

private class NativeMutexHandle {
    val mutex: pthread_mutex_t = nativeHeap.alloc()
    val attr: pthread_mutexattr_t = nativeHeap.alloc()

    init {
        pthread_mutexattr_init(attr.ptr)
        @Suppress("REDUNDANT_CALL_OF_CONVERSION_METHOD")
        val recursiveType: Int = PTHREAD_MUTEX_RECURSIVE.toInt()
        pthread_mutexattr_settype(attr.ptr, recursiveType)
        pthread_mutex_init(mutex.ptr, attr.ptr)
    }

    fun dispose() {
        pthread_mutex_destroy(mutex.ptr)
        pthread_mutexattr_destroy(attr.ptr)
        nativeHeap.free(mutex)
        nativeHeap.free(attr)
    }
}

internal actual class CascadeLock actual constructor() {
    private val handle = NativeMutexHandle()

    @Suppress("unused")
    private val cleaner = createCleaner(handle) { it.dispose() }

    actual fun lock() {
        pthread_mutex_lock(handle.mutex.ptr)
    }

    actual fun unlock() {
        pthread_mutex_unlock(handle.mutex.ptr)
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
