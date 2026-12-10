package com.takeone.studio;

import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;

/**
 * Lightweight instrumentation seeder for live 1.0x animation-scale motion capture.
 * Seeds 5 realistic takes (including an 18s 32-bit float speech-cadence WAV for the
 * hero take), teleprompter script/settings, and the Voice Polish DSP preset, then exits
 * cleanly so the CI shell harness can launch MainActivity under live 1.0x animations.
 */
@RunWith(AndroidJUnit4.class)
public class MotionCaptureSeedTest {

    private static final long HERO_ID = 1001L;
    private static final String HERO_TITLE = "Episode 14 \u2014 Cold Open";
    private static final String HERO_FILE_NAME = "episode_14_cold_open.wav";

    private static final String CREATOR_SCRIPT =
            "Welcome back to Studio Sessions.\n"
            + "Today we are recording completely on-device in 32-bit float.\n"
            + "Punch in any line without losing your take.\n"
            + "Sculpt vocals with real-time EQ, compression, and loudness mastering.\n"
            + "Export lossless WAV or FLAC whenever you are ready to publish.\n"
            + "Zero cloud uploads. Zero accounts. Just press record.";

    @Test
    public void seedLibraryOnly() throws Exception {
        Context ctx = ApplicationProvider.getApplicationContext();
        RecordingEngine.get().abortAndDelete();

        File takesDir = RecordingEngine.takesDir(ctx);
        // noinspection ResultOfMethodCallIgnored
        takesDir.mkdirs();

        File heroFile = new File(takesDir, HERO_FILE_NAME);
        writeSpeechCadenceWav(heroFile, 18.0f);

        File flacFile = writeStubFile(takesDir, "acoustic_chorus_idea.flac");
        File wav24File = writeStubFile(takesDir, "product_launch_vo.wav");
        File m4aFile = writeStubFile(takesDir, "late_night_synth.m4a");
        File opusFile = writeStubFile(takesDir, "client_interview.opus");

        long now = System.currentTimeMillis();
        List<TakeEntity> rows = Arrays.asList(
                TakeEntity.fromTake(new Take(
                        HERO_ID, HERO_TITLE, 102_000L, now - 18L * 60_000L,
                        "38.4 MB", "WAV32", true, heroFile.getAbsolutePath())),
                TakeEntity.fromTake(new Take(
                        1002L, "Acoustic Chorus Idea", 135_000L, now - 3L * 3600_000L,
                        "14.2 MB", "FLAC", true, flacFile.getAbsolutePath())),
                TakeEntity.fromTake(new Take(
                        1003L, "Product Launch VO", 58_000L, now - 6L * 3600_000L,
                        "16.1 MB", "WAV24", false, wav24File.getAbsolutePath())),
                TakeEntity.fromTake(new Take(
                        1004L, "Late Night Synth", 188_000L, now - 24L * 3600_000L,
                        "4.6 MB", "M4A", false, m4aFile.getAbsolutePath())),
                TakeEntity.fromTake(new Take(
                        1005L, "Client Interview", 760_000L, now - 48L * 3600_000L,
                        "6.1 MB", "OPUS", false, opusFile.getAbsolutePath()))
        );
        TakeDatabase.get(ctx).takes().upsertAll(rows);

        ctx.getSharedPreferences("takeone_script", Context.MODE_PRIVATE)
                .edit()
                .putString("tele_script", CREATOR_SCRIPT)
                .commit();

        TeleSettings.setTextSize(ctx, 26);
        TeleSettings.setWordsPerMinute(ctx, 120);
        TeleSettings.setWordsPerLine(ctx, 5);
        TeleSettings.toggleMirror(ctx, false);
        TeleSettings ts = TeleSettings.load(ctx);
        ts.autoScroll = true;
        ts.save(ctx);

        DspChain.Config cfg = new DspChain.Config();
        cfg.applyPreset(DspChain.Preset.VOICE_POLISH);
        cfg.save(ctx);

        assertTrue("Hero WAV must exist and be non-empty", heroFile.length() > 100_000L);
        assertTrue("Expected 5 seeded takes", TakeDatabase.get(ctx).takes().allOrdered().size() >= 5);
    }

    private static File writeStubFile(File dir, String name) throws IOException {
        File f = new File(dir, name);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(new byte[256]);
        }
        return f;
    }

    private static void writeSpeechCadenceWav(File f, float seconds) throws IOException {
        int sr = RecordingEngine.SAMPLE_RATE;
        int totalFrames = Math.round(sr * seconds);
        float[] samples = new float[totalFrames];
        for (int i = 0; i < totalFrames; i++) {
            float t = i / (float) sr;
            float phrase = (float) (0.5 + 0.5 * Math.sin(2.0 * Math.PI * 0.42 * t));
            float pauseMask = (t % 3.4f > 2.85f) ? 0.04f : 1.0f;
            float syllable = (float) Math.pow(
                    Math.abs(Math.sin(2.0 * Math.PI * 3.1 * t
                            + 0.7 * Math.sin(2.0 * Math.PI * 0.7 * t))), 0.65);
            float env = 0.03f + 0.82f * pauseMask * (0.25f + 0.75f * phrase) * syllable;
            float carrier = (float) (0.55 * Math.sin(2.0 * Math.PI * 185.0 * t)
                    + 0.30 * Math.sin(2.0 * Math.PI * 370.0 * t)
                    + 0.15 * Math.sin(2.0 * Math.PI * 620.0 * t));
            samples[i] = Math.max(-0.92f, Math.min(0.92f, env * carrier));
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(Dsp.wavFloatHeader(1, sr, (long) totalFrames * 4L));
            byte[] buf = new byte[4096 * 4];
            ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
            int idx = 0;
            while (idx < totalFrames) {
                int chunk = Math.min(4096, totalFrames - idx);
                bb.clear();
                for (int k = 0; k < chunk; k++) {
                    bb.putFloat(samples[idx + k]);
                }
                fos.write(buf, 0, chunk * 4);
                idx += chunk;
            }
        }
    }
}
