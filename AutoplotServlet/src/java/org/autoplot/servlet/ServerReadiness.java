package org.autoplot.servlet;

import java.io.IOException;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Date;
import java.util.UUID;

/** Deployment probes. Never use an existing product as a test file. */
final class ServerReadiness {
    final String id = UUID.randomUUID().toString();
    private final StringBuilder report = new StringBuilder();
    private int failures;

    ServerReadiness() {
        report.append("ScriptGUIServlet readiness ").append(id).append('\n')
                .append(new Date()).append('\n');
    }

    interface Probe { void run() throws Exception; }

    void check(String name, Probe probe) {
        try {
            probe.run();
            report.append("OK: ").append(name).append('\n');
        } catch (Exception | LinkageError ex) {
            failures++;
            report.append("FAIL: ").append(name).append(": ").append(ex).append('\n');
        }
    }

    void note(String message) { report.append(message).append('\n'); }
    boolean ready() { return failures == 0; }
    String summary() { return "Readiness: " + (ready() ? "READY" : "FAILED")
            + " (" + failures + " failed checks), report ID: " + id + "\n"; }
    String details() { return summary() + report; }

    void directory(Path directory) {
        check("Directory " + directory.toAbsolutePath(), () -> {
            Files.createDirectories(directory);
            Path first = Files.createTempFile(directory, ".readiness-", ".tmp");
            Path second = first.resolveSibling(first.getFileName() + ".renamed");
            try {
                byte[] bytes = "Autoplot readiness".getBytes(StandardCharsets.UTF_8);
                Files.write(first, bytes);
                if (!Arrays.equals(bytes, Files.readAllBytes(first))) throw new IOException("Readback mismatch");
                Files.move(first, second, StandardCopyOption.ATOMIC_MOVE);
                Files.delete(second);
                note("  Usable bytes: " + Files.getFileStore(directory).getUsableSpace());
                if (Files.getFileStore(directory).getUsableSpace() == 0) throw new IOException("No usable disk space");
            } finally {
                try { Files.deleteIfExists(first); } finally { Files.deleteIfExists(second); }
            }
        });
    }
}
