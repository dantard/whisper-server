package com.kneadingcat.whisperserver;

import android.os.ParcelFileDescriptor;
import com.kneadingcat.whisperserver.IWhisperCallback;

interface IWhisperService {
    const int MODEL_BASE = 0;
    const int MODEL_SMALL_Q5 = 1;
    const int MODEL_ALL = 2;
    const int MODEL_BASE_Q5 = 3;
    const int MODEL_TINY_Q5 = 4;

    const int LANGUAGE_AUTO = 0;
    const int LANGUAGE_SPANISH = 1;

    boolean cancel(long jobId);
    long transcribe(in ParcelFileDescriptor audio, IWhisperCallback callback);
    long transcribeWithModel(in ParcelFileDescriptor audio, int model, IWhisperCallback callback);
    long transcribeWithLanguage(in ParcelFileDescriptor audio, int model, int language,
            IWhisperCallback callback);
}
