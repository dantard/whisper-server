# WhisperServer

WhisperServer is an Android bound service that transcribes audio locally with
whisper.cpp and four multilingual models. It supports Android API 24+ on
arm64-v8a and x86_64.

## Build

Download the model assets before building a fresh checkout.

```sh
mkdir -p app/src/main/assets
for model in base base-q5_1 tiny-q5_1 small-q5_1; do
  curl -fL "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-${model}.bin" \
    -o "app/src/main/assets/ggml-${model}.bin"
done
./gradlew :app:assembleDebug
```

The build uses Android SDK 37, NDK 27.2, and CMake 3.22.1. CMake downloads the
pinned whisper.cpp source on the first build.

## Record and compare

In the launcher activity, choose Base FP16, Base Q5_1, Tiny Q5_1, or Small Q5_1
before recording. The language picker starts on **Spanish**. Choose
**Auto-detect** for other languages. **All models** runs all four on the same recording and
displays each transcript with separate model-load and inference times.
The service keeps one model loaded while it is bound. Model-load time excludes
copying the bundled asset into the file cache.

## Bind from a client

- Copy both files under `app/src/main/aidl` into the client's AIDL source set and
  enable AIDL in its Android build.
- Sign the client and server with the same signing certificate. Declare
  `com.kneadingcat.whisperserver.permission.TRANSCRIBE` as a
  `<uses-permission>` in the client manifest.
- Bind explicitly to `com.kneadingcat.whisperserver.WhisperService` in package
  `com.kneadingcat.whisperserver`, using `Context.BIND_AUTO_CREATE`.
- Call `IWhisperService.Stub.asInterface(binder)` in `onServiceConnected`.
  Call `transcribe(audio, callback)` with a read-only
  `ParcelFileDescriptor` for a regular WAV file. The client can close its copy
  after the call returns. Keep the service bound while jobs are pending.

The service accepts mono, 16 kHz, signed 16-bit PCM WAV files up to 30 minutes.
Each accepted request returns a job ID. The original methods auto-detect the
language. Use `transcribeWithLanguage` to pass `LANGUAGE_SPANISH` explicitly.
The callback reports the transcript or an error. The original `transcribe`
method uses Base FP16. Use `transcribeWithModel` and the model constants from
`IWhisperService` to choose a model or compare all four. Call `cancel(jobId)` from the
same client UID to cancel a job. Cancellation of active inference takes effect
at the next encoder window. One job runs at a time, with up to four waiting.

## Phone smoke test

`ANDROID_SERIAL=<phone-serial> ./gradlew :app:connectedDebugAndroidTest`
runs the instrumentation test. The test sends the
[whisper.cpp JFK sample](https://github.com/ggml-org/whisper.cpp/blob/v1.8.2/samples/jfk.wav)
over Binder and checks a phrase in the returned transcript.
