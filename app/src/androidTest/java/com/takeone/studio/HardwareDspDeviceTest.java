package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class HardwareDspDeviceTest {
    @Test
    public void vectorGainPathMultipliesAndClipsSamples() {
        HardwareApiManager hw = HardwareApiManager.get();
        int n = 65536;
        float[] buf = new float[n];
        for (int i = 0; i < n; i++) buf[i] = 0.1f;
        hw.processGainClipMixChunked(buf, null, n, 2.0f, 0.15f, 1.0f);
        for (int i = 0; i < n; i++) assertEquals(0.15f, buf[i], 1e-6f);

        float[] mix = new float[n];
        float[] dry = new float[n];
        for (int i = 0; i < n; i++) {
            mix[i] = 0.2f;
            dry[i] = 0.4f;
        }
        hw.processGainClipMixChunked(mix, dry, n, 1.0f, 0f, 0.5f);
        for (int i = 0; i < n; i++) assertEquals(0.3f, mix[i], 1e-6f);

        float[] xr = {1f, 2f};
        float[] xi = {0.5f, -1f};
        hw.complexMultiplyInPlace(xr, xi, new float[]{2f, 0.5f},
                new float[]{-1f, 1.5f}, 2);
        assertEquals(2.5f, xr[0], 1e-5f);
        assertTrue(Float.isFinite(xi[1]));
    }
}
