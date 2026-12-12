package com.uurustdesk;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 拿到被控端语音确认后，以 RustDesk 所需的音频格式发布麦克风帧。 */
final class RemoteMicrophone {
    private static final int RATE = 48000;
    private static final int SAMPLES = RATE / 50;
    private final NativeSession session;
    private final Runnable onFailure;
    private volatile boolean stopped;

    RemoteMicrophone(NativeSession session, Runnable onFailure) {
        this.session = session;
        this.onFailure = onFailure;
        new Thread(this::record, "uu-microphone").start();
    }

    void close() {
        stopped = true;
    }

    private void record() {
        AudioRecord recorder = null;
        try {
            int minBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) throw new IllegalStateException();
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuffer, SAMPLES * 6));
            if (stopped) return;
            recorder.startRecording();
            if (stopped) return;
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING
                    || !session.setVoiceCapture(true)) throw new IllegalStateException();
            short[] samples = new short[SAMPLES];
            ByteBuffer frame = ByteBuffer.allocateDirect(SAMPLES * 2 * Float.BYTES).order(ByteOrder.nativeOrder());
            int offset = 0;
            while (!stopped) {
                int read = recorder.read(samples, offset, samples.length - offset);
                if (read < 0) throw new IllegalStateException();
                offset += read;
                if (offset != samples.length) continue;
                frame.clear();
                for (short sample : samples) {
                    float value = sample / 32768f;
                    frame.putFloat(value).putFloat(value);
                }
                if (!stopped) session.voiceFrame(frame);
                offset = 0;
            }
        } catch (RuntimeException error) {
            if (!stopped) onFailure.run();
        } finally {
            session.setVoiceCapture(false);
            if (recorder != null) recorder.release();
        }
    }
}
