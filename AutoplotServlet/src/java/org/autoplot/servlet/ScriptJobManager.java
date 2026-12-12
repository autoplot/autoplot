package org.autoplot.servlet;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.logging.Level;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.das2.util.monitor.NullProgressMonitor;

/** Coordinates script executions independently of HTTP request threads. */
final class ScriptJobManager {

    /** A successful product can be reused for one hour. */
    static final long TTL = 3600000L;

    interface Work {
        void run(Job job) throws Exception;
    }

    /** State of one execution, shared by the worker and progress requests. */
    static final class Job {
        final String id;
        final long created = System.currentTimeMillis();
        volatile long updated = created;
        volatile long started;
        volatile long finished;
        volatile String phase = "queued";
        final CompletableFuture<Void> done = new CompletableFuture<>();
        volatile String state = "queued";
        private long size = -1;
        private long progress;
        private String message = "Waiting for worker";

        // Update the snapshot under the job lock, not just the monitor lock.
        final NullProgressMonitor monitor = new NullProgressMonitor() {
            @Override
            public synchronized void setTaskSize(long n) {
                super.setTaskSize(n);
                synchronized (Job.this) {
                    size = n;
                    updated = System.currentTimeMillis();
                }
            }

            @Override
            public synchronized void setTaskProgress(long n) {
                super.setTaskProgress(n);
                synchronized (Job.this) {
                    progress = n;
                    updated = System.currentTimeMillis();
                }
            }

            @Override
            public synchronized void setProgressMessage(String s) {
                super.setProgressMessage(s);
                synchronized (Job.this) {
                    message = s;
                    updated = System.currentTimeMillis();
                }
            }
        };

        Job(String id) {
            this.id = id;
        }

        /** Return the fields expected by the browser's progress poll. */
        synchronized String snapshot() {
            return state + "|" + size + "|" + progress + "|" + message;
        }

        synchronized void status(String state, String message) {
            this.state = state;
            updated = System.currentTimeMillis();
            this.message = message;
        }
    }

    private static final Logger LOG = Logger.getLogger(ScriptJobManager.class.getName());
    private long hits, joined, submitted, completed, failed, rejected;
    private volatile Thread worker;

    synchronized String diagnostics(boolean detailed) {
        StringBuilder b = new StringBuilder();
        b.append("Worker active: ").append(executor.getActiveCount()).append('\n');
        b.append("Queue: ").append(executor.getQueue().size()).append(" / 32\n");
        b.append("Submitted: ").append(submitted).append("\nCompleted: ").append(completed)
                .append("\nFailed: ").append(failed).append("\nRejected: ").append(rejected)
                .append("\nCache hits: ").append(hits).append("\nJoined: ").append(joined).append('\n');
        long now = System.currentTimeMillis();
        for (Job j : byId.values()) {
            if (!detailed && j.done.isDone()) continue;
            b.append(detailed ? j.id : "Job").append(" ").append(j.state)
                    .append(" phase=").append(j.phase).append(" ageMs=").append((j.finished == 0 ? now : j.finished)-j.created)
                    .append(" lastUpdateMs=").append(now-j.updated).append('\n');
        }
        Thread t = worker;
        if (detailed && t != null) {
            b.append("Worker stack:\n");
            for (StackTraceElement frame : t.getStackTrace()) b.append(frame).append('\n');
        }
        return b.toString();
    }

    private void trim() {
        Iterator<Job> it = byId.values().iterator();
        while (byId.size() > 256 && it.hasNext()) {
            if (it.next().done.isDone()) it.remove();
        }
    }

    // Legacy Jython initialization uses process-wide state; serialize execution for now.
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(32));
    private final Map<String, Job> active = new HashMap<>();
    private final Map<String, Job> byId = new LinkedHashMap<>();

    synchronized Job get(String id) {
        return byId.get(id);
    }

    /** Reuse an active execution or a fresh cached product, or queue a new job. */
    synchronized Job submit(String product, File pointer, boolean force, Work work)
            throws IOException {
        Job existing = active.get(product);
        if (existing != null) {
            joined++;
            return existing;
        }

        if (!force && pointer.isFile()
                && System.currentTimeMillis() - pointer.lastModified() < TTL) {
            String id = new String(Files.readAllBytes(pointer.toPath()),
                    StandardCharsets.UTF_8).trim();
            if (id.matches("[a-zA-Z0-9-]{1,100}")
                    && new File(pointer.getParentFile(), id + ".png").isFile()
                    && new File(pointer.getParentFile(), id + ".txt").isFile()) {
                Job cached = new Job(id);
                long ageMinutes = Math.max(0,
                        (System.currentTimeMillis() - pointer.lastModified()) / 60000);
                cached.status("ready", "Cached product · " + ageMinutes + " min old");
                cached.done.complete(null);
                cached.phase = "cache";
                cached.finished = System.currentTimeMillis();
                hits++;
                byId.put(id, cached);
                trim();
                return cached;
            }
        }

        Job job = new Job(UUID.randomUUID().toString());
        active.put(product, job);
        byId.put(job.id, job);
        try {
            executor.execute(() -> {
                try {
                    worker = Thread.currentThread();
                    job.started = System.currentTimeMillis();
                    job.phase = "initializing";
                    job.status("running", "Running script");
                    work.run(job);

                    // Publish the new cache pointer only after successful execution.
                    job.phase = "publishing";
                    Path temp = Files.createTempFile(pointer.getParentFile().toPath(),
                            "product-", ".tmp");
                    try {
                        Files.write(temp, job.id.getBytes(StandardCharsets.UTF_8));
                        Files.move(temp, pointer.toPath(), StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                    job.phase = "complete";
                    job.status("ready", "Product ready");
                    synchronized (ScriptJobManager.this) { completed++; }
                    job.done.complete(null);
                } catch (Throwable ex) {
                    LOG.log(Level.SEVERE, "Script job failed: " + job.id + " phase=" + job.phase, ex);
                    synchronized (ScriptJobManager.this) { failed++; }
                    job.status("failed", "Execution failed; see console or server log. Job " + job.id);
                    job.done.completeExceptionally(ex);
                    if (ex instanceof Error) throw (Error) ex;
                } finally {
                    synchronized (ScriptJobManager.this) {
                        job.finished = System.currentTimeMillis();
                        worker = null;
                        active.remove(product);
                        trim();
                    }
                }
            });
            submitted++;
        } catch (RejectedExecutionException ex) {
            rejected++;
            active.remove(product);
            byId.remove(job.id);
            throw new IOException("Script queue is full", ex);
        }
        return job;
    }

    /** Wait for a known execution without busy waiting. */
    void await(String id, long timeout) throws IOException {
        Job job = get(id);
        if (job == null) {
            return;
        }
        try {
            job.done.get(timeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException(ex);
        } catch (ExecutionException | TimeoutException ex) {
            throw new IOException(ex);
        }
    }

    void close() {
        executor.shutdownNow();
    }
}
