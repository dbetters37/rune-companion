package com.aicontrolcenter.device.brain

import java.io.File
import java.io.InputStream

/*
 * What the model store needs from the phone, each as a small interface so the store itself is plain Kotlin and its
 * tests run on the JVM with a test's own network, disk and files. The Android side is in AndroidModelFilePlatform.kt.
 */

/** What kind of connection the phone has now. */
enum class ConnectionKind {
    NONE,

    /** Wi-Fi or another connection that does not cost per byte. */
    UNMETERED,

    /** Mobile data, or any connection Android marks as costing per byte. */
    METERED,
}

/** Asked before a download starts and while it waits. */
fun interface ModelNetwork {
    fun kind(): ConnectionKind
}

/** Free room, in bytes, on the storage that holds [folder]. */
fun interface FreeSpace {
    fun freeBytes(folder: File): Long
}

/** A file the owner picked in the system's file picker, read through Android's content resolver. */
interface PickedFiles {
    /** The file's display name and its size in bytes (null when the other app does not say), or null when it cannot be read. */
    fun describe(contentUri: String): Pair<String, Long?>?

    /** Opens the file for reading. Throws an IOException or a SecurityException when it cannot. */
    fun open(contentUri: String): InputStream

    /** No file picker: every picked file is unreadable. */
    object None : PickedFiles {
        override fun describe(contentUri: String): Pair<String, Long?>? = null

        override fun open(contentUri: String): InputStream = throw java.io.IOException("No file picker in this build.")
    }
}

/**
 * Keeps the phone's processor (and Wi-Fi) awake while a transfer runs, so it goes on with the screen off. [hold] is
 * called when a transfer starts and the returned handle closed when it ends; [renew] while it runs.
 */
interface TransferHolds {
    fun hold(): Handle

    interface Handle : AutoCloseable {
        /** Called now and then while bytes arrive: a hold taken with a time-out is taken again. */
        fun renew() {}

        override fun close()
    }

    /** Holds nothing: tests, and phones where the hold cannot be taken. */
    object None : TransferHolds {
        override fun hold(): Handle = object : Handle {
            override fun close() {}
        }
    }
}
