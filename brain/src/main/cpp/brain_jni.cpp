// The engine process's door into the model server library (libllama-server-impl.so).
//
// One engine process runs one server, once: the library keeps process-wide state, so a second start
// in the same process is refused here and the app starts a fresh process instead.
//
// Built by tools/brain/build-native.sh (not by Gradle) and committed next to the libraries it calls.
// It uses nothing of the C++ library but exceptions, so that a fault the server throws ends as a
// return code and not as the end of the process.

#include <jni.h>

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <unistd.h>

// From libllama-server-impl.so (tools/server/server.cpp). C++ linkage, as the library exports them.
int llama_server(int argc, char ** argv);
void llama_server_terminate();

extern "C" {
// From libggml.so (ggml-backend.h).
typedef struct ggml_backend_reg * ggml_backend_reg_t;
ggml_backend_reg_t ggml_backend_load(const char * path);
void ggml_backend_load_all_from_path(const char * dir_path);
size_t ggml_backend_reg_count(void);
// From libllama.so (llama.h).
const char * llama_print_system_info(void);
}

namespace {

std::atomic<bool> g_started{false};

// A copy of a Java string the server may keep for the life of the process.
char * copy_utf(JNIEnv * env, jstring text) {
    if (text == nullptr) {
        return strdup("");
    }
    const char * chars = env->GetStringUTFChars(text, nullptr);
    char * copy = strdup(chars != nullptr ? chars : "");
    if (chars != nullptr) {
        env->ReleaseStringUTFChars(text, chars);
    }
    return copy;
}

} // namespace

extern "C" {

// Sends everything the native code prints (the server's own log) into the pipe whose writing end is
// `fd`; the engine process reads the other end, filters it and keeps it in its log file. Returns 0
// when both streams were redirected.
JNIEXPORT jint JNICALL
Java_com_aicontrolcenter_brain_engine_NativeEngine_redirectOutput(JNIEnv *, jclass, jint fd) {
    if (fd < 0) {
        return -1;
    }
    fflush(stdout);
    fflush(stderr);
    if (dup2(fd, STDOUT_FILENO) < 0 || dup2(fd, STDERR_FILENO) < 0) {
        return -2;
    }
    setvbuf(stdout, nullptr, _IOLBF, 0);
    setvbuf(stderr, nullptr, _IONBF, 0);
    return 0;
}

// Loads the code for this phone's processor. With `only_file` set, exactly that library (safe mode:
// the baseline that every processor of this kind runs); otherwise the best one found in `dir`, the
// folder the app's native libraries were unpacked to. Returns how many were registered (0: none).
JNIEXPORT jint JNICALL
Java_com_aicontrolcenter_brain_engine_NativeEngine_loadBackends(JNIEnv * env, jclass, jstring dir, jstring only_file) {
    try {
        if (only_file != nullptr) {
            char * path = copy_utf(env, only_file);
            ggml_backend_load(path);
            free(path);
        } else {
            char * path = copy_utf(env, dir);
            ggml_backend_load_all_from_path(path);
            free(path);
        }
        return static_cast<jint>(ggml_backend_reg_count());
    } catch (...) {
        return -1;
    }
}

// What the loaded processor code uses of this processor ("NEON = 1 | DOTPROD = 1 | ..."), or null.
JNIEXPORT jstring JNICALL
Java_com_aicontrolcenter_brain_engine_NativeEngine_systemInfo(JNIEnv * env, jclass) {
    try {
        const char * info = llama_print_system_info();
        return info != nullptr ? env->NewStringUTF(info) : nullptr;
    } catch (...) {
        return nullptr;
    }
}

// Runs the server with these arguments and returns when it has stopped: 0 after a clean stop, the
// server's own code when it refused its settings or the model file, -100 for a second start in this
// process, -101 for bad arguments and -102 for a fault the server threw.
JNIEXPORT jint JNICALL
Java_com_aicontrolcenter_brain_engine_NativeEngine_run(JNIEnv * env, jclass, jobjectArray arguments) {
    if (arguments == nullptr) {
        return -101;
    }
    if (g_started.exchange(true)) {
        return -100;
    }
    const jsize count = env->GetArrayLength(arguments);
    // Never freed: the server keeps pointers into its arguments, and the process ends when it stops.
    char ** argv = static_cast<char **>(calloc(static_cast<size_t>(count) + 2, sizeof(char *)));
    if (argv == nullptr) {
        return -101;
    }
    argv[0] = strdup("brain");
    for (jsize i = 0; i < count; i++) {
        jstring item = static_cast<jstring>(env->GetObjectArrayElement(arguments, i));
        argv[i + 1] = copy_utf(env, item);
        if (item != nullptr) {
            env->DeleteLocalRef(item);
        }
    }
    int result;
    try {
        result = llama_server(static_cast<int>(count) + 1, argv);
    } catch (...) {
        result = -102;
    }
    fflush(stdout);
    fflush(stderr);
    return result;
}

// Asks a running server to stop. It only listens once the model is loaded; before that the engine
// process ends itself instead.
JNIEXPORT void JNICALL
Java_com_aicontrolcenter_brain_engine_NativeEngine_stop(JNIEnv *, jclass) {
    try {
        llama_server_terminate();
    } catch (...) {
    }
}

} // extern "C"
