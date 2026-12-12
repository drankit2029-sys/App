package com.takeone.studio;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * Pure-JVM unit tests for {@link FloatRingBuffer}: power-of-two capacity
 * scaling across 44.1/48/96 kHz, FIFO integrity, wrap-around, and non-blocking
 * drop-newest overrun semantics.
 */
public class FloatRingBufferTest {

    @Test
    public void capacityScalesAsPowerOfTwoBySampleRate() {
        assertEquals(2048, FloatRingBuffer.computeCapacityFrames(44100));
        assertEquals(2048, FloatRingBuffer.computeCapacityFrames(48000));
        assertEquals(4096, FloatRingBuffer.computeCapacityFrames(96000));
    }

    @Test
    public void spscFifoPreservesOrderAcrossWrapAround() {
        FloatRingBuffer rb = new FloatRingBuffer(48000, 2);
        assertEquals(2048, rb.capacityFrames());
        assertEquals(2, rb.channels());

        int blockFrames = 600;
        float[] in = new float[blockFrames * 2];
        float[] out = new float[blockFrames * 2];

        // 5 rounds * 600 = 3000 frames > 2048 capacity forces wrap-around.
        for (int round = 0; round < 5; round++) {
            for (int f = 0; f < blockFrames; f++) {
                in[f * 2] = round * 1000f + f;
                in[f * 2 + 1] = -(round * 1000f + f);
            }
            int offered = rb.offer(in, 0, blockFrames);
            assertEquals(blockFrames, offered);
            assertEquals(blockFrames, rb.availableReadFrames());

            int polled = rb.poll(out, 0, blockFrames);
            assertEquals(blockFrames, polled);
            assertEquals(0, rb.availableReadFrames());
            for (int f = 0; f < blockFrames; f++) {
                assertEquals(round * 1000f + f, out[f * 2], 1e-6f);
                assertEquals(-(round * 1000f + f), out[f * 2 + 1], 1e-6f);
            }
        }
        assertEquals(0L, rb.overrunDrops());
    }

    @Test
    public void overrunDropsNewestNonBlockingAndClearResets() {
        FloatRingBuffer rb = new FloatRingBuffer(48000, 1);
        int cap = rb.capacityFrames(); // 2048
        float[] block = new float[cap + 12];
        for (int i = 0; i < block.length; i++) block[i] = i + 1f;

        int written = rb.offer(block, 0, block.length);
        assertEquals(cap, written);
        assertEquals(12L, rb.overrunDrops());
        assertEquals(cap, rb.availableReadFrames());

        float[] out = new float[cap];
        int read = rb.poll(out, 0, cap);
        assertEquals(cap, read);
        for (int i = 0; i < cap; i++) {
            assertEquals(i + 1f, out[i], 1e-6f);
        }

        rb.offer(block, 0, 16);
        assertEquals(16, rb.availableReadFrames());
        rb.clear();
        assertEquals(0, rb.availableReadFrames());
        assertEquals(0, rb.poll(out, 0, 16));
    }
}
