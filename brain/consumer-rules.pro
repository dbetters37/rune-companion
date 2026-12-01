# The engine process calls into the model server library through these methods; the library finds them by name.
-keepclasseswithmembernames class com.aicontrolcenter.brain.engine.NativeEngine {
    native <methods>;
}
