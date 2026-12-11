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
                }
            }

            @Override
            public synchronized void setTaskProgress(long n) {
                super.setTaskProgress(n);
                synchronized (Job.this) {
                    progress = n;
                }
            }

            @Override
            public synchronized void setProgressMessage(String s) {
                super.setProgressMessage(s);
                synchronized (Job.this) {
                    message = s;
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
            this.message = message;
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
                byId.put(id, cached);
                return cached;
            }
        }

        Job job = new Job(UUID.randomUUID().toString());
        active.put(product, job);
        byId.put(job.id, job);
        try {
            executor.execute(() -> {
                try {
                    job.status("running", "Running script");
                    work.run(job);

                    // Publish the new cache pointer only after successful execution.
                    Path temp = Files.createTempFile(pointer.getParentFile().toPath(),
                            "product-", ".tmp");
                    try {
                        Files.write(temp, job.id.getBytes(StandardCharsets.UTF_8));
                        Files.move(temp, pointer.toPath(), StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                    job.status("ready", "Product ready");
                    job.done.complete(null);
                } catch (Exception ex) {
                    job.status("failed", ex.toString());
                    job.done.completeExceptionally(ex);
                } finally {
                    synchronized (ScriptJobManager.this) {
                        active.remove(product);
                        // Keep recent execution records for late progress requests.
                        Iterator<Job> it = byId.values().iterator();
                        while (byId.size() > 256 && it.hasNext()) {
                            if (it.next().done.isDone()) {
                                it.remove();
                            }
                        }
                    }
                }
            });
        } catch (RejectedExecutionException ex) {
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
