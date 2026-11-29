package com.kneadingcat.whisperserver;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.atomic.AtomicBoolean;

final class VoiceRecording {
    private static final int SAMPLE_RATE = 16_000;
    private static final int CHANNEL = AudioFormat.CHANNEL_IN_MONO;
    private static final int FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int MAX_SAMPLES = SAMPLE_RATE * 30 * 60;

    private final AtomicBoolean stopping = new AtomicBoolean();

    void stop() {
        stopping.set(true);
    }

    @SuppressLint("MissingPermission")
    boolean writeWav(File file) throws IOException {
        int minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, FORMAT);
        if (minBytes <= 0) {
            throw new IOException("16 kHz recording is unavailable");
        }

        short[] samples = new short[1024];
        byte[] encoded = new byte[samples.length * 2];
        int sampleCount = 0;
        try (RandomAccessFile output = new RandomAccessFile(file, "rw")) {
            output.seek(44);
            AudioRecord recorder = new AudioRecord(
                    MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL, FORMAT,
                    Math.max(minBytes, encoded.length * 2));
            try {
                if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IOException("Microphone initialization failed");
                }
                if (stopping.get()) {
                    return false;
                }
                recorder.startRecording();
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IOException("Microphone did not start");
                }
                while (!stopping.get() && sampleCount < MAX_SAMPLES) {
                    int count = recorder.read(samples, 0,
                            Math.min(samples.length, MAX_SAMPLES - sampleCount));
                    if (count < 0) {
                        throw new IOException("Microphone read failed: " + count);
                    }
                    for (int index = 0; index < count; index++) {
                        encoded[index * 2] = (byte) samples[index];
                        encoded[index * 2 + 1] = (byte) (samples[index] >> 8);
                    }
                    output.write(encoded, 0, count * 2);
                    sampleCount += count;
                }
            } finally {
                recorder.release();
            }
            if (sampleCount == 0) {
                return false;
            }
            writeHeader(output, sampleCount * 2);
            return true;
        }
    }

    private static void writeHeader(RandomAccessFile output, int dataBytes) throws IOException {
        output.seek(0);
        output.writeBytes("RIFF");
        output.writeInt(Integer.reverseBytes(36 + dataBytes));
        output.writeBytes("WAVEfmt ");
        output.writeInt(Integer.reverseBytes(16));
        output.writeShort(Short.reverseBytes((short) 1));
        output.writeShort(Short.reverseBytes((short) 1));
        output.writeInt(Integer.reverseBytes(SAMPLE_RATE));
        output.writeInt(Integer.reverseBytes(SAMPLE_RATE * 2));
        output.writeShort(Short.reverseBytes((short) 2));
        output.writeShort(Short.reverseBytes((short) 16));
        output.writeBytes("data");
        output.writeInt(Integer.reverseBytes(dataBytes));
    }
}
