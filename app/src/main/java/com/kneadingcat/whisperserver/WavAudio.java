package com.kneadingcat.whisperserver;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

final class WavAudio {
    private static final int SAMPLE_RATE = 16_000;
    private static final int MAX_SAMPLES = 30 * 60 * SAMPLE_RATE;

    static float[] read(InputStream source, AtomicBoolean cancelled) throws IOException {
        DataInputStream input = new DataInputStream(source);
        if (input.readInt() != 0x52494646) {
            throw new IOException("Expected a RIFF WAV file");
        }
        long remaining = readSize(input);
        if (remaining < 4 || input.readInt() != 0x57415645) {
            throw new IOException("Expected a RIFF WAV file");
        }
        remaining -= 4;
        boolean formatRead = false;
        while (remaining >= 8) {
            int chunk = input.readInt();
            long size = readSize(input);
            long paddedSize = size + (size & 1);
            remaining -= 8;
            if (paddedSize > remaining) {
                throw new IOException("Invalid WAV chunk size");
            }
            if (chunk == 0x666d7420) {
                if (size < 16 || readShort(input) != 1 || readShort(input) != 1
                        || readSize(input) != SAMPLE_RATE || readSize(input) != SAMPLE_RATE * 2
                        || readShort(input) != 2 || readShort(input) != 16) {
                    throw new IOException("Expected 16 kHz mono 16-bit PCM WAV");
                }
                skip(input, paddedSize - 16);
                formatRead = true;
            } else if (chunk == 0x64617461) {
                if (!formatRead || size == 0 || (size & 1) != 0 || size / 2 > MAX_SAMPLES) {
                    throw new IOException("Invalid WAV data or audio exceeds 30 minutes");
                }
                float[] samples = new float[(int) (size / 2)];
                for (int index = 0; index < samples.length; index++) {
                    if ((index & 4095) == 0 && cancelled.get()) {
                        throw new IOException("Transcription cancelled");
                    }
                    samples[index] = readShort(input) / 32768.0f;
                }
                return samples;
            } else {
                skip(input, paddedSize);
            }
            remaining -= paddedSize;
        }
        throw new IOException("WAV file has no audio data");
    }

    private static long readSize(DataInputStream input) throws IOException {
        return Integer.reverseBytes(input.readInt()) & 0xffffffffL;
    }

    private static short readShort(DataInputStream input) throws IOException {
        return Short.reverseBytes(input.readShort());
    }

    private static void skip(DataInputStream input, long count) throws IOException {
        while (count > 0) {
            int skipped = input.skipBytes((int) Math.min(count, Integer.MAX_VALUE));
            if (skipped == 0) {
                input.readByte();
                skipped = 1;
            }
            count -= skipped;
        }
    }
}
