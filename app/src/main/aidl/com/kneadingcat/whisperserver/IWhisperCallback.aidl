package com.kneadingcat.whisperserver;

oneway interface IWhisperCallback {
    void onSuccess(long jobId, String transcript);
    void onFailure(long jobId, String message);
}
