#pragma once

#include "zygisk.hpp"
#include "liminspace_config.h"

namespace liminspace::recorder {

// A read owned by the replacement must bypass both existing LiminSpace read hooks.
using Read = jint (*)(JNIEnv*, jobject, jmethodID, jshortArray, jint);
using Config = bool (*)(DspConfig&);

void install(zygisk::Api*, JNIEnv*, Read, Config);

} // namespace liminspace::recorder
