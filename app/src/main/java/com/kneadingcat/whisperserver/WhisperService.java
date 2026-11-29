package com.kneadingcat.whisperserver;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class WhisperService extends Service {
    private static final String TAG = "WhisperService";
    private enum Model {
        BASE(IWhisperService.MODEL_BASE, "ggml-base.bin", R.string.model_base),
        BASE_Q5(IWhisperService.MODEL_BASE_Q5, "ggml-base-q5_1.bin", R.string.model_base_q5),
        TINY_Q5(IWhisperService.MODEL_TINY_Q5, "ggml-tiny-q5_1.bin", R.string.model_tiny_q5),
        SMALL_Q5(IWhisperService.MODEL_SMALL_Q5, "ggml-small-q5_1.bin", R.string.model_small_q5);

        final int id;
        final String asset;
        final int label;

        Model(int id, String asset, int label) {
            this.id = id;
            this.asset = asset;
            this.label = label;
        }
    }

    private final AtomicLong nextJobId = new AtomicLong(1);
    private final ConcurrentHashMap<Long, Job> jobs = new ConcurrentHashMap<>();
    // Used by the single worker and released after the executor finishes.
    private Model loadedModel;
    private long modelHandle;

    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4)) {
        @Override
        protected void terminated() {
            releaseModel();
        }
    };
    private final IWhisperService.Stub binder = new IWhisperService.Stub() {
        @Override
        public long transcribe(ParcelFileDescriptor audio, IWhisperCallback callback) {
            return transcribeWithModel(audio, MODEL_BASE, callback);
        }

        @Override
        public long transcribeWithModel(
                ParcelFileDescriptor audio, int model, IWhisperCallback callback) {
            return transcribeWithLanguage(audio, model, LANGUAGE_AUTO, callback);
        }

        @Override
        public long transcribeWithLanguage(
                ParcelFileDescriptor audio, int model, int language, IWhisperCallback callback) {
            if (audio == null) {
                throw new IllegalArgumentException("An audio file is required");
            }
            if (callback == null) {
                close(audio);
                throw new IllegalArgumentException("A callback is required");
            }

            if (audio.getStatSize() < 0) {
                close(audio);
                throw new IllegalArgumentException("A regular audio file is required");
            }

            if (language != LANGUAGE_AUTO && language != LANGUAGE_SPANISH) {
                close(audio);
                throw new IllegalArgumentException("Unknown transcription language");
            }

            Model[] selected = Model.values();
            if (model != MODEL_ALL) {
                Model match = findModel(selected, model);
                if (match == null) {
                    close(audio);
                    throw new IllegalArgumentException("Unknown Whisper model");
                }
                selected = new Model[] {match};
            }

            long jobId = nextJobId.getAndIncrement();
            Job job = new Job(jobId, Binder.getCallingUid(), audio, selected,
                    language == LANGUAGE_SPANISH, callback);
            jobs.put(jobId, job);
            try {
                worker.execute(job);
            } catch (RejectedExecutionException error) {
                jobs.remove(jobId);
                close(audio);
                throw new IllegalStateException("Transcription queue is unavailable");
            }
            return jobId;
        }

        @Override
        public boolean cancel(long jobId) {
            Job job = jobs.get(jobId);
            if (job == null || job.uid != Binder.getCallingUid() || !jobs.remove(jobId, job)) {
                return false;
            }
            job.cancelled.set(true);
            if (worker.remove(job)) {
                close(job.audio);
            }
            job.reportFailure("Transcription cancelled");
            return true;
        }
    };

    private static Model findModel(Model[] models, int id) {
        for (Model model : models) {
            if (model.id == id) {
                return model;
            }
        }
        return null;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }

    private final class Job implements Runnable {
        final long id;
        final int uid;
        final ParcelFileDescriptor audio;
        final Model[] models;
        final boolean spanish;
        final IWhisperCallback callback;
        final AtomicBoolean cancelled = new AtomicBoolean();

        Job(long id, int uid, ParcelFileDescriptor audio, Model[] models, boolean spanish,
                IWhisperCallback callback) {
            this.id = id;
            this.uid = uid;
            this.audio = audio;
            this.models = models;
            this.spanish = spanish;
            this.callback = callback;
        }

        @Override
        public void run() {
            String transcript;
            try {
                float[] samples;
                try (InputStream input = new BufferedInputStream(
                        new ParcelFileDescriptor.AutoCloseInputStream(audio))) {
                    if (cancelled.get()) {
                        return;
                    }
                    samples = WavAudio.read(input, cancelled);
                }
                if (cancelled.get()) {
                    return;
                }
                if (models.length == 1) {
                    transcript = transcribe(models[0], samples, false);
                } else {
                    StringBuilder comparison = new StringBuilder();
                    for (Model model : models) {
                        if (comparison.length() > 0) {
                            comparison.append("\n\n");
                        }
                        comparison.append(transcribe(model, samples, true));
                    }
                    transcript = comparison.toString();
                }
            } catch (IOException | RuntimeException | LinkageError error) {
                if (jobs.remove(id, this)) {
                    Log.e(TAG, "Transcription failed for job " + id, error);
                    reportFailure(error.getMessage());
                }
                return;
            }

            if (jobs.remove(id, this)) {
                try {
                    callback.onSuccess(id, transcript);
                } catch (RemoteException error) {
                    Log.w(TAG, "Could not deliver transcript for job " + id, error);
                }
            }
        }

        private String transcribe(Model model, float[] samples, boolean includeTiming) throws IOException {
            if (cancelled.get()) {
                throw new IOException("Transcription cancelled");
            }
            long loadMs = 0;
            boolean cached = loadedModel == model;
            if (!cached) {
                String path = modelFile(model.asset).getAbsolutePath();
                releaseModel();
                long start = SystemClock.elapsedRealtime();
                modelHandle = WhisperNative.loadModel(path);
                loadedModel = model;
                loadMs = SystemClock.elapsedRealtime() - start;
            }
            if (cancelled.get()) {
                throw new IOException("Transcription cancelled");
            }
            long start = SystemClock.elapsedRealtime();
            byte[] utf8;
            try {
                utf8 = WhisperNative.transcribe(modelHandle, samples, spanish, cancelled);
            } catch (IOException | RuntimeException | LinkageError error) {
                releaseModel();
                throw error;
            }
            long inferenceMs = SystemClock.elapsedRealtime() - start;
            Log.i(TAG, model.name() + " language=" + (spanish ? "es" : "auto") + " cached=" + cached
                    + " loadMs=" + loadMs + " inferenceMs=" + inferenceMs);
            String text = new String(utf8, StandardCharsets.UTF_8);
            if (!includeTiming) {
                return text;
            }
            String result = text.trim();
            return getString(R.string.model_comparison_heading, getString(model.label),
                    loadMs, inferenceMs / 1000.0)
                    + "\n" + (result.isEmpty() ? getString(R.string.no_speech_detected) : result);
        }

        void reportFailure(String message) {
            try {
                callback.onFailure(id, message);
            } catch (RemoteException error) {
                Log.w(TAG, "Could not deliver status for job " + id, error);
            }
        }
    }

    private void releaseModel() {
        if (modelHandle != 0) {
            WhisperNative.releaseModel(modelHandle);
            modelHandle = 0;
            loadedModel = null;
        }
    }

    private File modelFile(String asset) throws IOException {
        File model = new File(getCodeCacheDir(), asset);
        if (model.isFile()) {
            return model;
        }
        File temporary = File.createTempFile("whisper-model-", ".bin", getCodeCacheDir());
        try {
            try (InputStream input = getAssets().open(asset);
                 FileOutputStream output = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
            }
            if (!temporary.renameTo(model)) {
                throw new IOException("Could not install the Whisper model");
            }
            return model;
        } finally {
            temporary.delete();
        }
    }

    private static void close(ParcelFileDescriptor audio) {
        try {
            audio.close();
        } catch (IOException error) {
            Log.w(TAG, "Could not close audio file", error);
        }
    }
}
