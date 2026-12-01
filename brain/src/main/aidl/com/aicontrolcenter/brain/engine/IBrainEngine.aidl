package com.aicontrolcenter.brain.engine;

import android.os.Bundle;

/**
 * What the app asks of one engine process (":brain0" or ":brain1"). Only numbers and short texts cross: the settings
 * an engine is started with and what it says about itself. Nothing an engine is asked or answers passes here; that
 * travels over the engine's own channel.
 */
interface IBrainEngine {
    /** The engine process's id, so the app can end a process that does not stop and ask Android why it ended. */
    int pid();

    /** Starts the engine with these settings (EngineRequest as a bundle). False when this process has started one before. */
    boolean start(in Bundle request);

    /** Asks the engine to stop; its process ends itself within moments either way. */
    oneway void stop();

    /** What the engine is doing (EngineState as a bundle). */
    Bundle state();
}
