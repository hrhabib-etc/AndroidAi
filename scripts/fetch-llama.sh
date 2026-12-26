#!/usr/bin/env bash
# Fetch the pinned llama.cpp sources into app/src/main/cpp/llama.cpp so the
# native build produces the REAL on-device engine instead of the stub.
#
# The JNI bridge (app/src/main/cpp/llama_jni.cpp) is written against the
# llama.cpp b13723 API (llama_init_from_model, llama_batch_ext_*,
# llama_sampler_chain_*). Override with LLAMA_TAG=<tag> to try another tag
# (API changes may then require JNI adjustments).
set -euo pipefail

TAG="${LLAMA_TAG:-b13723}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/app/src/main/cpp/llama.cpp"

if [ -f "$DEST/CMakeLists.txt" ]; then
    echo "llama.cpp already present at $DEST (skipping)."
    exit 0
fi

echo "Cloning llama.cpp @$TAG into $DEST ..."
rm -rf "$DEST"
git clone --depth 1 --branch "$TAG" https://github.com/ggml-org/llama.cpp "$DEST"
# Detach from upstream git metadata: the folder is now vendored sources,
# kept out of this repo by .gitignore.
rm -rf "$DEST/.git"

echo "Done. Now build in Android Studio (it will invoke CMake + NDK) or:"
echo "  ./gradlew :app:assembleDebug"
