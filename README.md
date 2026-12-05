# Hydride

**Hybrid on-device / cloud LLM routing for Android.** Hydride tries Gemini Nano on the device first and falls back to Claude or OpenAI in the cloud only when it has to. Before any request leaves the device, it masks personal data, then restores it in the reply.

```kotlin
val hydride = Hydride {
    provider(GeminiNanoProvider())                              // on-device, via AICore
    provider(ClaudeProvider(apiKey = token, baseUrl = proxyUrl)) // cloud fallback
}

val reply = hydride.generate("Summarise this email: …")
reply.location   // ON_DEVICE or CLOUD
reply.attempts   // every provider tried, and why it was skipped or failed
```

<p align="center"><img src="docs/screenshots/01-home.png" width="260" alt="Hydride sample app" /></p>

## Why

On-device models are private, free and work offline, but they don't run on every phone and they are weaker than cloud models. Cloud models are strong, but every call costs money and sends user data off the device. Hydride gives an app both, with one API:

| Capability | What it does |
|---|---|
| **On-device first** | Routes to Gemini Nano (ML Kit GenAI Prompt API / AICore) when the device supports it and the model is downloaded. |
| **Cloud fallback** | Falls back to Claude (official Anthropic Java SDK) or OpenAI when Nano is unavailable, errors, times out, or returns invalid structured output. |
| **PII masking** | Replaces emails, phone numbers, card numbers (Luhn-checked), IBANs (mod-97), SSNs, IPs, API keys, and optionally Aadhaar (Verhoeff) and PAN with placeholders such as `<EMAIL_1>` before a cloud call, then restores the originals in the reply. On-device calls see the raw text, because nothing leaves the device. |
| **Response caching** | In-memory LRU or on-disk cache with a TTL, keyed by a SHA-256 hash of the request. |
| **Structured output** | `generateStructured<T>()` derives a strict JSON Schema from any `@Serializable` class. Claude and OpenAI enforce the schema server-side. For Nano, Hydride puts the schema in the prompt, pulls the JSON out of the reply, and validates it. |
| **Observability** | Every result lists each attempt with its outcome, its duration and the exact prompt that left the device. |

## Modules

| Artifact | Platform | Purpose |
|---|---|---|
| `hydride-core` | JVM | Router, PII masking, caching, JSON Schema generation. No Android dependency. |
| `hydride-gemini-nano` | Android (minSdk 26) | `GeminiNanoProvider`, built on `com.google.mlkit:genai-prompt` |
| `hydride-anthropic` | JVM | `ClaudeProvider`, built on `com.anthropic:anthropic-java` |
| `hydride-openai` | JVM | `OpenAiProvider`, built on OkHttp. Works with the Chat Completions API or any compatible endpoint. |
| `sample` | Android | Compose demo app |

Pick the modules you need. An app that only wants Nano with Claude as the fallback never pulls in the OpenAI module.

## Install

```kotlin
// settings.gradle.kts → repositories { mavenCentral() }
dependencies {
    implementation("io.github.shekharpande.hydride:hydride-gemini-nano:0.1.0")
    implementation("io.github.shekharpande.hydride:hydride-anthropic:0.1.0")
}
```

<details>
<summary>Via JitPack instead</summary>

```kotlin
// settings.gradle.kts → repositories { maven("https://jitpack.io") }
implementation("com.github.shekharpande.hydride:hydride-gemini-nano:v0.1.0")
```
</details>

## Usage

### Routing

```kotlin
val hydride = Hydride {
    provider(GeminiNanoProvider())
    provider(ClaudeProvider(apiKey = token, effort = ClaudeEffort.LOW))
    provider(OpenAiProvider(apiKey = token, model = "your-model-id"))

    routing = RoutingPolicy.PREFER_ON_DEVICE // or ON_DEVICE_ONLY, CLOUD_ONLY
    onDeviceTimeout = 30.seconds
    cloudTimeout = 60.seconds
}

// Override the routing policy for one request, e.g. for a screen that handles health data:
hydride.generate(prompt, RequestOptions(routing = RoutingPolicy.ON_DEVICE_ONLY))
```

Under `PREFER_ON_DEVICE`, on-device providers always run first. Cloud providers then run in the order you added them. A provider is **skipped** when it reports itself unavailable, for example when Nano isn't downloaded or an API key is missing. A provider **fails** when it throws, times out, or returns output that doesn't parse. In both cases Hydride moves on to the next provider. If every provider is skipped or fails, `HydrideException.attempts` explains each one.

### Structured output

```kotlin
@Serializable
data class SupportTicket(
    val customerName: String,
    val email: String?,
    val category: Category,
    @LlmDescription("One sentence describing the problem")
    val summary: String,
)

val ticket: SupportTicket = hydride.generateStructured<SupportTicket>(customerMessage).value
```

The generated schema stays within the strict subset that both Claude structured outputs and OpenAI `strict: true` accept:
- every field is required
- `additionalProperties` is false
- nullable fields become `anyOf [T, null]`

Hydride rejects maps, polymorphic types and recursive types when it builds the schema, before any network call, instead of letting them fail at request time.

### PII masking

```kotlin
Hydride {
    piiPolicy = PiiPolicy.MASK   // default; BLOCK refuses cloud calls that contain PII; OFF disables masking
    piiMasker = PiiMasker(PiiDetectors.DEFAULT_WITH_INDIA + RegexPiiDetector("EMPLOYEE_ID", Regex("""EMP-\d{6}""")))
}
```

What the cloud sees for the sample app's prompt:

```
Hi, this is Priya Sharma. I was charged twice for my annual plan on card <CARD_1>.
Please refund one of the charges. You can reach me at <EMAIL_1> or <PHONE_1>.
```

The system prompt tells the model to repeat placeholders exactly. Hydride swaps the originals back into the reply. For structured output, the originals are JSON-escaped first, so a value that contains a quote can't corrupt the document.

> Regex detection catches structured identifiers. It does **not** detect names or addresses. Use `PiiPolicy.BLOCK` or `RoutingPolicy.ON_DEVICE_ONLY` for data that must never leave the device.

### Caching

```kotlin
Hydride {
    cache = FileResponseCache(File(context.cacheDir, "hydride"), ttl = 24.hours) // or InMemoryResponseCache(), or null
}
```

The cache key is computed from the original request, not the masked one, so two prompts that differ only in their PII never share an entry. A cached reply is served only if the current routing policy allows the location that produced it. For example, an `ON_DEVICE_ONLY` request never gets a reply that came from the cloud.

### Gemini Nano lifecycle

```kotlin
val nano = GeminiNanoProvider()
when (nano.status()) {
    NanoStatus.Downloadable -> nano.download().collect { /* Started / Progress / Completed / Failed */ }
    NanoStatus.Available -> nano.warmup()
    else -> Unit // Hydride routes to the cloud
}
```

## Security: don't ship API keys

Anyone can extract a key embedded in an APK. In production, point the cloud providers at your own backend proxy. The proxy adds the real key on the server, and can also rate-limit and authenticate users:

```kotlin
ClaudeProvider(apiKey = shortLivedUserToken, baseUrl = "https://api.yourapp.com/anthropic")
OpenAiProvider(apiKey = shortLivedUserToken, model = "…", baseUrl = "https://api.yourapp.com/openai/v1")
```

The sample app reads keys from `local.properties` only for convenience during local development.

## Claude defaults

`ClaudeProvider` defaults to `claude-opus-5-5` and enables the API's server-side refusal fallback (`fallbacks: "default"`). If a safety classifier declines a request, the API retries it on another model instead of failing. Pass `refusalFallback = false` to turn this off. Use `effort = ClaudeEffort.LOW` to cut latency on interactive screens. Sampling parameters such as `temperature` are sent only to Nano, because current Claude models reject them.

## Sample app

The `sample` module is a single-screen Jetpack Compose app that exercises every feature of the library.

### Screenshots

<p align="center">
  <img src="docs/screenshots/01-home.png" width="300" alt="Sample app home screen: provider status, prompt containing PII, routing and PII policy toggles" />
  &nbsp;&nbsp;
  <img src="docs/screenshots/02-fallback-trace.png" width="300" alt="Route trace after Gemini Nano is skipped on an unsupported device" />
</p>

<p align="center"><sub>
Left: home screen with provider status, a prompt containing PII, and the routing and PII toggles.<br/>
Right: the route trace on an emulator with no AICore and no cloud keys. Hydride skips Gemini Nano and explains why.
</sub></p>

Both screenshots were captured from the sample running on an Android 17 emulator. To capture a successful cloud fallback with the masked prompt shown, add a key to `local.properties` and re-run.

### What the screen shows

| Section | What it shows |
|---|---|
| **Providers** | Gemini Nano status: ready, downloadable (with a **Download model** button and progress), downloading, or not supported. Also lists the cloud providers that have keys configured. |
| **Prompt** | Prefilled with a support message containing a card number, an email address and an Indian phone number, so you can see masking work. |
| **Routing** | `Hybrid` (on-device first, then cloud), `Device only`, or `Cloud only`. Applied per request through `RequestOptions.routing`. |
| **PII before cloud calls** | `Mask`, `Block` or `Off`. Maps to `PiiPolicy`. Uses `PiiDetectors.DEFAULT_WITH_INDIA`, which adds Aadhaar and PAN detection. |
| **Use response cache** | Turns the `FileResponseCache` in `cacheDir/hydride` on or off. Run the same prompt twice to see the **Cached** chip. |
| **Generate** | Free-text generation with `hydride.generate(prompt)`. |
| **Extract ticket** | Structured output with `hydride.generateStructured<SupportTicket>(prompt)`. Returns typed JSON: name, email, phone, category, urgency and summary. |
| **Result card** | An On-device or Cloud badge, latency, the provider and model, the number of masked PII values, the reply, **what left the device** (the masked prompt actually sent), and the route taken. |
| **Error card** | Shown when no provider can answer. Lists every provider that was tried, with the reason it was skipped or failed. |

The structured type the sample uses:

```kotlin
@Serializable
data class SupportTicket(
    val customerName: String,
    val email: String?,
    val phone: String?,
    val category: TicketCategory,   // BILLING, TECHNICAL, ACCOUNT, OTHER
    val urgency: Urgency,           // LOW, MEDIUM, HIGH
    @LlmDescription("One sentence describing the customer's problem")
    val summary: String,
)
```

When Claude answers, the email field comes back as `<EMAIL_1>`. Hydride swaps the real address back in before decoding, so `ticket.email == "priya.sharma@example.com"`, even though Claude never saw that address.

### Running it

1. Add cloud keys to `local.properties`. This file is git-ignored and only meant for local development; see [Security](#security-dont-ship-api-keys).

   ```properties
   anthropic.apiKey=...
   openai.apiKey=...
   openai.model=...
   ```

2. Install the app:

   ```bash
   ./gradlew :sample:installDebug
   ```

To see Gemini Nano answer, use a device that supports AICore, such as a recent Pixel or Galaxy flagship, and tap **Download model** once. On an emulator, Nano always reports *not supported* and every request goes to the cloud.

The sample is in `sample/src/main/kotlin/dev/hydride/sample/`:
- `HydrideViewModel.kt`: wiring, providers and state
- `MainActivity.kt`: the Compose UI

## Building and testing

```bash
./gradlew test                  # unit tests: router, PII, cache, schema, and both cloud providers against MockWebServer
./gradlew :sample:assembleDebug
./gradlew publishToMavenLocal
```

## Publishing

- **JitPack:** push a tag. `jitpack.yml` runs `publishToMavenLocal`.
- **Maven Central:**
  1. Verify the `io.github.<user>` namespace at central.sonatype.com.
  2. Add the `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `SIGNING_KEY` and `SIGNING_KEY_PASSWORD` secrets to the repository.
  3. Push a `v0.1.0` tag. `.github/workflows/release.yml` signs and publishes all four artifacts.

## Project layout

```
hydride/
├── hydride-core/           # router, PII masking, caching, JSON Schema (pure Kotlin/JVM)
├── hydride-gemini-nano/    # GeminiNanoProvider (Android library, ML Kit GenAI Prompt API)
├── hydride-anthropic/      # ClaudeProvider (official Anthropic Java SDK)
├── hydride-openai/         # OpenAiProvider (OkHttp)
├── sample/                 # Jetpack Compose demo app
├── docs/screenshots/       # README images
├── .github/workflows/      # CI and Maven Central release
└── jitpack.yml
```

## License

Apache 2.0
