package com.seifa.sensor

/**
 * A fixed-capacity ring buffer: once full, each [add] overwrites the oldest
 * element instead of growing the underlying storage.
 *
 * Sensor collection runs for the app's entire lifetime (hours at a time). A
 * plain `MutableList` that only ever appends would grow without bound —
 * exactly the "slow leak until OOM" failure mode. Because this buffer's
 * backing array is allocated once at [capacity] and never resized, memory
 * usage is constant no matter how long collection runs.
 */
class CircularBuffer<T>(private val capacity: Int) {

    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    private val elements = arrayOfNulls<Any?>(capacity)
    private var writeIndex = 0
    private var size = 0

    // Guards writeIndex/size so a concurrent add() (sensor callback thread)
    // and toList() (consumer thread) never observe a half-updated buffer.
    private val lock = Any()

    /** Number of elements currently stored (never exceeds [capacity]). */
    val currentSize: Int get() = synchronized(lock) { size }

    fun add(value: T) {
        synchronized(lock) {
            elements[writeIndex] = value
            writeIndex = (writeIndex + 1) % capacity
            if (size < capacity) size++
        }
    }

    /**
     * Returns all stored elements, oldest first.
     *
     * Before the buffer has wrapped, element 0 is simply the oldest. Once it
     * wraps (size == capacity), `writeIndex` is the slot about to be
     * overwritten next — which is exactly the oldest surviving element.
     * Walking `capacity` slots starting there (mod capacity) reconstructs
     * chronological order without ever shifting array contents.
     */
    fun toList(): List<T> = synchronized(lock) {
        val startIndex = if (size < capacity) 0 else writeIndex
        @Suppress("UNCHECKED_CAST")
        List(size) { i -> elements[(startIndex + i) % capacity] as T }
    }
}
