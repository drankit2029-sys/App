package com.takeone.studio;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.zip.Inflater;

/**
 * Low-memory, click-free non-linear editing operations on 48 kHz 32-bit float
 * WAV session files. Supports Trim/Crop, Delete Selection, Variable-Length
 * Select & Replace (where replacement audio can be shorter or longer than the
 * selected segment), Chunked DSP Range Commit, and 5-step Full-Take Undo/Redo
 * with streaming LZ77 compression and range-delta snapshots.
 */
public final class EditEngine {

    private static final int CHUNK_BYTES = 65536;
    /**
     * 5-step Undo/Redo journal supporting full takes of any duration via
     * streaming compression and range-delta snapshots.
     */
    public static final int MAX_UNDO_STEPS = 5;

    private static final byte SNAP_MAGIC_0 = (byte) 'T';
    private static final byte SNAP_MAGIC_1 = (byte) 'U';
    private static final byte SNAP_MAGIC_2 = (byte) 'Z';
    private static final byte SNAP_MAGIC_3 = (byte) 1;
    private static final byte SNAP_MODE_FULL = 0;
    private static final byte SNAP_MODE_DELTA = 1;
    private static final byte SNAP_MODE_FULL_RAW = 2;
    private static final byte SNAP_MODE_DELTA_RAW = 3;

    private EditEngine() {}

    /** Callback for bounded-chunk float streaming over a WAV file range. */
    public interface FloatChunkConsumer {
        void onChunk(float[] interleaved, int frames, int channels,
                     long frameOffset) throws Exception;
    }

    /** Copies a session file for a non-destructive FX preview render. */
    public static void copyFile(File src, File dst) throws Exception {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            java.nio.channels.FileChannel srcCh = in.getChannel();
            java.nio.channels.FileChannel dstCh = out.getChannel();
            long size = srcCh.size();
            long pos = 0L;
            final long chunk = 4L * 1024L * 1024L;
            while (pos < size) {
                long moved = srcCh.transferTo(pos, Math.min(chunk, size - pos), dstCh);
                if (moved <= 0L) {
                    byte[] buf = new byte[262144];
                    srcCh.position(pos);
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    break;
                }
                pos += moved;
            }
        }
    }

    /**
     * Drops any undo/redo snapshots recorded for {@code raw}, e.g. after the
     * file was renamed into its persistent 32-bit float master.
     */
    public static void clearSessionUndo(File raw) {
        if (raw == null || raw.getParentFile() == null) return;
        File[] snaps = new File(raw.getParentFile(), ".undo").listFiles();
        if (snaps == null) return;
        String prefix = raw.getName() + ".";
        for (File snap : snaps) {
            if (snap != null && snap.getName().startsWith(prefix)) {
                // noinspection ResultOfMethodCallIgnored
                snap.delete();
            }
        }
    }

    /**
     * Bounded 5-step undo/redo journal storing compressed full-take and
     * range-delta snapshots in {@code takes/.undo/}.
     *
     * <p>Unlike the legacy implementation (which had a 30 MB per-file cap that
     * refused takes longer than ~20 seconds), this journal streams snapshots
     * in 64 KB chunks and uses byte-range
     * delta snapshots for in-place DSP edits, supporting entire takes of any
     * length across all 5 undo/redo steps.
     */
    public static final class UndoJournal {
        private static final int IO_BUF_BYTES = 262144;
        private static final int MAX_HEADER_BYTES = 64;

        private final File undoDir;
        private final Deque<File> stack = new ArrayDeque<>();
        private final Deque<File> redoStack = new ArrayDeque<>();
        private final byte[] ioBuf = new byte[IO_BUF_BYTES];
        private final byte[] zBuf = new byte[IO_BUF_BYTES];
        private final byte[] hdrBuf = new byte[MAX_HEADER_BYTES];

        private int seq = 0;

        public UndoJournal(File takesDir) {
            this.undoDir = new File(takesDir, ".undo");
            // noinspection ResultOfMethodCallIgnored
            this.undoDir.mkdirs();
        }

        public synchronized boolean canUndo() {
            while (!stack.isEmpty() && !stack.peekFirst().exists()) {
                stack.pollFirst();
            }
            return !stack.isEmpty();
        }

        public synchronized boolean canRedo() {
            while (!redoStack.isEmpty() && !redoStack.peekFirst().exists()) {
                redoStack.pollFirst();
            }
            return !redoStack.isEmpty();
        }

        public synchronized int undoDepth() {
            while (!stack.isEmpty() && !stack.peekFirst().exists()) {
                stack.pollFirst();
            }
            return stack.size();
        }

        public synchronized int redoDepth() {
            while (!redoStack.isEmpty() && !redoStack.peekFirst().exists()) {
                redoStack.pollFirst();
            }
            return redoStack.size();
        }

        /**
         * True when {@link #recordSnapshot(File)} will accept {@code raw}.
         * Works on entire takes of any duration without limiting footage length.
         */
        public synchronized boolean wouldRecord(File raw) {
            return raw != null && raw.exists() && raw.length() > 0L;
        }

        public synchronized void clearRedo() {
            while (!redoStack.isEmpty()) {
                File old = redoStack.pollFirst();
                if (old != null) {
                    // noinspection ResultOfMethodCallIgnored
                    old.delete();
                }
            }
        }

        private void evictOldestForSpaceLocked() {
            if (!redoStack.isEmpty()) {
                File oldRedo = redoStack.removeLast();
                if (oldRedo != null) {
                    // noinspection ResultOfMethodCallIgnored
                    oldRedo.delete();
                }
            } else if (!stack.isEmpty()) {
                File oldUndo = stack.removeLast();
                if (oldUndo != null) {
                    // noinspection ResultOfMethodCallIgnored
                    oldUndo.delete();
                }
            }
        }

        /**
         * Saves a zero-allocation streaming compressed snapshot of {@code raw}
         * before a mutating edit.
         */
        public synchronized boolean recordSnapshot(File raw) {
            if (!wouldRecord(raw)) {
                return false;
            }
            try {
                // noinspection ResultOfMethodCallIgnored
                undoDir.mkdirs();
                clearRedo();
                while (stack.size() >= MAX_UNDO_STEPS) {
                    File old = stack.removeLast();
                    // noinspection ResultOfMethodCallIgnored
                    old.delete();
                }
                File snap = new File(undoDir,
                        raw.getName() + "." + (++seq) + ".undo");
                if (writeFullCompressedSnapshot(raw, snap)) {
                    stack.addFirst(snap);
                    return true;
                }
                // Retry once after evicting the oldest snapshot if disk space was low:
                // noinspection ResultOfMethodCallIgnored
                snap.delete();
                evictOldestForSpaceLocked();
                if (writeFullCompressedSnapshot(raw, snap)) {
                    stack.addFirst(snap);
                    return true;
                }
                // noinspection ResultOfMethodCallIgnored
                snap.delete();
                return false;
            } catch (OutOfMemoryError oom) {
                evictOldestForSpaceLocked();
                return false;
            }
        }

        /**
         * Saves a splice-aware range-delta compressed snapshot of
         * {@code [byteOffset, byteOffset + byteLength)} (plus the WAV header)
         * before an in-place or duration-changing sub-range edit.
         *
         * <p>Works for both equal-length DSP edits and variable-length splices
         * (Delete Selection, Select &amp; Replace, Time Stretch, Repeat, Silence
         * Truncation), shifting the untouched post-selection tail in-place on
         * Undo/Redo with zero heap allocations. Falls back to
         * {@link #recordSnapshot(File)} if the range covers the entire file.
         */
        public synchronized boolean recordRangeSnapshot(File raw,
                                                        long byteOffset,
                                                        long byteLength) {
            if (!wouldRecord(raw)) {
                return false;
            }
            try {
                long fileLen = raw.length();
                long clampedOff = Math.max(0L, Math.min(fileLen, byteOffset));
                long clampedLen = Math.max(0L,
                        Math.min(fileLen - clampedOff, byteLength));
                if (clampedOff <= MAX_HEADER_BYTES
                        && clampedLen >= fileLen - MAX_HEADER_BYTES) {
                    return recordSnapshot(raw);
                }
                // noinspection ResultOfMethodCallIgnored
                undoDir.mkdirs();
                clearRedo();
                while (stack.size() >= MAX_UNDO_STEPS) {
                    File old = stack.removeLast();
                    // noinspection ResultOfMethodCallIgnored
                    old.delete();
                }
                File snap = new File(undoDir,
                        raw.getName() + "." + (++seq) + ".undo");
                if (writeRangeDeltaSnapshot(raw, clampedOff, clampedLen, snap)) {
                    stack.addFirst(snap);
                    return true;
                }
                // noinspection ResultOfMethodCallIgnored
                snap.delete();
                evictOldestForSpaceLocked();
                if (writeRangeDeltaSnapshot(raw, clampedOff, clampedLen, snap)) {
                    stack.addFirst(snap);
                    return true;
                }
                // noinspection ResultOfMethodCallIgnored
                snap.delete();
                return false;
            } catch (OutOfMemoryError oom) {
                evictOldestForSpaceLocked();
                return false;
            }
        }

        /** Restores the most recent snapshot over `raw` and pushes current state to redo. */
        public synchronized boolean undo(File raw) {
            if (!canUndo() || raw == null) return false;
            WaveformView.deletePeaksSidecar(raw);
            File snap = stack.pollFirst();
            if (snap == null || !snap.exists()) return false;

            File redoSnap = null;
            boolean restored = false;
            try {
                if (wouldRecord(raw)) {
                    // noinspection ResultOfMethodCallIgnored
                    undoDir.mkdirs();
                    while (redoStack.size() >= MAX_UNDO_STEPS) {
                        File oldRedo = redoStack.removeLast();
                        // noinspection ResultOfMethodCallIgnored
                        oldRedo.delete();
                    }
                    redoSnap = new File(undoDir,
                            raw.getName() + "." + (++seq) + ".redo");
                    if (!createOppositeSnapshot(raw, snap, redoSnap)) {
                        // noinspection ResultOfMethodCallIgnored
                        redoSnap.delete();
                        redoSnap = null;
                    }
                }

                if (!restoreSnapshotToFile(snap, raw)) {
                    if (redoSnap != null) {
                        // noinspection ResultOfMethodCallIgnored
                        redoSnap.delete();
                    }
                    return false;
                }
                restored = true;
                if (redoSnap != null) {
                    redoStack.addFirst(redoSnap);
                }
                return true;
            } catch (Throwable t) {
                if (redoSnap != null) {
                    // noinspection ResultOfMethodCallIgnored
                    redoSnap.delete();
                }
                return false;
            } finally {
                if (restored) {
                    // noinspection ResultOfMethodCallIgnored
                    snap.delete();
                } else {
                    stack.addFirst(snap);
                }
            }
        }

        /** Re-applies the most recently undone edit over `raw` and pushes current state to undo. */
        public synchronized boolean redo(File raw) {
            if (!canRedo() || raw == null) return false;
            WaveformView.deletePeaksSidecar(raw);
            File redoSnap = redoStack.pollFirst();
            if (redoSnap == null || !redoSnap.exists()) return false;

            File undoSnap = null;
            boolean restored = false;
            try {
                if (wouldRecord(raw)) {
                    // noinspection ResultOfMethodCallIgnored
                    undoDir.mkdirs();
                    while (stack.size() >= MAX_UNDO_STEPS) {
                        File oldUndo = stack.removeLast();
                        // noinspection ResultOfMethodCallIgnored
                        oldUndo.delete();
                    }
                    undoSnap = new File(undoDir,
                            raw.getName() + "." + (++seq) + ".undo");
                    if (!createOppositeSnapshot(raw, redoSnap, undoSnap)) {
                        // noinspection ResultOfMethodCallIgnored
                        undoSnap.delete();
                        undoSnap = null;
                    }
                }

                if (!restoreSnapshotToFile(redoSnap, raw)) {
                    if (undoSnap != null) {
                        // noinspection ResultOfMethodCallIgnored
                        undoSnap.delete();
                    }
                    return false;
                }
                restored = true;
                if (undoSnap != null) {
                    stack.addFirst(undoSnap);
                }
                return true;
            } catch (Throwable t) {
                if (undoSnap != null) {
                    // noinspection ResultOfMethodCallIgnored
                    undoSnap.delete();
                }
                return false;
            } finally {
                if (restored) {
                    // noinspection ResultOfMethodCallIgnored
                    redoSnap.delete();
                } else {
                    redoStack.addFirst(redoSnap);
                }
            }
        }

        /** Discards the most recent undo snapshot without touching {@code raw}. */
        public synchronized void discardTopUndo() {
            File top = stack.pollFirst();
            if (top != null) {
                // noinspection ResultOfMethodCallIgnored
                top.delete();
            }
        }

        public synchronized void clear() {
            while (!stack.isEmpty()) {
                // noinspection ResultOfMethodCallIgnored
                stack.pollFirst().delete();
            }
            clearRedo();
        }

        private void copyRangeRaw(RandomAccessFile src, long startPos,
                                  long byteCount, RandomAccessFile dst,
                                  long dstStartPos) throws Exception {
            if (byteCount <= 0L) return;
            java.nio.channels.FileChannel srcCh = src.getChannel();
            java.nio.channels.FileChannel dstCh = dst.getChannel();
            dstCh.position(dstStartPos);
            long copied = 0L;
            final long chunk = 4L * 1024L * 1024L;
            while (copied < byteCount) {
                long step = Math.min(chunk, byteCount - copied);
                long moved = srcCh.transferTo(startPos + copied, step, dstCh);
                if (moved <= 0L) {
                    src.seek(startPos + copied);
                    dst.seek(dstStartPos + copied);
                    long rem = byteCount - copied;
                    while (rem > 0L) {
                        int want = (int) Math.min((long) ioBuf.length, rem);
                        int n = src.read(ioBuf, 0, want);
                        if (n <= 0) {
                            throw new java.io.EOFException(
                                    "premature EOF in copyRangeRaw: missing " + rem + " bytes");
                        }
                        dst.write(ioBuf, 0, n);
                        rem -= n;
                    }
                    break;
                }
                copied += moved;
            }
        }

        private void inflateStream(RandomAccessFile srcSnap,
                                   RandomAccessFile dstRaw,
                                   long dstStartPos,
                                   long expectedBytes) throws Exception {
            Inflater inf = new Inflater();
            try {
                dstRaw.seek(dstStartPos);
                long written = 0L;
                while (written < expectedBytes && !inf.finished()) {
                    if (inf.needsInput()) {
                        int n = srcSnap.read(zBuf, 0, zBuf.length);
                        if (n <= 0) break;
                        inf.setInput(zBuf, 0, n);
                    }
                    int maxOut = (int) Math.min(
                            (long) ioBuf.length, expectedBytes - written);
                    int dc = inf.inflate(ioBuf, 0, maxOut);
                    if (dc > 0) {
                        dstRaw.write(ioBuf, 0, dc);
                        written += dc;
                    } else if (inf.needsDictionary()
                            || (dc == 0 && !inf.needsInput())) {
                        break;
                    }
                }
                if (written != expectedBytes) {
                    throw new IOException("Truncated undo snapshot: " + written + " != " + expectedBytes);
                }
            } finally {
                inf.end();
            }
        }

        private boolean createOppositeSnapshot(File currentRaw,
                                               File incomingSnap,
                                               File outOppositeSnap) {
            try (RandomAccessFile in = new RandomAccessFile(incomingSnap, "r")) {
                if (in.length() >= 13L) {
                    byte b0 = in.readByte();
                    byte b1 = in.readByte();
                    byte b2 = in.readByte();
                    byte b3 = in.readByte();
                    if (b0 == SNAP_MAGIC_0 && b1 == SNAP_MAGIC_1
                            && b2 == SNAP_MAGIC_2 && b3 == SNAP_MAGIC_3) {
                        byte mode = in.readByte();
                        long origLen = in.readLong();
                        if (mode == SNAP_MODE_DELTA || mode == SNAP_MODE_DELTA_RAW) {
                            int hdrLen = in.readInt();
                            if (hdrLen > 0 && hdrLen <= MAX_HEADER_BYTES) {
                                in.seek(in.getFilePointer() + hdrLen);
                                long deltaOff = in.readLong();
                                long origDeltaLen = in.readLong();
                                long tailLen = Math.max(0L,
                                        origLen - (deltaOff + origDeltaLen));
                                long curLen = currentRaw.length();
                                long curDeltaLen = curLen - deltaOff - tailLen;
                                if (deltaOff >= 0L && curDeltaLen >= 0L
                                        && deltaOff + curDeltaLen <= curLen) {
                                    return writeRangeDeltaSnapshot(
                                            currentRaw, deltaOff, curDeltaLen,
                                            outOppositeSnap);
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            return writeFullCompressedSnapshot(currentRaw, outOppositeSnap);
        }

        private boolean writeFullCompressedSnapshot(File raw, File snap) {
            long origLen = raw.length();
            try (RandomAccessFile in = new RandomAccessFile(raw, "r");
                 RandomAccessFile out = new RandomAccessFile(snap, "rw")) {
                out.setLength(0L);
                out.writeByte(SNAP_MAGIC_0);
                out.writeByte(SNAP_MAGIC_1);
                out.writeByte(SNAP_MAGIC_2);
                out.writeByte(SNAP_MAGIC_3);
                out.writeByte(SNAP_MODE_FULL_RAW);
                out.writeLong(origLen);
                copyRangeRaw(in, 0L, origLen, out, out.getFilePointer());
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        private boolean writeRangeDeltaSnapshot(File raw, long deltaOff,
                                                long deltaLen, File snap) {
            long origLen = raw.length();
            int hdrLen = (int) Math.min((long) MAX_HEADER_BYTES, origLen);
            try (RandomAccessFile raf = new RandomAccessFile(raw, "r");
                 RandomAccessFile out = new RandomAccessFile(snap, "rw")) {
                out.setLength(0L);
                raf.seek(0L);
                raf.readFully(hdrBuf, 0, hdrLen);

                out.writeByte(SNAP_MAGIC_0);
                out.writeByte(SNAP_MAGIC_1);
                out.writeByte(SNAP_MAGIC_2);
                out.writeByte(SNAP_MAGIC_3);
                out.writeByte(SNAP_MODE_DELTA_RAW);
                out.writeLong(origLen);
                out.writeInt(hdrLen);
                out.write(hdrBuf, 0, hdrLen);
                out.writeLong(deltaOff);
                out.writeLong(deltaLen);

                if (deltaLen > 0L) {
                    copyRangeRaw(raf, deltaOff, deltaLen, out, out.getFilePointer());
                }
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        private boolean restoreSnapshotToFile(File snap, File raw)
                throws Exception {
            File parent = raw.getParentFile();
            File restoreTmp = parent != null
                    ? File.createTempFile("takeone_restore_", ".tmp", parent)
                    : File.createTempFile("takeone_restore_", ".tmp");
            try {
                boolean built = false;
                try (RandomAccessFile in = new RandomAccessFile(snap, "r");
                     RandomAccessFile out = new RandomAccessFile(restoreTmp, "rw")) {
                    long snapLen = in.length();
                    if (snapLen >= 13L) {
                        byte b0 = in.readByte();
                        byte b1 = in.readByte();
                        byte b2 = in.readByte();
                        byte b3 = in.readByte();
                        if (b0 == SNAP_MAGIC_0 && b1 == SNAP_MAGIC_1
                                && b2 == SNAP_MAGIC_2 && b3 == SNAP_MAGIC_3) {
                            byte mode = in.readByte();
                            long origLen = in.readLong();
                            if (mode == SNAP_MODE_FULL || mode == SNAP_MODE_FULL_RAW) {
                                out.setLength(0L);
                                if (mode == SNAP_MODE_FULL_RAW) {
                                    copyRangeRaw(in, in.getFilePointer(), origLen, out, 0L);
                                } else {
                                    inflateStream(in, out, 0L, origLen);
                                }
                                out.setLength(origLen);
                                out.getFD().sync();
                                built = true;
                            } else if (mode == SNAP_MODE_DELTA || mode == SNAP_MODE_DELTA_RAW) {
                                int hdrLen = in.readInt();
                                if (hdrLen < 0 || hdrLen > MAX_HEADER_BYTES) {
                                    return false;
                                }
                                in.readFully(hdrBuf, 0, hdrLen);
                                long deltaOff = in.readLong();
                                long origDeltaLen = in.readLong();
                                long snapDataPos = in.getFilePointer();

                                out.setLength(0L);
                                out.seek(0L);
                                out.write(hdrBuf, 0, hdrLen);

                                try (RandomAccessFile rawIn = new RandomAccessFile(raw, "r")) {
                                    long curLen = rawIn.length();
                                    long tailLen = Math.max(0L,
                                            origLen - (deltaOff + origDeltaLen));
                                    long curDeltaLen = curLen - deltaOff - tailLen;
                                    if (curDeltaLen < 0L) {
                                        return false;
                                    }
                                    // Copy untouched head [hdrLen, deltaOff) from raw
                                    if (deltaOff > hdrLen) {
                                        long headLen = deltaOff - hdrLen;
                                        if (headLen > 0L) {
                                            copyRangeRaw(rawIn, hdrLen, headLen, out, hdrLen);
                                        }
                                    }
                                    // Write restored delta range [deltaOff, deltaOff + origDeltaLen)
                                    if (origDeltaLen > 0L) {
                                        if (mode == SNAP_MODE_DELTA_RAW) {
                                            copyRangeRaw(in, snapDataPos, origDeltaLen,
                                                    out, deltaOff);
                                        } else {
                                            in.seek(snapDataPos);
                                            inflateStream(in, out, deltaOff, origDeltaLen);
                                        }
                                    }
                                    // Copy untouched tail [deltaOff + origDeltaLen, origLen) from raw
                                    if (tailLen > 0L) {
                                        long srcTailOff = deltaOff + curDeltaLen;
                                        long dstTailOff = deltaOff + origDeltaLen;
                                        copyRangeRaw(rawIn, srcTailOff, tailLen, out, dstTailOff);
                                    }
                                }
                                out.setLength(origLen);
                                out.getFD().sync();
                                built = true;
                            }
                        }
                    }
                    if (!built) {
                        // Fallback for legacy uncompressed snapshots:
                        in.seek(0L);
                        out.setLength(0L);
                        int n;
                        while ((n = in.read(ioBuf)) > 0) {
                            out.write(ioBuf, 0, n);
                        }
                        out.getFD().sync();
                    }
                }
                // Atomically swap reconstructed temp file over raw so raw is
                // never truncated or mutated in place on an I/O failure.
                if (!restoreTmp.renameTo(raw)) {
                    File bak = new File(raw.getAbsolutePath() + ".restorebak");
                    if (bak.exists()) {
                        // noinspection ResultOfMethodCallIgnored
                        bak.delete();
                    }
                    if (!raw.renameTo(bak) || !restoreTmp.renameTo(raw)) {
                        if (!raw.exists() && bak.exists()) {
                            // noinspection ResultOfMethodCallIgnored
                            bak.renameTo(raw);
                        }
                        throw new IOException("atomic restore swap failed");
                    }
                    // noinspection ResultOfMethodCallIgnored
                    bak.delete();
                }
                return true;
            } finally {
                if (restoreTmp.exists()) {
                    // noinspection ResultOfMethodCallIgnored
                    restoreTmp.delete();
                }
            }
        }
    }

    /**
     * Saves the post-selection tail `[tailStartFrame, totalFrames)` of `raw`
     * into `tailOut` before a variable-length Select & Replace recording starts.
     */
    public static long saveTailFrom(File raw, long tailStartFrame, File tailOut)
            throws Exception {
        return saveTailFrom(raw, tailStartFrame, tailOut, true);
    }

    /**
     * Saves the tail starting at exactly {@code tailStartFrame} without
     * snapping to a zero crossing.
     */
    static long saveTailFrom(File raw, long tailStartFrame, File tailOut,
                             boolean snap) throws Exception {
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
        int ch = info.channels;
        long totalFrames = info.dataBytes / 4 / ch;
        try (RandomAccessFile raf = new RandomAccessFile(raw, "r")) {
            if (snap) {
                tailStartFrame = Dsp.snapToZeroCrossing(raf, info.dataStart, ch,
                        tailStartFrame, totalFrames, Dsp.crossfadeFrameCount(info.sampleRate));
            }
            long tailFrames = Math.max(0, totalFrames - tailStartFrame);
            long frameBytes = ch * 4L;
            long tailBytes = tailFrames * frameBytes;
            try (RandomAccessFile w = new RandomAccessFile(tailOut, "rw")) {
                w.setLength(0);
                w.write(Dsp.wavFloatHeader(ch, info.sampleRate, tailBytes));
                if (tailBytes > 0) {
                    raf.seek(info.dataStart + tailStartFrame * frameBytes);
                    byte[] buf = new byte[CHUNK_BYTES];
                    long left = tailBytes;
                    while (left > 0) {
                        int want = (int) Math.min(buf.length, left);
                        int n = raf.read(buf, 0, want);
                        if (n <= 0) break;
                        w.write(buf, 0, n);
                        left -= n;
                    }
                }
            }
            return tailFrames;
        }
    }

    /**
     * Completes a variable-length Select & Replace by crossfading the end of
     * the newly recorded replacement (`replaceEndFrame` in `raw`) with the
     * beginning of `savedTail` (240 frames = 5 ms raised-cosine bridge) and
     * appending the remainder of `savedTail` in 64 KB chunks.
     *
     * @return the new total payload bytes of `raw`.
     */
    /**
     * Atomically swaps {@code tmp} onto {@code target}. Tries a single
     * POSIX-atomic {@code tmp.renameTo(target)} first (matching
     * {@link UndoJournal#restoreSnapshotToFile}) to avoid any kill-window
     * where {@code target} is absent, falling back to a sibling {@code .bak}
     * two-step rename only if the direct atomic rename returns {@code false}.
     */
    private static void atomicReplaceFile(File tmp, File target) throws IOException {
        if (tmp.renameTo(target)) {
            return;
        }
        File bak = new File(target.getParentFile(), target.getName() + ".bak");
        if (bak.exists()) {
            // noinspection ResultOfMethodCallIgnored
            bak.delete();
        }
        boolean hadTarget = target.exists();
        if (hadTarget && !target.renameTo(bak)) {
            throw new IOException("atomic replace backup rename failed");
        }
        if (!tmp.renameTo(target)) {
            if (hadTarget && bak.exists()) {
                // noinspection ResultOfMethodCallIgnored
                bak.renameTo(target);
            }
            throw new IOException("atomic replace rename failed");
        }
        if (bak.exists()) {
            // noinspection ResultOfMethodCallIgnored
            bak.delete();
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            // noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private static void rethrowThrowable(Throwable t) throws Exception {
        if (t instanceof Exception) throw (Exception) t;
        if (t instanceof Error) throw (Error) t;
        throw new RuntimeException(t);
    }

    private static void copyRafBytes(RandomAccessFile src, long srcPos,
                                     RandomAccessFile dst, long dstPos,
                                     long byteCount) throws IOException {
        if (byteCount <= 0L) return;
        byte[] buf = new byte[CHUNK_BYTES];
        src.seek(srcPos);
        dst.seek(dstPos);
        long moved = 0L;
        while (moved < byteCount) {
            int want = (int) Math.min((long) buf.length, byteCount - moved);
            src.readFully(buf, 0, want);
            dst.write(buf, 0, want);
            moved += want;
        }
    }

    public static long spliceTailAfterReplace(File raw, long replaceEndFrame,
                                              File savedTail) throws Exception {
        if (savedTail == null || !savedTail.exists()) {
            return RecordingEngine.payloadBytesOf(raw);
        }
        normalizeFloatDataStart(raw);
        FormatConverter.WavInfo rawInfo = FormatConverter.readFloatWav(raw);
        FormatConverter.WavInfo tailInfo = FormatConverter.readFloatWav(savedTail);
        int ch = rawInfo.channels;
        long frameBytes = ch * 4L;
        long rawTotalFrames = rawInfo.dataBytes / frameBytes;
        long tailTotalFrames = tailInfo.dataBytes / frameBytes;
        replaceEndFrame = Math.max(0, Math.min(rawTotalFrames, replaceEndFrame));

        File tmp = new File(raw.getParentFile(), raw.getName() + ".edit.tmp");
        try {
            long newPayloadBytes;
            if (tailTotalFrames <= 0) {
                long newBytes = replaceEndFrame * frameBytes;
                try (RandomAccessFile src = new RandomAccessFile(raw, "r");
                     RandomAccessFile out = new RandomAccessFile(tmp, "rw")) {
                    out.setLength(0);
                    out.write(Dsp.wavFloatHeader(ch, rawInfo.sampleRate, newBytes));
                    copyRafBytes(src, rawInfo.dataStart, out, 44L, newBytes);
                    out.setLength(44L + newBytes);
                    out.getFD().sync();
                }
                newPayloadBytes = newBytes;
            } else {
                try (RandomAccessFile src = new RandomAccessFile(raw, "r");
                     RandomAccessFile traf = new RandomAccessFile(savedTail, "r");
                     RandomAccessFile out = new RandomAccessFile(tmp, "rw")) {
                    int fade = (int) Math.min(Dsp.crossfadeFrameCount(rawInfo.sampleRate),
                            Math.min(replaceEndFrame, tailTotalFrames));
                    long prefixBytes = (replaceEndFrame - fade) * frameBytes;
                    out.setLength(0);
                    out.write(Dsp.wavFloatHeader(ch, rawInfo.sampleRate, 0));
                    copyRafBytes(src, rawInfo.dataStart, out, 44L, prefixBytes);
                    long writePos = 44L + prefixBytes;
                    if (fade > 0) {
                        float[] pre = readFloatFrames(src,
                                rawInfo.dataStart + prefixBytes, fade, ch);
                        float[] post = readFloatFrames(traf, tailInfo.dataStart, fade, ch);
                        float[] blended = new float[fade * ch];
                        Dsp.crossfadeFrames(pre, 0, post, 0, blended, 0, fade, ch);
                        out.seek(writePos);
                        Dsp.writeFloatsLE(out, blended, 0, blended.length);
                        writePos += fade * frameBytes;
                    }
                    long remTailFrames = Math.max(0, tailTotalFrames - fade);
                    long remTailBytes = remTailFrames * frameBytes;
                    traf.seek(tailInfo.dataStart + fade * frameBytes);
                    out.seek(writePos);
                    byte[] buf = new byte[CHUNK_BYTES];
                    long moved = 0;
                    while (moved < remTailBytes) {
                        int want = (int) Math.min(buf.length, remTailBytes - moved);
                        int n = traf.read(buf, 0, want);
                        if (n <= 0) break;
                        out.write(buf, 0, n);
                        moved += n;
                    }
                    newPayloadBytes = (writePos - 44L) + moved;
                    out.setLength(44L + newPayloadBytes);
                    out.seek(0);
                    out.write(Dsp.wavFloatHeader(ch, rawInfo.sampleRate, newPayloadBytes));
                    out.getFD().sync();
                }
            }
            atomicReplaceFile(tmp, raw);
            WaveformView.deletePeaksSidecar(raw);
            // Only delete savedTail AFTER atomicReplaceFile succeeds so .reptail is preserved on failure.
            // noinspection ResultOfMethodCallIgnored
            savedTail.delete();
            return newPayloadBytes;
        } catch (Throwable t) {
            deleteQuietly(tmp);
            rethrowThrowable(t);
            return 0L; // unreachable
        }
    }

    /**
     * Splices a newly recorded replacement session file (`repWav`) into
     * `[selStartFrame, selEndFrame)` of `parentRaw` with rate-scaled 5 ms
     * ({@link Dsp#crossfadeFrameCount}) raised-cosine crossfades at both splice boundaries.
     */
    public static long spliceReplacementFile(File parentRaw, long selStartFrame,
                                             long selEndFrame, File repWav,
                                             UndoJournal undo) throws Exception {
        normalizeFloatDataStart(parentRaw);
        FormatConverter.WavInfo pInfo = FormatConverter.readFloatWav(parentRaw);
        FormatConverter.WavInfo rInfo = FormatConverter.readFloatWav(repWav);
        if (rInfo.channels != pInfo.channels) {
            throw new IOException("replacement channel mismatch: parent="
                    + pInfo.channels + " rep=" + rInfo.channels);
        }
        if (rInfo.sampleRate != pInfo.sampleRate) {
            throw new IOException("replacement sample rate mismatch: parent="
                    + pInfo.sampleRate + " rep=" + rInfo.sampleRate);
        }
        int ch = pInfo.channels;
        long frameBytes = ch * 4L;
        long pTotalFrames = pInfo.dataBytes / frameBytes;
        long rTotalFrames = rInfo.dataBytes / frameBytes;
        if (rTotalFrames <= 0) return pInfo.dataBytes;

        selStartFrame = Math.max(0, Math.min(pTotalFrames, selStartFrame));
        selEndFrame = Math.max(selStartFrame, Math.min(pTotalFrames, selEndFrame));

        boolean snapshotRecorded = false;
        File spliceTmp = new File(parentRaw.getParentFile(),
                parentRaw.getName() + ".splice.tmp");
        try {
            long newPayloadBytes;
            try (RandomAccessFile praf = new RandomAccessFile(parentRaw, "r");
                 RandomAccessFile rraf = new RandomAccessFile(repWav, "r");
                 RandomAccessFile out = new RandomAccessFile(spliceTmp, "rw")) {
                final int pCrossfade = Dsp.crossfadeFrameCount(pInfo.sampleRate);
                long tailStartFrame = Dsp.snapToZeroCrossing(praf, pInfo.dataStart, ch,
                        selEndFrame, pTotalFrames, pCrossfade);
                long tailTotalFrames = Math.max(0L, pTotalFrames - tailStartFrame);

                out.setLength(0);
                out.write(Dsp.wavFloatHeader(ch, pInfo.sampleRate, 0));

                int fadeIn = (int) Math.min(pCrossfade,
                        Math.min(selStartFrame, rTotalFrames));
                long headCopyBytes = (selStartFrame - fadeIn) * frameBytes;
                byte[] buf = new byte[CHUNK_BYTES];
                if (headCopyBytes > 0) {
                    praf.seek(pInfo.dataStart);
                    long left = headCopyBytes;
                    while (left > 0) {
                        int want = (int) Math.min(buf.length, left);
                        int n = praf.read(buf, 0, want);
                        if (n <= 0) break;
                        out.write(buf, 0, n);
                        left -= n;
                    }
                }
                if (fadeIn > 0) {
                    float[] pre = readFloatFrames(praf,
                            pInfo.dataStart + (selStartFrame - fadeIn) * frameBytes,
                            fadeIn, ch);
                    float[] inc = readFloatFrames(rraf, rInfo.dataStart, fadeIn, ch);
                    float[] blended = new float[fadeIn * ch];
                    Dsp.crossfadeFrames(pre, 0, inc, 0, blended, 0, fadeIn, ch);
                    Dsp.writeFloatsLE(out, blended, 0, blended.length);
                }

                long remRepFrames = Math.max(0L, rTotalFrames - fadeIn);
                long remRepBytes = remRepFrames * frameBytes;
                rraf.seek(rInfo.dataStart + fadeIn * frameBytes);
                long copied = 0;
                while (copied < remRepBytes) {
                    int want = (int) Math.min(buf.length, remRepBytes - copied);
                    int n = rraf.read(buf, 0, want);
                    if (n <= 0) break;
                    out.write(buf, 0, n);
                    copied += n;
                }
                long replaceEndFrame = selStartFrame + (copied / frameBytes);

                if (tailTotalFrames > 0) {
                    int fadeOut = (int) Math.min(pCrossfade,
                            Math.min(replaceEndFrame, tailTotalFrames));
                    long writePos = 44L + (replaceEndFrame - fadeOut) * frameBytes;
                    if (fadeOut > 0) {
                        float[] preTail = readFloatFrames(out, writePos, fadeOut, ch);
                        float[] postTail = readFloatFrames(praf,
                                pInfo.dataStart + tailStartFrame * frameBytes,
                                fadeOut, ch);
                        float[] blendedTail = new float[fadeOut * ch];
                        Dsp.crossfadeFrames(preTail, 0, postTail, 0,
                                blendedTail, 0, fadeOut, ch);
                        out.seek(writePos);
                        Dsp.writeFloatsLE(out, blendedTail, 0, blendedTail.length);
                        writePos += fadeOut * frameBytes;
                    }
                    long remTailFrames = Math.max(0L, tailTotalFrames - fadeOut);
                    long remTailBytes = remTailFrames * frameBytes;
                    praf.seek(pInfo.dataStart + (tailStartFrame + fadeOut) * frameBytes);
                    out.seek(writePos);
                    long moved = 0;
                    while (moved < remTailBytes) {
                        int want = (int) Math.min(buf.length, remTailBytes - moved);
                        int n = praf.read(buf, 0, want);
                        if (n <= 0) break;
                        out.write(buf, 0, n);
                        moved += n;
                    }
                    newPayloadBytes = (writePos - 44L) + moved;
                } else {
                    newPayloadBytes = replaceEndFrame * frameBytes;
                }

                out.setLength(44L + newPayloadBytes);
                out.seek(0);
                out.write(Dsp.wavFloatHeader(ch, pInfo.sampleRate, newPayloadBytes));
                out.getFD().sync();
            }

            if (undo != null) {
                int pCf = Dsp.crossfadeFrameCount(pInfo.sampleRate);
                long touchStart = Math.max(0L, selStartFrame - pCf);
                long touchEnd = Math.min(pTotalFrames,
                        selEndFrame + 2L * pCf);
                snapshotRecorded = undo.recordRangeSnapshot(parentRaw,
                        pInfo.dataStart + touchStart * frameBytes,
                        Math.max(0L, (touchEnd - touchStart) * frameBytes));
                if (!snapshotRecorded) {
                    return -1L;
                }
            }

            atomicReplaceFile(spliceTmp, parentRaw);
            WaveformView.deletePeaksSidecar(parentRaw);
            return newPayloadBytes;
        } catch (Throwable t) {
            if (undo != null && snapshotRecorded) {
                try {
                    undo.discardTopUndo();
                } catch (Throwable ignored) {}
            }
            rethrowThrowable(t);
            return 0L; // unreachable
        } finally {
            if (spliceTmp.exists()) {
                // noinspection ResultOfMethodCallIgnored
                spliceTmp.delete();
            }
        }
    }

    /**
     * Moves a float WAV payload down to offset 44 so the fixed-offset header
     * rewrites performed by splice() cannot orphan or misread it.
     */
    static void normalizeFloatDataStart(File raw) throws Exception {
        if (raw == null || !raw.exists()) return;
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
        if (info.dataStart <= 44L) return;
        long payload = info.dataBytes;
        File tmp = new File(raw.getParentFile(), raw.getName() + ".edit.tmp");
        try {
            try (RandomAccessFile src = new RandomAccessFile(raw, "r");
                 RandomAccessFile out = new RandomAccessFile(tmp, "rw")) {
                out.setLength(0);
                out.write(Dsp.wavFloatHeader(info.channels, info.sampleRate, payload));
                copyRafBytes(src, info.dataStart, out, 44L, payload);
                out.setLength(44L + payload);
                out.getFD().sync();
            }
            atomicReplaceFile(tmp, raw);
        } catch (Throwable t) {
            deleteQuietly(tmp);
            rethrowThrowable(t);
        }
    }

    /**
     * Crops `raw` atomically so only `[startFrame, endFrame)` remains, with
     * zero-crossing snap and 5 ms raised-cosine fade-in/fade-out at the edges.
     */
    public static long cropToSelection(File raw, long startFrame,
                                       long endFrame, UndoJournal undo)
            throws Exception {
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
        int ch = info.channels;
        long totalFrames = info.dataBytes / 4 / ch;
        if (startFrame < 0) startFrame = 0;
        if (endFrame > totalFrames) endFrame = totalFrames;
        final int minTol = Dsp.endToleranceFrames(info.sampleRate);
        final int cfFrames = Dsp.crossfadeFrameCount(info.sampleRate);
        if (endFrame - startFrame < minTol) {
            throw new IllegalArgumentException("selection too short");
        }

        File tmp = new File(raw.getParentFile(), raw.getName() + ".edit.tmp");
        boolean snapshotRecorded = false;
        try {
            long keepBytes;
            try (RandomAccessFile src = new RandomAccessFile(raw, "r");
                 RandomAccessFile out = new RandomAccessFile(tmp, "rw")) {
                long snappedStart = Dsp.snapToZeroCrossing(src, info.dataStart, ch,
                        startFrame, totalFrames, cfFrames);
                long snappedEnd = Dsp.snapToZeroCrossing(src, info.dataStart, ch,
                        endFrame, totalFrames, cfFrames);
                if (snappedStart < snappedEnd
                        && snappedEnd - snappedStart >= minTol) {
                    startFrame = snappedStart;
                    endFrame = snappedEnd;
                }
                long keepFrames = endFrame - startFrame;
                long frameBytes = ch * 4L;
                keepBytes = keepFrames * frameBytes;

                out.setLength(0);
                out.write(Dsp.wavFloatHeader(ch, info.sampleRate, keepBytes));
                copyRafBytes(src, info.dataStart + startFrame * frameBytes,
                        out, 44L, keepBytes);
                // Apply 240-frame (5ms) edge fades to prevent start/end clicks
                int fadeFrames = (int) Math.min(cfFrames, keepFrames / 4);
                if (fadeFrames > 0) {
                    applyEdgeFade(out, 44L, ch, fadeFrames, true);
                    applyEdgeFade(out, 44L + (keepFrames - fadeFrames) * frameBytes,
                            ch, fadeFrames, false);
                }
                out.setLength(44L + keepBytes);
                out.seek(0);
                out.write(Dsp.wavFloatHeader(ch, info.sampleRate, keepBytes));
                out.getFD().sync();
            }
            if (undo != null) {
                snapshotRecorded = undo.recordSnapshot(raw);
                if (!snapshotRecorded) {
                    deleteQuietly(tmp);
                    return -1L;
                }
            }
            atomicReplaceFile(tmp, raw);
            WaveformView.deletePeaksSidecar(raw);
            return keepBytes;
        } catch (Throwable t) {
            deleteQuietly(tmp);
            if (undo != null && snapshotRecorded) {
                try {
                    undo.discardTopUndo();
                } catch (Throwable ignored) {}
            }
            rethrowThrowable(t);
            return 0L; // unreachable
        }
    }

    /**
     * Deletes `[startFrame, endFrame)` from `raw` atomically, crossfading the
     * 240 frames across the cut boundary so the splice is completely seamless.
     */
    public static long deleteSelection(File raw, long startFrame,
                                       long endFrame, UndoJournal undo)
            throws Exception {
        normalizeFloatDataStart(raw);
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
        int ch = info.channels;
        long totalFrames = info.dataBytes / 4 / ch;
        startFrame = Math.max(0, Math.min(totalFrames, startFrame));
        endFrame = Math.max(startFrame, Math.min(totalFrames, endFrame));
        long delFrames = endFrame - startFrame;
        if (delFrames <= 0) return info.dataBytes;
        final int minTol = Dsp.endToleranceFrames(info.sampleRate);
        final int cfFrames = Dsp.crossfadeFrameCount(info.sampleRate);
        if (delFrames >= totalFrames - minTol) {
            throw new IllegalArgumentException("cannot delete entire take");
        }

        long frameBytes = ch * 4L;
        int fade;
        try (RandomAccessFile r = new RandomAccessFile(raw, "r")) {
            long snappedStart = Dsp.snapToZeroCrossing(r, info.dataStart, ch,
                    startFrame, totalFrames, cfFrames);
            long snappedEnd = Dsp.snapToZeroCrossing(r, info.dataStart, ch,
                    endFrame, totalFrames, cfFrames);
            if (snappedStart < snappedEnd) {
                startFrame = snappedStart;
                endFrame = snappedEnd;
            }
            delFrames = endFrame - startFrame;
            if (delFrames >= totalFrames - minTol) {
                throw new IllegalArgumentException("cannot delete entire take");
            }
            fade = (int) Math.min(cfFrames,
                    Math.min(startFrame, totalFrames - endFrame));
        }

        File tmp = new File(raw.getParentFile(), raw.getName() + ".edit.tmp");
        boolean snapshotRecorded = false;
        try {
            long newPayloadBytes;
            try (RandomAccessFile src = new RandomAccessFile(raw, "r");
                 RandomAccessFile out = new RandomAccessFile(tmp, "rw")) {
                float[] crossfaded = null;
                if (fade > 0) {
                    float[] pre = readFloatFrames(src,
                            info.dataStart + (startFrame - fade) * frameBytes,
                            fade, ch);
                    float[] post = readFloatFrames(src,
                            info.dataStart + endFrame * frameBytes,
                            fade, ch);
                    crossfaded = new float[fade * ch];
                    Dsp.crossfadeFrames(pre, 0, post, 0, crossfaded, 0, fade, ch);
                }

                long prefixFrames = Math.max(0, startFrame - fade);
                long prefixBytes = prefixFrames * frameBytes;
                out.setLength(0);
                out.write(Dsp.wavFloatHeader(ch, info.sampleRate, 0));
                copyRafBytes(src, info.dataStart, out, 44L, prefixBytes);

                long writePos = 44L + prefixBytes;
                if (crossfaded != null) {
                    out.seek(writePos);
                    Dsp.writeFloatsLE(out, crossfaded, 0, crossfaded.length);
                    writePos += fade * frameBytes;
                }

                // Copy surviving tail [endFrame + fade, totalFrames) to writePos
                long readPos = info.dataStart + (endFrame + fade) * frameBytes;
                long tailBytes = Math.max(0,
                        (totalFrames - (endFrame + fade)) * frameBytes);
                copyRafBytes(src, readPos, out, writePos, tailBytes);

                newPayloadBytes = (writePos - 44L) + tailBytes;
                out.setLength(44L + newPayloadBytes);
                out.seek(0);
                out.write(Dsp.wavFloatHeader(ch, info.sampleRate, newPayloadBytes));
                out.getFD().sync();
            }

            if (undo != null) {
                long deltaOff = info.dataStart + (startFrame - fade) * frameBytes;
                long deltaLen = (delFrames + 2L * fade) * frameBytes;
                snapshotRecorded = undo.recordRangeSnapshot(raw, deltaOff, deltaLen);
                if (!snapshotRecorded) {
                    deleteQuietly(tmp);
                    return -1L;
                }
            }
            atomicReplaceFile(tmp, raw);
            WaveformView.deletePeaksSidecar(raw);
            return newPayloadBytes;
        } catch (Throwable t) {
            deleteQuietly(tmp);
            if (undo != null && snapshotRecorded) {
                try {
                    undo.discardTopUndo();
                } catch (Throwable ignored) {}
            }
            rethrowThrowable(t);
            return 0L; // unreachable
        }
    }

    /**
     * Applies a duration-changing or offline effect (Change Tempo, Change Speed,
     * Change Pitch, Paulstretch, Sliding Stretch, Fade, Timeline Utility,
     * Truncate Silence, Audio Generator) to {@code [startFrame, endFrame)} of
     * {@code raw} using bounded-chunk file streaming.
     *
     * <p>The region is streamed through {@link AudioProcessor#processOfflineRangeToFile}
     * to a temporary file in bounded chunks, then spliced back into {@code raw}
     * in 64 KB blocks so multi-minute or multi-hour takes never OOM.
     *
     * @return the new total frame count of the file, or -1 when the effect
     *         produced no output
     */
    public static long applyLengthChangingEffectToRange(
            File raw, long startFrame, long endFrame,
            AudioProcessor processor, UndoJournal undo) throws Exception {
        if (raw == null || processor == null) return -1;
        normalizeFloatDataStart(raw);
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
        int ch = info.channels;
        long totalFrames = info.dataBytes / 4 / ch;
        startFrame = Math.max(0, Math.min(totalFrames, startFrame));
        endFrame = Math.max(startFrame, Math.min(totalFrames, endFrame));
        long selFrames = endFrame - startFrame;
        if (selFrames <= 0) return -1;

        float mix = processor.getWetDryMix();
        if (mix <= 0.001f) return totalFrames;

        File dir = raw.getParentFile();
        File renderTmp = null;
        File editTmp = new File(raw.getParentFile(), raw.getName() + ".edit.tmp");
        boolean snapshotRecorded = false;
        try {
            renderTmp = dir != null
                    ? File.createTempFile("takeone_lcrender_", ".wav", dir)
                    : File.createTempFile("takeone_lcrender_", ".wav");
            long newFrames = processor.processOfflineRangeToFile(
                    raw, startFrame, endFrame, renderTmp, info.sampleRate, ch);
            if (newFrames <= 0 || !renderTmp.exists()) return -1;

            long frameBytes = ch * 4L;
            // The tail begins exactly at endFrame and is appended unchanged at
            // startFrame + newFrames. Both crossfades live inside the replaced
            // selection, so no tail frames are pulled backwards.
            long tailFrames = Math.max(0L, totalFrames - endFrame);

            int baseFade = (int) Math.min(Dsp.crossfadeFrameCount(info.sampleRate),
                    Math.min(selFrames / 2, newFrames / 2));
            int headFade = startFrame > 0 ? baseFade : 0;
            int tailFade = endFrame < totalFrames ? baseFade : 0;
            long newEnd = startFrame + newFrames;
            long newTotal = newEnd + tailFrames;

            FormatConverter.WavInfo rInfo = FormatConverter.readFloatWav(renderTmp);
            try (RandomAccessFile src = new RandomAccessFile(raw, "r");
                 RandomAccessFile rRaf = new RandomAccessFile(renderTmp, "r");
                 RandomAccessFile out = new RandomAccessFile(editTmp, "rw")) {
                float[] origHead = headFade > 0
                        ? readFloatFrames(src,
                                info.dataStart + startFrame * frameBytes,
                                headFade, ch)
                        : null;
                float[] origTail = tailFade > 0
                        ? readFloatFrames(src,
                                info.dataStart + (endFrame - tailFade) * frameBytes,
                                tailFade, ch)
                        : null;

                out.setLength(0);
                out.write(Dsp.wavFloatHeader(ch, info.sampleRate, newTotal * frameBytes));

                // 1) Untouched prefix [0, startFrame)
                copyRafBytes(src, info.dataStart, out, 44L, startFrame * frameBytes);

                // 2) Rendered selection [startFrame, newEnd)
                out.seek(44L + startFrame * frameBytes);
                rRaf.seek(rInfo.dataStart);
                byte[] copyBuf = new byte[CHUNK_BYTES];
                long leftBytes = newFrames * frameBytes;
                while (leftBytes > 0) {
                    int want = (int) Math.min((long) copyBuf.length, leftBytes);
                    int n = rRaf.read(copyBuf, 0, want);
                    if (n <= 0) break;
                    out.write(copyBuf, 0, n);
                    leftBytes -= n;
                }

                if (headFade > 0) {
                    float[] wet = readFloatFrames(rRaf, rInfo.dataStart,
                            headFade, ch);
                    for (int f = 0; f < headFade; f++) {
                        float u = (headFade == 1) ? 1f
                                : (f / (float) (headFade - 1));
                        float gWet = 0.5f * (1f - (float) Math.cos(Math.PI * u));
                        float gDry = 1f - gWet;
                        for (int c = 0; c < ch; c++) {
                            int i = f * ch + c;
                            wet[i] = origHead[i] * gDry + wet[i] * gWet;
                        }
                    }
                    out.seek(44L + startFrame * frameBytes);
                    Dsp.writeFloatsLE(out, wet, 0, wet.length);
                }

                if (tailFade > 0) {
                    float[] wet = readFloatFrames(rRaf,
                            rInfo.dataStart + (newFrames - tailFade) * frameBytes,
                            tailFade, ch);
                    for (int f = 0; f < tailFade; f++) {
                        float u = (tailFade == 1) ? 1f
                                : (f / (float) (tailFade - 1));
                        float gDry = 0.5f * (1f - (float) Math.cos(Math.PI * u));
                        float gWet = 1f - gDry;
                        for (int c = 0; c < ch; c++) {
                            int i = f * ch + c;
                            wet[i] = wet[i] * gWet + origTail[i] * gDry;
                        }
                    }
                    out.seek(44L + (newEnd - tailFade) * frameBytes);
                    Dsp.writeFloatsLE(out, wet, 0, wet.length);
                }

                // 3) Untouched tail [endFrame, totalFrames)
                if (tailFrames > 0) {
                    copyRafBytes(src, info.dataStart + endFrame * frameBytes,
                            out, 44L + newEnd * frameBytes, tailFrames * frameBytes);
                }

                out.setLength(44L + newTotal * frameBytes);
                out.seek(0);
                out.write(Dsp.wavFloatHeader(ch, info.sampleRate,
                        newTotal * frameBytes));
                out.getFD().sync();
            }

            if (undo != null) {
                snapshotRecorded = undo.recordRangeSnapshot(raw,
                        info.dataStart + startFrame * frameBytes,
                        selFrames * frameBytes);
                if (!snapshotRecorded) {
                    return -1L;
                }
            }
            atomicReplaceFile(editTmp, raw);
            WaveformView.deletePeaksSidecar(raw);
            return newTotal;
        } catch (Throwable t) {
            deleteQuietly(editTmp);
            if (undo != null && snapshotRecorded) {
                try {
                    undo.discardTopUndo();
                } catch (Throwable ignored) {}
            }
            rethrowThrowable(t);
            return -1L; // unreachable
        } finally {
            deleteQuietly(renderTmp);
            deleteQuietly(editTmp);
        }
    }

    /** Progress callback for long full-file DSP bakes (0..100). */
    public interface Progress {
        void onProgress(int pct);
    }

    /**
     * Applies `chain` in-place to `[startFrame, endFrame)` of `raw`.
     */
    public static boolean applyDspToRange(File raw, long startFrame, long endFrame,
                                          DspChain chain, UndoJournal undo)
            throws Exception {
        return applyDspToRange(raw, startFrame, endFrame, chain, undo, null);
    }

    public static boolean applyDspToRangeWithProgress(
            File raw, long startFrame, long endFrame, DspChain chain,
            Progress progress) throws Exception {
        return applyDspToRange(raw, startFrame, endFrame, chain,
                (UndoJournal) null, progress);
    }

    private static boolean applyDspToRange(File raw, long startFrame, long endFrame,
                                           DspChain chain, UndoJournal undo,
                                           Progress progress)
            throws Exception {
        if (chain == null || !chain.isActive()) return false;
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
        int ch = info.channels;
        long totalFrames = info.dataBytes / 4 / ch;
        startFrame = Math.max(0, Math.min(totalFrames, startFrame));
        endFrame = Math.max(startFrame, Math.min(totalFrames, endFrame));
        long selFrames = endFrame - startFrame;
        if (selFrames <= 0) return false;
        // Configure the chain for the file's real sample rate, reset states,
        // and run two-pass measurement BEFORE querying tailFrames so the undo
        // range snapshot captures the true tail for this sample rate.
        chain.setSampleRate(info.sampleRate);
        chain.reset();
        chain.prepareOffline(raw, startFrame, endFrame, info.sampleRate, ch);

        long frameBytes = ch * 4L;
        int tailFrames = Math.max(0, chain.getTailFrames());
        long maxTouchedEndFrame = Math.min(totalFrames, endFrame + tailFrames);
        long touchByteStart = info.dataStart + startFrame * frameBytes;
        long touchByteLen = Math.max(0L, (maxTouchedEndFrame - startFrame) * frameBytes);

        final int latencyFrames = Math.max(0, chain.getLatencyFrames());
        int maxFade = (int) Math.min(Dsp.crossfadeFrameCount(info.sampleRate), selFrames / 2);
        int headFade = (startFrame > 0) ? maxFade : 0;
        int tailFade = (endFrame < totalFrames) ? maxFade : 0;

        File tmp = new File(raw.getParentFile(), raw.getName() + ".edit.tmp");
        boolean snapshotRecorded = true;
        boolean undoPushed = false;
        try {
            try (RandomAccessFile src = new RandomAccessFile(raw, "r");
                 RandomAccessFile out = new RandomAccessFile(tmp, "rw")) {
                out.setLength(0);
                // Copy WAV header + untouched prefix [0, startFrame)
                copyRafBytes(src, 0L, out, 0L, info.dataStart + startFrame * frameBytes);

                // Snapshot dry boundary frames from source.
                float[] origHead = headFade > 0
                        ? readFloatFrames(src,
                                info.dataStart + startFrame * frameBytes,
                                headFade, ch)
                        : null;
                float[] origTail = tailFade > 0
                        ? readFloatFrames(src,
                                info.dataStart + (endFrame - tailFade) * frameBytes,
                                tailFade, ch)
                        : null;

                // Pre-roll warm-up over up to 240 frames before startFrame so
                // minimum-phase biquad states and envelope followers settle before
                // the splice.
                int preRoll = (int) Math.min(Dsp.crossfadeFrameCount(info.sampleRate), startFrame);
                if (preRoll > 0) {
                    float[] warm = readFloatFrames(src,
                            info.dataStart + (startFrame - preRoll) * frameBytes,
                            preRoll, ch);
                    chain.processInPlace(warm, preRoll);
                }

                float[] postContext = null;
                int postContextFrames = 0;
                if (latencyFrames > 0) {
                    postContextFrames = (int) Math.min(latencyFrames,
                            Math.max(0L, totalFrames - endFrame));
                    if (postContextFrames > 0) {
                        postContext = readFloatFrames(src,
                                info.dataStart + endFrame * frameBytes,
                                postContextFrames, ch);
                    }
                    int primeRemaining = latencyFrames;
                    long primePos = startFrame;
                    int primeChunk = 1024;
                    float[] primeBuf = new float[primeChunk * ch];
                    while (primeRemaining > 0) {
                        int step = Math.min(primeChunk, primeRemaining);
                        int fromSel = (int) Math.max(0L,
                                Math.min((long) step, endFrame - primePos));
                        if (fromSel > 0) {
                            float[] tmpRead = readFloatFrames(src,
                                    info.dataStart + primePos * frameBytes,
                                    fromSel, ch);
                            System.arraycopy(tmpRead, 0, primeBuf, 0, fromSel * ch);
                        }
                        if (fromSel < step) {
                            for (int f = fromSel; f < step; f++) {
                                long postIdx = (primePos + f) - endFrame;
                                for (int c = 0; c < ch; c++) {
                                    primeBuf[f * ch + c] = (postContext != null
                                            && postIdx >= 0 && postIdx < postContextFrames)
                                            ? postContext[(int) postIdx * ch + c]
                                            : 0f;
                                }
                            }
                        }
                        chain.processInPlace(primeBuf, step);
                        primePos += step;
                        primeRemaining -= step;
                    }
                }

                int chunkFrames = MemoryBudget.chunkFrames(32768, ch);
                byte[] rawBuf = new byte[chunkFrames * ch * 4];
                float[] fBuf = new float[chunkFrames * ch];
                ByteBuffer bb = ByteBuffer.wrap(rawBuf).order(ByteOrder.LITTLE_ENDIAN);

                long cur = startFrame;
                long tailFadeStartFrame = endFrame - tailFade;
                while (cur < endFrame) {
                    int want = (int) Math.min(chunkFrames, endFrame - cur);
                    long inStart = cur + latencyFrames;
                    int fromFile = (int) Math.max(0L,
                            Math.min((long) want, endFrame - inStart));
                    if (fromFile > 0) {
                        src.seek(info.dataStart + inStart * frameBytes);
                        src.readFully(rawBuf, 0, fromFile * ch * 4);
                        bb.clear();
                        bb.limit(fromFile * ch * 4);
                        bb.asFloatBuffer().get(fBuf, 0, fromFile * ch);
                    }
                    if (fromFile < want) {
                        for (int f = fromFile; f < want; f++) {
                            long absFrame = inStart + f;
                            long postIdx = absFrame - endFrame;
                            for (int c = 0; c < ch; c++) {
                                fBuf[f * ch + c] = (postContext != null
                                        && postIdx >= 0 && postIdx < postContextFrames)
                                        ? postContext[(int) postIdx * ch + c]
                                        : 0f;
                            }
                        }
                    }

                    chain.processInPlace(fBuf, want);
                    if (progress != null) {
                        int pct = (int) ((cur + want - startFrame) * 100L
                                / Math.max(1L, selFrames));
                        progress.onProgress(Math.max(0, Math.min(100, pct)));
                    }

                    // Head seam: dry origHead -> wet, over [startFrame, startFrame+headFade).
                    if (headFade > 0 && cur < startFrame + headFade) {
                        int fStart = (int) (cur - startFrame);
                        int fEnd = (int) Math.min(headFade, fStart + want);
                        for (int f = fStart; f < fEnd; f++) {
                            int localFrame = f - fStart;
                            float u = (headFade == 1) ? 1f : (f / (float) (headFade - 1));
                            float gWet = 0.5f * (1f - (float) Math.cos(Math.PI * u));
                            float gDry = 1f - gWet;
                            int baseBuf = localFrame * ch;
                            int baseOrig = f * ch;
                            for (int c = 0; c < ch; c++) {
                                fBuf[baseBuf + c] = origHead[baseOrig + c] * gDry
                                        + fBuf[baseBuf + c] * gWet;
                            }
                        }
                    }

                    // Tail seam: wet -> dry origTail, over [endFrame-tailFade, endFrame).
                    if (tailFade > 0 && cur + want > tailFadeStartFrame) {
                        long overlapStart = Math.max(cur, tailFadeStartFrame);
                        long overlapEnd = Math.min(cur + want, endFrame);
                        for (long frame = overlapStart; frame < overlapEnd; frame++) {
                            int f = (int) (frame - tailFadeStartFrame);
                            int localFrame = (int) (frame - cur);
                            float u = (tailFade == 1) ? 1f : (f / (float) (tailFade - 1));
                            float gDry = 0.5f * (1f - (float) Math.cos(Math.PI * u));
                            float gWet = 1f - gDry;
                            int baseBuf = localFrame * ch;
                            int baseOrig = f * ch;
                            for (int c = 0; c < ch; c++) {
                                fBuf[baseBuf + c] = fBuf[baseBuf + c] * gWet
                                        + origTail[baseOrig + c] * gDry;
                            }
                        }
                    }

                    long outPos = info.dataStart + cur * frameBytes;
                    bb.clear();
                    bb.asFloatBuffer().put(fBuf, 0, want * ch);
                    out.seek(outPos);
                    out.write(rawBuf, 0, want * ch * 4);
                    cur += want;
                }

                // ---- Tail flushing ------------------------------------------------
                long afterTailFrame = endFrame;
                if (tailFrames > 0) {
                    long tailStart = endFrame;
                    long tailEnd = Math.min(totalFrames, endFrame + tailFrames);
                    if (tailEnd > tailStart) {
                        flushTailIntoRange(src, out, info, chain, tailStart, tailEnd, ch);
                        afterTailFrame = tailEnd;
                    }
                }

                // Copy untouched remainder [afterTailFrame, end-of-file)
                long remainingStartByte = info.dataStart + afterTailFrame * frameBytes;
                long srcLen = src.length();
                if (srcLen > remainingStartByte) {
                    copyRafBytes(src, remainingStartByte, out, remainingStartByte,
                            srcLen - remainingStartByte);
                }
                out.getFD().sync();
            }

            if (undo != null) {
                snapshotRecorded = undo.recordRangeSnapshot(
                        raw, touchByteStart, touchByteLen);
                undoPushed = snapshotRecorded;
                if (!snapshotRecorded) {
                    deleteQuietly(tmp);
                    return false;
                }
            }
            atomicReplaceFile(tmp, raw);
            WaveformView.deletePeaksSidecar(raw);
        } catch (Throwable t) {
            deleteQuietly(tmp);
            if (undo != null && undoPushed) {
                try {
                    undo.discardTopUndo();
                } catch (Throwable ignored) {}
            }
            rethrowThrowable(t);
        }
        return snapshotRecorded;
    }

    /**
     * Renders the chain's decaying tail into `[tailStart, tailEnd)` and adds
     * it to the dry audio read from {@code src}, writing the sum to {@code out}.
     */
    private static void flushTailIntoRange(RandomAccessFile src,
                                           RandomAccessFile out,
                                           FormatConverter.WavInfo info,
                                           DspChain chain, long tailStart,
                                           long tailEnd, int ch)
            throws Exception {
        long frameBytes = ch * 4L;
        int chunk = AudioProcessor.DEFAULT_DSP_CHUNK_FRAMES;
        float[] dry = new float[chunk * ch];
        float[] wet = new float[chunk * ch];
        byte[] io = new byte[chunk * ch * 4];
        java.nio.ByteBuffer ioBuf = java.nio.ByteBuffer.wrap(io)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        long pos = tailStart;
        while (pos < tailEnd) {
            int want = (int) Math.min(chunk, tailEnd - pos);
            int samples = want * ch;
            src.seek(info.dataStart + pos * frameBytes);
            src.readFully(io, 0, samples * 4);
            ioBuf.clear();
            ioBuf.limit(samples * 4);
            ioBuf.asFloatBuffer().get(dry, 0, samples);
            java.util.Arrays.fill(wet, 0f);
            chain.processInPlace(wet, want);
            for (int f = 0; f < want; f++) {
                long absFrame = pos + f;
                // 5 ms ramp-in so the tail never steps at the boundary.
                float ramp = 1f;
                int tailCf = Dsp.crossfadeFrameCount(info.sampleRate);
                if (absFrame < tailStart + tailCf) {
                    float u = (absFrame - tailStart) / (float) tailCf;
                    ramp = 0.5f * (1f - (float) Math.cos(Math.PI * u));
                }
                for (int c = 0; c < ch; c++) {
                    int idx = f * ch + c;
                    wet[idx] = dry[idx] + wet[idx] * ramp;
                }
            }
            out.seek(info.dataStart + pos * frameBytes);
            Dsp.writeFloatsLE(out, wet, 0, want * ch);
            pos += want;
        }
    }

    /**
     * Streams {@code [startFrame, endFrame)} from {@code raw} in bounded
     * chunks (sized by {@link MemoryBudget#chunkFrames}) and invokes
     * {@code consumer} for each chunk without allocating a full-take array.
     *
     * @return total number of frames streamed.
     */
    public static long forEachFloatChunk(File raw, long startFrame,
                                         long endFrame, int desiredChunkFrames,
                                         FloatChunkConsumer consumer)
            throws Exception {
        if (raw == null || !raw.exists() || consumer == null) return 0L;
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
        int ch = Math.max(1, info.channels);
        long totalFrames = info.dataBytes / 4L / ch;
        startFrame = Math.max(0L, Math.min(totalFrames, startFrame));
        endFrame = Math.max(startFrame, Math.min(totalFrames, endFrame));
        long count = endFrame - startFrame;
        if (count <= 0) return 0L;

        int chunkFrames = MemoryBudget.chunkFrames(
                Math.max(1024, desiredChunkFrames), ch);
        byte[] rawBuf = new byte[chunkFrames * ch * 4];
        float[] fBuf = new float[chunkFrames * ch];
        ByteBuffer bb = ByteBuffer.wrap(rawBuf).order(ByteOrder.LITTLE_ENDIAN);
        long frameBytes = ch * 4L;
        long cur = startFrame;

        try (RandomAccessFile raf = new RandomAccessFile(raw, "r")) {
            while (cur < endFrame) {
                int want = (int) Math.min((long) chunkFrames, endFrame - cur);
                raf.seek(info.dataStart + cur * frameBytes);
                raf.readFully(rawBuf, 0, want * ch * 4);
                bb.clear();
                bb.limit(want * ch * 4);
                bb.asFloatBuffer().get(fBuf, 0, want * ch);
                consumer.onChunk(fBuf, want, ch, cur);
                cur += want;
            }
        }
        return count;
    }

    /** Reads an interleaved frame range from a 32-bit float WAV for analysis. */
    static float[] readFloatSelection(File raw, long startFrame, long endFrame)
            throws Exception {
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
        int ch = Math.max(1, info.channels);
        long totalFrames = info.dataBytes / 4 / ch;
        startFrame = Math.max(0L, Math.min(totalFrames, startFrame));
        endFrame = Math.max(startFrame, Math.min(totalFrames, endFrame));
        long count = endFrame - startFrame;
        if (count <= 0) return new float[0];
        int maxSafeFrames = (Integer.MAX_VALUE / 4) / ch;
        int frames = (int) Math.min(count, (long) maxSafeFrames);
        try (RandomAccessFile raf = new RandomAccessFile(raw, "r")) {
            return readFloatFrames(raf,
                    info.dataStart + startFrame * ch * 4L, frames, ch);
        }
    }

    private static float[] readFloatFrames(RandomAccessFile raf, long bytePos,
                                           int frames, int ch) throws Exception {
        int cCount = Math.max(1, ch);
        int totalSamples = frames * cCount;
        if (totalSamples <= 0) return new float[0];
        float[] out = new float[totalSamples];
        int chunkSamples = Math.min(totalSamples, CHUNK_BYTES / 4);
        byte[] raw = new byte[chunkSamples * 4];
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        raf.seek(bytePos);
        int readSamples = 0;
        while (readSamples < totalSamples) {
            int wantSamples = Math.min(chunkSamples, totalSamples - readSamples);
            raf.readFully(raw, 0, wantSamples * 4);
            bb.clear();
            bb.limit(wantSamples * 4);
            bb.asFloatBuffer().get(out, readSamples, wantSamples);
            readSamples += wantSamples;
        }
        return out;
    }

    private static void applyEdgeFade(RandomAccessFile raf, long bytePos,
                                      int ch, int frames, boolean fadeIn)
            throws Exception {
        float[] samples = readFloatFrames(raf, bytePos, frames, ch);
        Dsp.applyFadeInPlace(samples, 0, frames, ch, fadeIn);
        raf.seek(bytePos);
        Dsp.writeFloatsLE(raf, samples, 0, samples.length);
    }
}
