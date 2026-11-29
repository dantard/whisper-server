package com.kneadingcat.whisperserver;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends AppCompatActivity {
    private static final String TAG = "VoiceRecorder";
    private static final String SAVED_TRANSCRIPT = "transcript";

    private final ExecutorService recorderThread = Executors.newSingleThreadExecutor();
    private static final int[] MODEL_OPTIONS = {
        IWhisperService.MODEL_BASE, IWhisperService.MODEL_BASE_Q5, IWhisperService.MODEL_TINY_Q5,
        IWhisperService.MODEL_SMALL_Q5, IWhisperService.MODEL_ALL
    };

    private Button recordButton;
    private Spinner modelPicker;
    private Spinner languagePicker;
    private TextView status;
    private TextView transcript;
    private IWhisperService service;
    private VoiceRecording recording;
    private long activeJob;
    private boolean stopping;
    private boolean bound;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IWhisperService.Stub.asInterface(binder);
            updateState(recording == null ? R.string.ready_to_record
                    : stopping ? R.string.finishing_recording : R.string.recording_voice);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            activeJob = 0;
            if (recording != null) {
                stopRecording();
            }
            updateState(R.string.whisper_unavailable);
        }

        @Override
        public void onBindingDied(ComponentName name) {
            onServiceDisconnected(name);
            unbindService(this);
            bound = bindService(new Intent(MainActivity.this, WhisperService.class),
                    this, Context.BIND_AUTO_CREATE);
        }
    };

    private final androidx.activity.result.ActivityResultLauncher<String> microphonePermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    startRecording();
                } else {
                    updateState(R.string.microphone_permission_needed);
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        recordButton = findViewById(R.id.record_button);
        modelPicker = setupPicker(R.id.model_picker, R.array.whisper_models);
        languagePicker = setupPicker(R.id.language_picker, R.array.transcription_languages);
        status = findViewById(R.id.recording_status);
        transcript = findViewById(R.id.transcript);
        if (savedInstanceState != null) {
            transcript.setText(savedInstanceState.getCharSequence(SAVED_TRANSCRIPT));
        }

        View screen = findViewById(R.id.recorder_screen);
        int padding = screen.getPaddingLeft();
        ViewCompat.setOnApplyWindowInsetsListener(screen, (view, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(padding + bars.left, padding + bars.top,
                    padding + bars.right, padding + bars.bottom);
            return insets;
        });
        recordButton.setOnClickListener(view -> {
            if (recording != null) {
                stopRecording();
            } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                startRecording();
            } else {
                microphonePermission.launch(Manifest.permission.RECORD_AUDIO);
            }
        });

        bound = bindService(new Intent(this, WhisperService.class), connection,
                Context.BIND_AUTO_CREATE);
        updateState(bound ? R.string.connecting_service : R.string.whisper_unavailable);
    }

    private Spinner setupPicker(int viewId, int optionsId) {
        Spinner picker = findViewById(viewId);
        ArrayAdapter<CharSequence> options = ArrayAdapter.createFromResource(
                this, optionsId, android.R.layout.simple_spinner_item);
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        picker.setAdapter(options);
        return picker;
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putCharSequence(SAVED_TRANSCRIPT, transcript.getText());
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onStop() {
        if (recording != null) {
            stopRecording();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (recording != null) {
            recording.stop();
        }
        recorderThread.shutdown();
        if (activeJob != 0 && service != null) {
            try {
                service.cancel(activeJob);
            } catch (RemoteException error) {
                Log.w(TAG, "Could not cancel transcription", error);
            }
        }
        if (bound) {
            unbindService(connection);
        }
        super.onDestroy();
    }

    private void startRecording() {
        if (service == null || recording != null || activeJob != 0) {
            return;
        }
        VoiceRecording capture = new VoiceRecording();
        recording = capture;
        transcript.setText("");
        updateState(R.string.recording_voice);
        recorderThread.execute(() -> captureAudio(capture));
    }

    private void stopRecording() {
        recording.stop();
        stopping = true;
        updateState(R.string.finishing_recording);
    }

    private void captureAudio(VoiceRecording capture) {
        File wav = null;
        int errorMessage = 0;
        try {
            wav = File.createTempFile("voice-", ".wav", getCacheDir());
            if (!capture.writeWav(wav)) {
                errorMessage = R.string.recording_empty;
            }
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not record voice", error);
            errorMessage = R.string.recording_failed;
        }
        File completed = wav;
        int result = errorMessage;
        runOnUiThread(() -> finishRecording(completed, result));
    }

    private void finishRecording(File wav, int errorMessage) {
        recording = null;
        stopping = false;
        try {
            if (isDestroyed()) {
                return;
            }
            if (errorMessage != 0) {
                updateState(errorMessage);
                return;
            }
            IWhisperService target = service;
            if (target == null) {
                updateState(R.string.whisper_unavailable);
                return;
            }
            try (ParcelFileDescriptor audio = ParcelFileDescriptor.open(
                    wav, ParcelFileDescriptor.MODE_READ_ONLY)) {
                int model = MODEL_OPTIONS[modelPicker.getSelectedItemPosition()];
                int language = languagePicker.getSelectedItemPosition() == 0
                        ? IWhisperService.LANGUAGE_SPANISH : IWhisperService.LANGUAGE_AUTO;
                activeJob = target.transcribeWithLanguage(audio, model, language,
                        new IWhisperCallback.Stub() {
                        @Override
                        public void onSuccess(long jobId, String text) {
                            runOnUiThread(() -> showResult(target, jobId, text, null));
                        }

                        @Override
                        public void onFailure(long jobId, String message) {
                            runOnUiThread(() -> showResult(target, jobId, null, message));
                        }
                    });
                updateState(R.string.transcribing_voice);
            } catch (IOException | RemoteException | RuntimeException error) {
                Log.w(TAG, "Could not submit recording", error);
                showError(error.getMessage());
            }
        } finally {
            if (wav != null && !wav.delete()) {
                Log.w(TAG, "Could not delete cached recording");
            }
        }
    }

    private void showResult(IWhisperService target, long jobId, String text, String error) {
        if (isDestroyed() || service != target || activeJob != jobId) {
            return;
        }
        activeJob = 0;
        if (text == null) {
            showError(error);
        } else {
            transcript.setText(text.trim());
            updateState(text.trim().isEmpty() ? R.string.no_speech_detected
                    : R.string.transcription_complete);
        }
    }

    private void showError(String error) {
        updateState(R.string.transcription_failed);
        status.setText(getString(R.string.transcription_failed,
                error == null ? getString(R.string.transcription_try_again) : error));
    }

    private void updateState(int message) {
        status.setText(message);
        boolean canChooseOptions = recording == null && activeJob == 0;
        modelPicker.setEnabled(canChooseOptions);
        languagePicker.setEnabled(canChooseOptions);
        recordButton.setText(recording == null ? R.string.record_voice : R.string.stop_recording);
        recordButton.setEnabled(!stopping && (recording != null || service != null && activeJob == 0));
    }
}
