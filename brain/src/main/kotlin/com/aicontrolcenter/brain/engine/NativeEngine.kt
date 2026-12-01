package com.aicontrolcenter.brain.engine

/**
 * The engine process's door into the model server library (brain/src/main/cpp/brain_jni.cpp, built
 * and committed by tools/brain/build-native.sh). Used in an engine process only: loading it pulls
 * the server's libraries, which the app's main process never needs.
 */
internal object NativeEngine {
    /** The library's name on disk is `lib<NAME>.so`. */
    const val NAME: String = "aicc_brain"

    /** Loads the library. Throws [UnsatisfiedLinkError] when this build has none for the phone's processor. */
    fun load() {
        System.loadLibrary(NAME)
    }

    /** Sends everything native code prints into the pipe with this writing end. 0 when done. */
    @JvmStatic external fun redirectOutput(fd: Int): Int

    /**
     * Loads the code for this phone's processor: the best one found in [directory], or exactly [onlyFile] when set.
     * Returns how many were registered.
     */
    @JvmStatic external fun loadBackends(directory: String, onlyFile: String?): Int

    /** What the loaded processor code uses of this processor. */
    @JvmStatic external fun systemInfo(): String?

    /** Runs the server and returns its code when it has stopped. Blocks for the engine's whole life. */
    @JvmStatic external fun run(arguments: Array<String>): Int

    /** Asks a running server to stop. Does nothing before the model is loaded. */
    @JvmStatic external fun stop()
}
