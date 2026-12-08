package com.brouken.player;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.util.Assertions;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Reads a file off an SMB 2/3 share, straight into the player.
 *
 * <p>SMB has a positioned read, so this is all it takes — no local HTTP server, no Range header to
 * parse, no re-opening the stream in order to seek. {@link DataSource#open} is handed the position
 * it wants and {@code File.read(buffer, offset, ...)} answers from there.
 *
 * <p>Addresses look like {@code smb://host[:port]/share/path/file.mkv}. Credentials, when they are
 * not in the address itself, come from the saved place — see {@link SmbSessions}.
 */
final class SmbDataSource extends BaseDataSource {

    /**
     * The extractor reads the container's structure a byte at a time — Media3's ExtractorInput
     * passes the length straight through, and MatroskaExtractor asks for one byte per EBML id. That
     * is free on a local file and buffered by the transport over http, but over SMB every read is a
     * round trip: 9806 bytes in 30 s from the cues of a 14.7 GB file before this window existed,
     * with the player's own watchdog cancelling the load. So one network read fills a window and the
     * small reads are served from it — 131 797 sub-kilobyte reads per 8 MiB became eight requests.
     *
     * <p>1 MiB because that is what SMB 3 negotiates as its maximum read, and asking for four
     * produces the same number of round trips.
     */
    private static final int WINDOW = 1024 * 1024;

    /**
     * Switches on the uri's scheme: SMB here, everything else to the factory that was already in
     * place. Shaped after {@code DefaultDataSource}, which does the same for the schemes it knows —
     * this only adds the one it does not.
     */
    static final class Factory implements DataSource.Factory {

        private final Context context;
        private final DataSource.Factory fallback;

        Factory(final Context context, final DataSource.Factory fallback) {
            this.context = context.getApplicationContext();
            this.fallback = fallback;
        }

        @Override
        public DataSource createDataSource() {
            return new Switch(new SmbDataSource(context), fallback.createDataSource());
        }
    }

    private static final class Switch implements DataSource {

        private final SmbDataSource smb;
        private final DataSource fallback;

        @Nullable
        private DataSource chosen;

        Switch(final SmbDataSource smb, final DataSource fallback) {
            this.smb = smb;
            this.fallback = fallback;
        }

        @Override
        public void addTransferListener(final TransferListener listener) {
            smb.addTransferListener(listener);
            fallback.addTransferListener(listener);
        }

        @Override
        public long open(final DataSpec dataSpec) throws IOException {
            Assertions.checkState(chosen == null);
            chosen = SmbSessions.SCHEME.equals(dataSpec.uri.getScheme()) ? smb : fallback;
            return chosen.open(dataSpec);
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            return Assertions.checkNotNull(chosen).read(buffer, offset, length);
        }

        @Nullable
        @Override
        public Uri getUri() {
            return chosen == null ? null : chosen.getUri();
        }

        @Override
        public Map<String, List<String>> getResponseHeaders() {
            return chosen == null ? DataSource.super.getResponseHeaders() : chosen.getResponseHeaders();
        }

        @Override
        public void close() throws IOException {
            if (chosen != null) {
                try {
                    chosen.close();
                } finally {
                    chosen = null;
                }
            }
        }
    }

    private final Context context;

    @Nullable
    private Uri uri;
    @Nullable
    private com.hierynomus.smbj.share.File file;
    private long position;
    private long bytesRemaining;
    private boolean opened;

    @Nullable
    private byte[] window;
    private long windowStart;
    private int windowLength;

    /**
     * One window read ahead, started as soon as the current one is half consumed. smbj's reads are
     * positioned and its connection pipelines requests by message id, so a read on another thread
     * does not disturb the one the player is waiting on. The point is to hide the network round trip
     * behind data the player is still chewing through: over SMB every refill was a stall the size of
     * one latency, and on a link with 40 ms to the share that is 40 ms of silence at every window
     * boundary. Reading the next window before it is needed turns that into a memcpy.
     *
     * <p>Deliberately not two windows deep. Each buffered megabyte is a megabyte of memory per
     * player instance and, more importantly, a megabyte fetched that a seek may throw away. One
     * ahead covers the common case — sequential playback — without much waste on the random reads
     * the extractor makes of the container.
     *
     * <p>The prefetch writes into {@link #nextWindow} on the executor thread and never calls
     * {@link #advance(int)}, so it does not move the transfer counters the stats panel reads. Only
     * bytes actually handed to the player are counted, which is what makes a pause show no traffic.
     * The result comes back through the {@link Future} so reading it also publishes the bytes
     * written into the buffer — no separate length flag the two threads would have to agree on.
     */
    @Nullable
    private byte[] nextWindow;
    private long nextWindowStart;
    @Nullable
    private Future<Integer> nextWindowTask;
    private long nextWindowForPosition = -1;

    /** One thread per data source, created only when the first prefetch is actually needed. */
    @Nullable
    private ExecutorService prefetchExecutor;

    private SmbDataSource(final Context context) {
        super(/* isNetwork= */ true);
        this.context = context;
    }

    @Override
    public long open(final DataSpec dataSpec) throws IOException {
        uri = dataSpec.uri;
        transferInitializing(dataSpec);

        file = SmbSessions.open(context, uri);

        position = dataSpec.position;
        final long size = file.getFileInformation().getStandardInformation().getEndOfFile();
        bytesRemaining = dataSpec.length == C.LENGTH_UNSET ? size - position : dataSpec.length;
        if (bytesRemaining < 0) {
            throw new IOException("Position " + position + " past the end of " + uri + " (" + size + ")");
        }

        windowLength = 0;
        // A seek opens at a new position. Anything already being read ahead belongs to the old one;
        // detach its buffer so a task still running cannot write into a window reused here.
        invalidateNextWindow();
        opened = true;
        transferStarted(dataSpec);
        return bytesRemaining;
    }

    @Override
    public int read(final byte[] buffer, final int offset, final int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        if (bytesRemaining == 0) {
            return C.RESULT_END_OF_INPUT;
        }
        final int wanted = (int) Math.min(length, bytesRemaining);

        // A request as big as the window has nothing to gain from being copied through it.
        if (wanted >= WINDOW) {
            windowLength = 0;
            // This jumps past whatever was being read ahead. Drop its buffer too, so a task still
            // in flight cannot later write into a window a new prefetch has taken over.
            invalidateNextWindow();
            final int read = readAt(buffer, offset, position, wanted);
            return read <= 0 ? C.RESULT_END_OF_INPUT : advance(read);
        }

        if (position < windowStart || position >= windowStart + windowLength) {
            // Prefer a window that was read ahead for exactly this position. A seek lands elsewhere
            // and misses, falling back to the synchronous read below. A task still in flight is left
            // alone — isDone() keeps this path non-blocking and publishes what its thread wrote.
            final int prefetched = nextWindowLength();
            if (prefetched > 0 && nextWindowStart == position) {
                final byte[] swap = window;
                window = nextWindow;
                nextWindow = swap;
                windowStart = nextWindowStart;
                windowLength = prefetched;
                clearNextWindow();
            } else {
                // Not served by a prefetch (seek, or a task still in flight). Invalidate it and
                // release its buffer: a task mid-read must not later write into the buffer a new
                // prefetch will own.
                invalidateNextWindow();
                if (window == null) {
                    window = new byte[WINDOW];
                }
                final int fill = (int) Math.min(WINDOW, bytesRemaining);
                final int read = readAt(window, 0, position, fill);
                if (read <= 0) {
                    windowLength = 0;
                    return C.RESULT_END_OF_INPUT;
                }
                windowStart = position;
                windowLength = read;
            }
        }

        final int from = (int) (position - windowStart);
        final int served = Math.min(wanted, windowLength - from);
        System.arraycopy(Assertions.checkNotNull(window), from, buffer, offset, served);

        // Once past the halfway mark the next contiguous window is worth fetching in the
        // background; by the time this one drains the network work is already done.
        if (from + served >= windowLength / 2 && nextWindowForPosition != windowStart + windowLength) {
            startNextWindow(windowStart + windowLength);
        }
        return advance(served);
    }

    /** Queues a read of the window after the current one, at most one in flight at a time. */
    private void startNextWindow(final long at) {
        if (bytesRemaining <= windowLength || at < position) {
            return;
        }
        nextWindowForPosition = at;
        nextWindowStart = at;
        if (nextWindow == null) {
            nextWindow = new byte[WINDOW];
        }
        if (prefetchExecutor == null) {
            prefetchExecutor = Executors.newSingleThreadExecutor(runnable -> {
                final Thread thread = new Thread(runnable, "smb-prefetch");
                thread.setDaemon(true);
                return thread;
            });
        }
        final byte[] target = nextWindow;
        final long requested = at;
        final int fill = (int) Math.min(WINDOW, bytesRemaining - (at - position));
        final com.hierynomus.smbj.share.File current = file;
        if (current == null || fill <= 0) {
            return;
        }
        nextWindowTask = prefetchExecutor.submit(() -> {
            try {
                final int read = current.read(target, requested, 0, fill);
                return read > 0 ? read : 0;
            } catch (final Exception ignored) {
                // A failed prefetch is simply unused: the read path falls back to a synchronous
                // fetch when it reaches this position and the window is not there.
                return 0;
            }
        });
    }

    /**
     * Length of a completed prefetch, or zero when none is ready. Waiting on the Future is what
     * makes the executor thread's write to {@link #nextWindow} visible here.
     */
    private int nextWindowLength() {
        final Future<Integer> task = nextWindowTask;
        if (task == null || !task.isDone()) {
            return 0;
        }
        try {
            return task.get();
        } catch (final Exception ignored) {
            return 0;
        }
    }

    /** Drops an in-flight or completed prefetch, e.g. on seek or close. */
    private void discardNextWindow() {
        if (nextWindowTask != null) {
            nextWindowTask.cancel(false);
        }
        clearNextWindow();
    }

    /**
     * Discards a prefetch and detaches its buffer. Used when the read path falls back to a
     * synchronous fill: a task still running keeps writing the old array, which is now unreferenced
     * here, instead of a buffer the next prefetch will claim.
     */
    private void invalidateNextWindow() {
        if (nextWindowTask != null) {
            nextWindowTask.cancel(false);
        }
        clearNextWindow();
        nextWindow = null;
    }

    private void clearNextWindow() {
        nextWindowTask = null;
        nextWindowForPosition = -1;
    }

    private int readAt(final byte[] into, final int offset, final long at, final int length)
            throws IOException {
        try {
            return Assertions.checkNotNull(file).read(into, at, offset, length);
        } catch (final Exception e) {
            throw new IOException(e);
        }
    }

    private int advance(final int read) {
        position += read;
        bytesRemaining -= read;
        bytesTransferred(read);
        return read;
    }

    @Nullable
    @Override
    public Uri getUri() {
        return uri;
    }

    @Override
    public void close() {
        discardNextWindow();
        if (prefetchExecutor != null) {
            // The thread is a daemon and idle between windows; shutting it down here keeps a
            // rebuilt player from leaving one thread per source behind.
            prefetchExecutor.shutdownNow();
            prefetchExecutor = null;
        }
        try {
            if (file != null) {
                file.close();
            }
        } catch (final Exception ignored) {
            // A closed handle on a connection that has already gone is not news.
        } finally {
            file = null;
            if (opened) {
                opened = false;
                transferEnded();
            }
        }
    }
}
