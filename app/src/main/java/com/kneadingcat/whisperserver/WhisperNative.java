package com.kneadingcat.whisperserver;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

final class WhisperNative {
    static {
        System.loadLibrary("whisper_server");
    }

    private WhisperNative() {}

    static native long loadModel(String modelPath) throws IOException;

    static native void releaseModel(long handle);

    static native byte[] transcribe(long handle, float[] samples, boolean spanish,
            AtomicBoolean cancelled)
            throws IOException;
}
