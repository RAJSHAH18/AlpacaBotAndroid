#include <jni.h>
#include <string>
#include "solver_engine.hpp"

extern "C" JNIEXPORT jstring JNICALL
Java_com_alpaca_bot_NativeSolver_solveNative(JNIEnv* env, jobject /*thiz*/, jstring inputStr) {
    if (inputStr == nullptr) {
        return env->NewStringUTF("");
    }
    const char* raw = env->GetStringUTFChars(inputStr, nullptr);
    if (raw == nullptr) {
        return env->NewStringUTF("");
    }
    std::string input(raw);
    env->ReleaseStringUTFChars(inputStr, raw);

    std::string output;
    try {
        output = alpaca::solve_from_text(input);
    } catch (...) {
        output = "";
    }
    return env->NewStringUTF(output.c_str());
}
