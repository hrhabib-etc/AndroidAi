# AndroidAi Gateway

**হালকা, পুরো native Android app — ফোনের নিজের CPU-তেই GGUF মডেল চালায়, আর একই Wi-Fi-তে থাকা অন্য যেকোনো ডিভাইস (PC, ল্যাপটপ, অন্য ফোন, ট্যাব) যাতে সেই মডেল ব্যবহার করতে পারে তার জন্য OpenAI-compatible API endpoint expose করে।**

কোনো cloud নেই, কোনো বাইরের সার্ভার নেই। মডেলটা তোমার ফোনেই চলে, উত্তরও ফোন থেকেই আসে।

## কী কী আছে

- **On-device inference (llama.cpp + GGUF)** — ফোনের CPU (NEON) দিয়ে সরাসরি মডেল রান। মডেল সাইজ/কনটেক্সট/থ্রেড ফোনের RAM ও কোর অনুযায়ী অ্যাপ নিজে recommendation দেয়।
- **AI Gateway HTTP server** — জিরো-ডিপেন্ডেন্স Kotlin HTTP সার্ভার (`ServerSocket`), OpenAI API-এর মতো ফরম্যাট:
  - `POST /v1/chat/completions` — streaming (SSE) ও non-streaming দুটোই
  - `POST /v1/completions`
  - `GET /v1/models`, `GET /v1/device`, `GET /health`
  - `GET /` — যেকোনো ব্রাউজারে খুললেই chat playground (অন্য ডিভাইসে কিছু install করতে হবে না)
- **Foreground service** — স্ক্রিন বন্ধ থাকলেও সার্ভার বেঁচে থাকে, wake-lock + Wi-Fi lock, notification থেকে Stop।
- **মডেল download/import** — অ্যাপের ভেতর থেকে preset model download (Qwen2.5 0.5B/1.5B/3B/7B Q4_K_M), অথবা SAF file picker দিয়ে নিজের যেকোনো `.gguf` import।
- **API key auth** (ঐচ্ছিক, recommended) — `Authorization: Bearer <key>`।
- **In-app test chat + live log** — সার্ভার চালু করার আগেই ফোনের ভেতর test করা যায়।
- **সত্যিকারের হালকা** — runtime dependency **শূন্য**: framework Activity/Views + Kotlin stdlib only। কোনো AndroidX, কোনো Gson/OkHttp/NanoHTTPD নেই। JSON parser-ও নিজের (pure Kotlin, JVM unit-testable)।

## Architecture

```
┌──────────────────────────── phone ────────────────────────────┐
│  MainActivity (UI)                                            │
│      │  DeviceProfile → ModelCatalog recommendation           │
│      ▼                                                        │
│  ModelStore ──files/models/*.gguf                             │
│      │                                                        │
│  GatewayService (foreground)                                  │
│      └── AiGatewayServer  (0.0.0.0:8080, pure Kotlin HTTP)    │
│              │                                                │
│              ▼                                                │
│  LlamaEngine (Kotlin) ──JNI──► llama_jni.cpp ──► llama.cpp    │
│                                   (CPU inference, GGUF)       │
└──────────────────────────────┬────────────────────────────────┘
                               │  same Wi-Fi (LAN)
        ┌──────────┬───────────┼────────────┬───────────┐
        ▼          ▼           ▼            ▼           ▼
      browser    PC (curl/   OpenAI SDK   অন্য ফোন    Node/Python
      playground  Python/Node)  clients
```

## ফোনের কনফিগারেশন অনুযায়ী মডেল

অ্যাপ চালু হলেই আসল RAM, CPU core, ABI পড়ে নিচের টেবিল অনুযায়ী recommendation দেখায় (context size ও thread-ও সেট করে দেয় — বদলানো যায়):

| ফোনের মোট RAM | Recommended মডেল | ডাউনলোড সাইজ (প্রায়) | Context |
|---|---|---|---|
| < 4.5 GB | Qwen2.5 0.5B Instruct Q4_K_M | ~397 MB | 4096 |
| 4.5 – 7 GB | Qwen2.5 1.5B Instruct Q4_K_M | ~0.99 GB | 2048–4096 |
| 7 – 10 GB | Qwen2.5 3B Instruct Q4_K_M | ~1.93 GB | 2048–4096 |
| ≥ 10 GB | Qwen2.5 7B Instruct Q4_K_M | ~4.69 GB | 4096 |

Threads = cores − 1 (সর্বোচ্চ 8), যাতে UI/server-এর জন্য একটা কোর ফাঁকা থাকে আর over-subscription-এ গরম না হয়। GPU offload ইচ্ছে করে বন্ধ রাখা হয়েছে: ফোনের Mali/Adreno-তে llama.cpp Vulkan offload chipset ভেদে অস্থির, CPU NEON সব জায়গায় ভরসাযোগ্য।

> মডেল ফাইলগুলো APK-তে bundle করা হয়নি (প্রতিটাই শত শত MB)। প্রথমবার অ্যাপ থেকে download করো, ফোনের app-private storage-এ থাকে।

## Quick start (Android Studio)

1. এই repo clone করো:
   ```bash
   git clone https://github.com/hrhabib-etc/AndroidAi.git
   cd AndroidAi
   ```
2. **Native engine-এর জন্য llama.cpp আনো** (একবারই):
   ```bash
   bash scripts/fetch-llama.sh        # Windows: scripts\fetch-llama.ps1
   ```
   এটা pinned tag `b13723` clone করে `app/src/main/cpp/llama.cpp/`-এ রাখে। (অথবা `git submodule update --init --recursive`।)
3. Folder-টা **Android Studio**-তে খোলো, Gradle sync হতে দাও (JDK 17, Android SDK Platform 34, NDK + CMake Studio নিজেই suggest করবে/install করবে)।
4. ফোনে (USB debugging) **Run** চাপো — অথবা command line:
   ```bash
   ./gradlew :app:assembleDebug
   # APK: app/build/outputs/apk/debug/app-debug.apk
   ```
5. অ্যাপে: **Download model** (recommended preset) → **Load model** → **Start gateway server**। স্ক্রিনে endpoint দেখাবে, যেমন `http://192.168.1.50:8080/v1/chat/completions`।

> ⚠️ `fetch-llama.sh` না চালালে APK তৈরি হবে, সার্ভারও চলবে, কিন্তু native engine হবে stub — generation কাজ করবে না, অ্যাপে পরিষ্কার করে সেটা বলা থাকবে। আসল inference-এর জন্য ধাপ 2 জরুরি।

### GitHub Actions-এ APK

`.github/workflows/build-apk.yml` আছে: push/PR-এ unit test + real llama.cpp engine সহ debug APK build করে artifact হিসেবে upload করে।

### Auto release (build → auto tag → publish)

`.github/workflows/release.yml` পুরো pipeline টা অটোমেটিক করে:

- **main-এ push** → test + build → latest tag থেকে patch bump করে নতুন tag (যেমন `v1.0.1`) → GitHub Release তৈরি করে APK + SHA256 checksum publish করে
- **`vX.Y.Z` tag push** → ঠিক সেই version-এর APK বানিয়ে release publish করে
- **Manual run** (Actions tab → "Build, Tag & Publish Release" → Run workflow) → যেকোনো branch থেকে, ঐচ্ছিকভাবে version দিয়ে (`v1.2.3` বা `1.2.3` দুটোই চলবে), prerelease flag সহ release কাটা যায়। Version খালি দিলে auto-bump হয় (প্রথমবার `v1.0.0`)।
- Version auto tag থেকে আসে: `versionName = X.Y.Z`, `versionCode = X*10000 + Y*100 + Z` — ফাইলে হাতে edit করতে হয় না, CI `-PversionName/-PversionCode` pass করে।
- **Signing ঐচ্ছিক:** repo secrets-এ `ANDROID_RELEASE_KEYSTORE_BASE64`, `ANDROID_RELEASE_KEYSTORE_PASSWORD`, `ANDROID_RELEASE_KEY_ALIAS`, `ANDROID_RELEASE_KEY_PASSWORD` সেট করলে signed release APK publish হবে; না করলে installable debug APK publish হয় (testing-এর জন্য)।

## অন্য ডিভাইস থেকে connect করা

ফোন আর ক্লায়েন্ট ডিভাইস **একই Wi-Fi/LAN**-এ থাকতে হবে। অ্যাপের Server card-এ endpoint URL আর IP দেখায় (IP বদলালে অ্যাপের status প্রতি 2 সেকেন্ডে refresh হয়)।

| Endpoint | কাজ |
|---|---|
| `GET http://<phone-ip>:8080/` | Browser chat playground |
| `GET http://<phone-ip>:8080/health` | লiveness + মডেল/device status (auth ছাড়া) |
| `GET /v1/models` | মডেল list (OpenAI format) |
| `GET /v1/device` | ফোনের profile + recommended model |
| `POST /v1/chat/completions` | Chat — `"stream": true` দিলে SSE streaming |
| `POST /v1/completions` | Raw text completion |

### curl

```bash
BASE=http://192.168.1.50:8080     # তোমার ফোনের IP বসাও
KEY=sk-androidai-...              # অ্যাপে generate করা key (সেট না থাকলে বাদ দাও)

curl -s $BASE/health
curl -s -H "Authorization: Bearer $KEY" $BASE/v1/models

# normal chat
curl -s -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"model":"androidai-local","messages":[{"role":"user","content":"Hello!"}],"max_tokens":256}' \
  $BASE/v1/chat/completions

# streaming (token by token)
curl -sN -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"messages":[{"role":"user","content":"Write a haiku about rain."}],"stream":true}' \
  $BASE/v1/chat/completions
```

### Python (stdlib দিয়ে তৈরি ready client আছে: [`examples/python_client.py`](examples/python_client.py))

```bash
ANDROIDAI_SERVER=http://192.168.1.50:8080 ANDROIDAI_API_KEY=sk-androidai-... \
  python3 examples/python_client.py "Explain gravity in one sentence"
python3 examples/python_client.py --stream "Write a haiku about rain"
```

### Official OpenAI Python SDK দিয়েও চলবে

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://192.168.1.50:8080/v1",   # <-- এই ফোনটা base_url
    api_key="sk-androidai-...",               # অ্যাপে generate করা key
)
for chunk in client.chat.completions.create(
    model="androidai-local",                 # আসল id: GET /v1/models থেকে নাও
    messages=[{"role": "user", "content": "Hello from my PC!"}],
    stream=True,
):
    print(chunk.choices[0].delta.content or "", end="", flush=True)
```

Node.js-এর জন্য [`examples/node_client.mjs`](examples/node_client.mjs) আর সব curl উদাহরণ [`examples/curl-examples.sh`](examples/curl-examples.sh)-এ আছে।

### Request/response shape (OpenAI-compatible)

Non-streaming response:

```json
{
  "id": "chatcmpl-9f2c...",
  "object": "chat.completion",
  "created": 1798311606,
  "model": "qwen2.5-1.5b-instruct-q4_k_m.gguf",
  "choices": [{
    "message": {"role": "assistant", "content": "Hello, world!"},
    "finish_reason": "stop"
  }],
  "usage": {"prompt_tokens": 12, "completion_tokens": 3, "total_tokens": 15}
}
```

Streaming-এ chunk chunk `data: {...}` SSE event আসে, শেষে `data: [DONE]`। Error-ও OpenAI format-এ: `{"error": {"message": "...", "type": "...", "code": "..."}}` (401 ভুল/অনুপস্থিত key, 503 মডেল load করা নেই, 400 ভুল JSON)।

Supported request fields: `messages[]` (role/content; content array-of-parts হলেও text part নেওয়া হয়), `temperature`, `top_p`, `top_k`, `max_tokens` (সর্বোচ্চ 4096-এ capped), `stream`। Chat template: Qwen-এর ChatML আর Llama-3 header — দুটোই builder-এ আছে ([`PromptBuilder.kt`](app/src/main/java/com/hrhabib/androidai/inference/PromptBuilder.kt))।

## নিরাপত্তা — অবশ্যই পড়ো

- সার্ভার `0.0.0.0`-তে bind করে, মানে **একই network-এর সবাই** connect করতে পারবে। API key সেট করো (অ্যাপে এক tap-এ generate হয়)।
- **কখনোই router port-forward করে internet-এ expose করো না।** এটা LAN/localhost-এর জন্য তৈরি gateway, HTTPS/internet-facing server নয়।
- Key কারো সাথে share করলে সে তোমার ফোনের CPU/RAM ব্যবহার করতে পারবে — key বদলালেই পুরনো key অকার্যকর।

## Performance টিপস

- লম্বা generation-এর সময় **charger-এ রাখো**; তাপ (`thermal throttling`) কমলে গতি অনেক বেড়ে যায়।
- RAM কম হলে context কমাও (2048) — KV cache-ই বড় খরচ।
- Thread বাড়ালেই গতি বাড়ে না সবসময়: `cores−1` থেকে শুরু করো, ফোন গরম হলে thermal limit-ই আসল বাধা।
- Battery-saver/on-break মোডে সার্ভার মেরে ফেললে Android Settings → Apps → AndroidAi Gateway → Battery → **Unrestricted** করে দাও।
- একসাথে একটাই generation চলে (একটা llama context) — এটা ইচ্ছাকৃত: ফোনে parallel inference করলে RAM/heat দুটোই বিস্ফোরিত।

## Project structure

```
app/src/main/java/com/hrhabib/androidai/
├── MainActivity.kt            # পুরো UI (framework Views, programmatic)
├── DeviceProfile.kt           # pure: phone profile + model recommendation rules
├── ModelStore.kt              # pure-ish: download/import/manage .gguf files
├── inference/
│   ├── InferenceEngine.kt     # engine contract (chat + raw generation, streaming callback)
│   ├── LlamaEngine.kt         # Kotlin side of the JNI engine (singleton EngineHolder)
│   ├── NativeLlama.kt         # JNI declarations + TokenSink callback
│   └── PromptBuilder.kt       # pure: ChatML / Llama-3 prompt building
├── server/
│   ├── AiGatewayServer.kt     # pure: OpenAI-compatible HTTP gateway (ServerSocket)
│   ├── Json.kt                # pure: dependency-free JSON parser/writer
│   └── WebUi.kt               # browser playground served at GET /
├── service/GatewayService.kt  # foreground service, wake/wifi locks, notification
└── util/
    ├── AndroidDeviceInfo.kt   # আসল ফোনের RAM/cores/ABI পড়ে
    ├── NetworkInfo.kt         # LAN IP খোঁজা
    └── LogBus.kt              # in-app log

app/src/main/cpp/
├── CMakeLists.txt             # llama.cpp থাকলে real engine, না থাকলে stub
├── llama_jni.cpp              # JNI implementation (llama.cpp b13723 API)
└── stub_jni.cpp               # fallback stub (same JNI surface)
```

`DeviceProfile`, `server/`, `inference/` (NativeLlama ছাড়া) অংশে কোনো Android import নেই — তাই এগুলো plain JVM-এ unit test চলে: [`app/src/test/`](app/src/test/java/com/hrhabib/androidai/) (`./gradlew :app:testDebugUnitTest`)।

## Native build নোট

- llama.cpp pin: **b13723** (`scripts/fetch-llama.sh` / git submodule)। JNI bridge এই version-এর API-তে লেখা (`llama_init_from_model`, `llama_batch_ext_*`, sampler chain)। অন্য tag নিলে API বদলালে `llama_jni.cpp` আপডেট লাগতে পারে।
- NDK + CMake লাগবে (Android Studio-র bundled 3.22.1 যথেষ্ট)। ABI: `arm64-v8a` + `x86_64` (emulator-এর জন্য)।
- `gradle.properties`-এ `androidai.native=false` করলে native build skip হয় (দ্রুত Kotlin-only build/debug)।
- CPU-only by design (`n_gpu_layers = 0`) — কারণটা উপরে আছে।

## Troubleshooting

| সমস্যা | সমাধান |
|---|---|
| "Native engine NOT built" | `bash scripts/fetch-llama.sh` চালিয়ে rebuild করো (NDK লাগবে)। |
| Model load fail / অ্যাপ বন্ধ হয়ে যায় | মডেল বড়/ context বেশি — এক size ছোট মডেল নাও বা context 2048 করো। Storage-এ জায়গা আছে কিনা দেখো। |
| অন্য ডিভাইস থেকে connect হয় না | একই Wi-Fi-তে আছে তো? অ্যাপে Start চাপা হয়েছে তো? IP বদলে থাকতে পারে — অ্যাপের endpoint দেখে নাও। Hotspot-এ phone-এর IP hotspot gateway হয় (সাধারণত `192.168.x.1`)। |
| `401` | `Authorization: Bearer <key>` header-এ অ্যাপের key-টা পাঠাও। |
| `503 model_not_loaded` | অ্যাপে মডেল Download → Load করো তারপর request পাঠাও। |
| খুব ধীরে token আসে | Charger-এ দাও, ফোন ঠান্ডা করো, ছোট মডেল/কম context চেষ্টা করো। 0.5B/1.5B ফোনে সবচেয়ে দ্রুত। |
| Download আটকে যায় | `.part` ফাইল থেকে resume হয় না — বাতিল করে আবার download করো। Storage-এ অন্তত মডেলের দ্বিগুণ জায়গা রাখো। |

## সীমাবদ্ধতা (v1)

- একবারে একটা মডেল, একটাই generation (মোবাইলের তাপ/RAM বাস্তবতা)।
- CPU-only inference; embeddings endpoint নেই (chat/completions-ই মূল পথ)।
- Chat template: ChatML (Qwen ইত্যাদি) + Llama-3; অন্য template-এর GGUF-এ raw prompt হিসেবে আংশিক চলতে পারে।
- মডেল APK-র বাইরে থাকে — প্রথম ব্যবহারে download/import লাগবেই।

---

তৈরি: Kotlin + llama.cpp (GGUF) + একদম খাঁটি Android framework — কোনো cloud, কোনো tracking, কোনো বাইরের সার্ভার ছাড়াই তোমার ফোনটাই AI server। 📱 → 💻
