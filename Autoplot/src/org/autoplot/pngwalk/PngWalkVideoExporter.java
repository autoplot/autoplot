package org.autoplot.pngwalk;

import java.awt.Component;
import java.awt.GridLayout;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import javax.swing.JCheckBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.filechooser.FileNameExtensionFilter;
import org.das2.datum.DatumRange;
import org.das2.datum.Units;
import org.das2.util.monitor.ProgressMonitor;
import org.das2.util.monitor.NullProgressMonitor;
import org.das2.components.DasProgressPanel;

public final class PngWalkVideoExporter {

    private static final String FFMPEG = "ffmpeg";

    private PngWalkVideoExporter() {
    }

    /**
     * Display the export dialog and start encoding in
     * a background thread.
     */
    public static void showDialog(
            Component parent, WalkImageSequence seq) {

        if (seq == null || seq.size() == 0) {
            JOptionPane.showMessageDialog(parent,
                    "There are no images to export.");
            return;
        }

        // Check for FFmpeg off the event thread.
        Thread checkThread = new Thread(() -> {
            boolean available = isFFmpegAvailable();

            SwingUtilities.invokeLater(() -> {
                if (available) {
                    showExportOptions(parent, seq);
                } else {
                    showInstallDialog(parent);
                }
            });
        }, "pngwalk-ffmpeg-check");

        checkThread.setDaemon(true);
        checkThread.start();
    }

    private static void showExportOptions(
            Component parent, WalkImageSequence seq) {

        JCheckBox realTime = new JCheckBox(
                "Use image timestamps", true);

        JTextField speedField = new JTextField("1.0", 8);
        JTextField durationField = new JTextField("0.2", 8);
        JTextField qualityField = new JTextField("18", 8);

        JPanel panel = new JPanel(new GridLayout(0, 2, 8, 8));

        panel.add(new JLabel("Timing:"));
        panel.add(realTime);

        panel.add(new JLabel("Playback speed (1 = real-time):"));
        panel.add(speedField);

        panel.add(new JLabel("Fixed/fallback duration (seconds):"));
        panel.add(durationField);

        panel.add(new JLabel("Quality (CRF, lower is better):"));
        panel.add(qualityField);

        int result = JOptionPane.showConfirmDialog(
                parent, panel, "Write PNGWalk to MP4",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE);

        if (result != JOptionPane.OK_OPTION) {
            return;
        }

        final double speed;
        final double fixedDuration;
        final int quality;

        try {
            speed = Double.parseDouble(speedField.getText());
            fixedDuration = Double.parseDouble(
                    durationField.getText());
            quality = Integer.parseInt(qualityField.getText());

            if (!Double.isFinite(speed) || speed <= 0
                    || !Double.isFinite(fixedDuration)
                    || fixedDuration <= 0
                    || quality < 0 || quality > 51) {

                throw new IllegalArgumentException();
            }

        } catch (IllegalArgumentException ex) {
            JOptionPane.showMessageDialog(parent,
                    "Invalid playback speed, duration or quality.",
                    "Invalid settings",
                    JOptionPane.ERROR_MESSAGE);
            return;
        }

        JFileChooser chooser = new JFileChooser();

        chooser.setDialogTitle("Save PNGWalk Video");
        chooser.setFileFilter(
                new FileNameExtensionFilter("MP4 video", "mp4"));
        chooser.setSelectedFile(new File("pngwalk.mp4"));

        if (chooser.showSaveDialog(parent)
                != JFileChooser.APPROVE_OPTION) {
            return;
        }

        File selected = chooser.getSelectedFile();

        if (!selected.getName().toLowerCase(Locale.ROOT)
                .endsWith(".mp4")) {
            selected = new File(selected.getPath() + ".mp4");
        }

        final File output = selected.getAbsoluteFile();
        final boolean useTimestamps = realTime.isSelected();

        if (output.exists()) {
            int overwrite = JOptionPane.showConfirmDialog(
                    parent,
                    "Replace " + output.getName() + "?",
                    "Overwrite existing file",
                    JOptionPane.YES_NO_OPTION);

            if (overwrite != JOptionPane.YES_OPTION) {
                return;
            }
        }

        ProgressMonitor monitor =
                DasProgressPanel.createFramed(SwingUtilities.getWindowAncestor(parent),"Writing PNGWalk Video");

        Thread worker = new Thread(() -> {
            try {
                export(seq, output, useTimestamps,
                        speed, fixedDuration, quality, monitor);

                if (!monitor.isCancelled()) {
                    SwingUtilities.invokeLater(() ->
                        JOptionPane.showMessageDialog(parent,
                                "Video written to:\n" + output));
                }

            } catch (Exception ex) {
                if (!monitor.isCancelled()) {
                    SwingUtilities.invokeLater(() ->
                        JOptionPane.showMessageDialog(parent,
                                ex.toString(),
                                "Video export failed",
                                JOptionPane.ERROR_MESSAGE));
                }
            }
        }, "pngwalk-video-export");

        worker.start();
    }

    /**
     * Test whether FFmpeg is available to this JVM.
     */
    private static boolean isFFmpegAvailable() {

        Process process = null;

        try {
            process = new ProcessBuilder(FFMPEG, "-version")
                    .redirectErrorStream(true)
                    .start();

            // Drain output in the background.
            final Process p = process;

            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(
                        new InputStreamReader(p.getInputStream()))) {

                    while (in.readLine() != null) {
                        // Discard version information.
                    }
                } catch (IOException ex) {
                    // Process may have been terminated.
                }
            });

            reader.setDaemon(true);
            reader.start();

            return process.waitFor(5, TimeUnit.SECONDS)
                    && process.exitValue() == 0;

        } catch (IOException ex) {
            return false;

        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;

        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static void showInstallDialog(Component parent) {

        JOptionPane.showMessageDialog(parent,
                "<html>"
                + "<h2>FFmpeg is required</h2>"
                + "PNGWalk uses FFmpeg to create video files.<br>"
                + "FFmpeg is free and is not bundled with Autoplot."
                + "<br><br>"
                + "<b>Linux (Debian, Ubuntu, Mint):</b><br>"
                + "<tt>sudo apt install ffmpeg</tt><br><br>"
                + "<b>macOS (Homebrew):</b><br>"
                + "<tt>brew install ffmpeg</tt><br><br>"
                + "<b>Windows:</b><br>"
                + "<tt>winget install Gyan.FFmpeg</tt><br><br>"
                + "Downloads and instructions:<br>"
                + "https://ffmpeg.org/download.html<br><br>"
                + "Make sure ffmpeg is available on your PATH,<br>"
                + "then restart Autoplot and try again."
                + "</html>",
                "FFmpeg Not Available",
                JOptionPane.INFORMATION_MESSAGE);
    }

    /**
     * Calculate the duration of a frame in video seconds.
     *
     * Each image remains visible until the timestamp of
     * the following image.
     */
    private static double frameDuration(
            WalkImageSequence seq,
            int index,
            boolean realTime,
            double speed,
            double fallback) {

        double duration = fallback;

        if (realTime) {

            DatumRange current =
                    seq.imageAt(index).getDatumRange();

            if (current != null) {

                if (index + 1 < seq.size()) {

                    DatumRange next = seq.imageAt(index + 1)
                            .getDatumRange();

                    if (next != null) {
                        duration = next.min()
                                .subtract(current.min())
                                .doubleValue(Units.seconds);
                    }

                } else {

                    // The last image has no following timestamp.
                    // Use the width of its DatumRange instead.
                    duration = current.width()
                            .doubleValue(Units.seconds);
                }
            }
        }

        if (!Double.isFinite(duration) || duration <= 0) {
            duration = fallback;
        }

        // Use millisecond resolution.
        return Math.max(0.001, duration / speed);
    }

    /**
     * Export all images in the sequence.
     *
     * This method must not be called on the event thread.
     */
    public static void export(
            WalkImageSequence seq,
            File output,
            boolean realTime,
            double speed,
            double fixedDuration,
            int quality,
            ProgressMonitor monitor)
            throws IOException, InterruptedException {

        if (monitor == null) {
            monitor = new NullProgressMonitor();
        }

        final int count = seq.size();

        if (count == 0) {
            throw new IOException("Empty image sequence.");
        }

        Path tempDir = null;
        Path partialOutput = null;
        Process process = null;

        monitor.setTaskSize(1000);
        monitor.started();

        try {
            tempDir = Files.createTempDirectory("pngwalk-video-");

            partialOutput = Files.createTempFile(
                    output.getAbsoluteFile()
                            .getParentFile().toPath(),
                    ".pngwalk-", ".mp4");

            Path manifest = tempDir.resolve("frames.txt");

            double totalDuration = 0;
            String lastFilename = null;

            int width = 0;
            int height = 0;

            monitor.setProgressMessage("Preparing images");

            try (BufferedWriter writer = Files.newBufferedWriter(
                    manifest, StandardCharsets.UTF_8)) {

                writer.write("ffconcat version 1.0");
                writer.newLine();

                for (int i = 0; i < count; i++) {

                    if (monitor.isCancelled()) {
                        return;
                    }

                    monitor.setTaskProgress(
                            500L * i / count);

                    monitor.setProgressMessage(
                            "Preparing image " + (i + 1)
                            + " of " + count);

                    BufferedImage image =
                            seq.imageAt(i).getImage();
                    while ( image==null ) {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException ex) {
                            throw new RuntimeException(ex);
                        }
                        image= seq.imageAt(i).getImage();
                    }
                    
                    if (i == 0) {
                        width = image.getWidth();
                        height = image.getHeight();
                    }

                    if (image.getWidth() != width
                            || image.getHeight() != height) {

                        throw new IOException(
                                "Image " + i
                                + " has different dimensions.");
                    }

                    String filename = String.format(
                            Locale.ROOT, "frame%08d.png", i);

                    File frameFile = tempDir.resolve(
                            filename).toFile();

                    if (!ImageIO.write(image, "png", frameFile)) {
                        throw new IOException(
                                "No PNG writer available.");
                    }

                    double duration = frameDuration(
                            seq, i, realTime,
                            speed, fixedDuration);
                    System.err.printf(Locale.ROOT,
                        "Frame %d: %s, duration=%.6f seconds%n",
                        i,
                        seq.imageAt(i).getDatumRange(),
                        duration);
                    
                    totalDuration += duration;

                    writer.write("file '" + filename + "'");
                    writer.newLine();

                    writer.write(String.format(Locale.ROOT,
                            "duration %.6f", duration));

                    writer.newLine();

                    lastFilename = filename;
                }
                
                System.err.println("Expected movie duration: "
                    + totalDuration + " seconds");
                
                // FFmpeg needs one additional frame to establish
                // the end timestamp of the preceding frame.
                writer.write("file '" + lastFilename + "'");
                writer.newLine();
            }

            if (monitor.isCancelled()) {
                return;
            }

            monitor.setTaskProgress(500);
            monitor.setProgressMessage("Encoding MP4");

            String[] command = {
                FFMPEG,
                "-hide_banner",
                "-nostdin",
                "-loglevel", "error",
                "-y",
                "-f", "concat",
                "-safe", "0",
                "-r", "1000",
                "-i", manifest.toAbsolutePath().toString(),
                "-an",
                "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2",
                "-c:v", "libx264",
                "-preset", "medium",
                "-crf", String.valueOf(quality),
                "-pix_fmt", "yuv420p",
                "-vsync", "vfr",
                "-enc_time_base", "1:1000",
                "-video_track_timescale", "1000",
                "-movflags", "+faststart",
                "-progress", "pipe:1",
                "-nostats",
                partialOutput.toAbsolutePath().toString()
            };

            ProcessBuilder builder =
                    new ProcessBuilder(Arrays.asList(command));

            builder.directory(tempDir.toFile());
            builder.redirectErrorStream(true);

            process = builder.start();

            // Drain FFmpeg output separately so cancellation
            // works even when FFmpeg is not producing messages.
            final Process encoder = process;
            final ProgressMonitor progress = monitor;
            final double movieDuration = totalDuration;

            StringBuffer errors = new StringBuffer();

            Thread reader = new Thread(() -> {

                try (BufferedReader in = new BufferedReader(
                        new InputStreamReader(
                                encoder.getInputStream(),
                                StandardCharsets.UTF_8))) {

                    String line;

                    while ((line = in.readLine()) != null) {

                        if (line.startsWith("out_time_us=")) {

                            try {
                                double elapsed =
                                        Double.parseDouble(
                                            line.substring(12))
                                        / 1000000.0;

                                long value = 500L + Math.round(
                                        499 * elapsed
                                        / movieDuration);

                                progress.setTaskProgress(
                                        Math.min(999, value));

                                progress.setProgressMessage(
                                        String.format(Locale.ROOT,
                                            "Encoding: %.1f%%",
                                            Math.min(100,
                                                100 * elapsed
                                                / movieDuration)));

                            } catch (NumberFormatException ex) {
                                // Ignore unavailable timestamps.
                            }

                        } else if (!line.contains("=")) {

                            if (errors.length() < 16384) {
                                errors.append(line).append('\n');
                            }
                        }
                    }

                } catch (IOException ex) {
                    // Expected if encoding is cancelled.
                }

            }, "pngwalk-ffmpeg-output");

            reader.setDaemon(true);
            reader.start();

            while (!process.waitFor(
                    200, TimeUnit.MILLISECONDS)) {

                if (monitor.isCancelled()) {
                    process.destroyForcibly();
                    process.waitFor();
                    return;
                }
            }

            reader.join();

            if (monitor.isCancelled()) {
                return;
            }

            if (process.exitValue() != 0) {
                throw new IOException(
                        "FFmpeg exited with status "
                        + process.exitValue()
                        + "\n" + errors);
            }

            // Only replace the destination after successful
            // encoding. Cancellation leaves existing files alone.
            Files.move(partialOutput, output.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);

            monitor.setTaskProgress(1000);
            monitor.setProgressMessage("Finished");

        } finally {

            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }

            try {
                if (partialOutput != null) {
                    Files.deleteIfExists(partialOutput);
                }
            } finally {
                //deleteTemporaryDirectory(tempDir);
                monitor.finished();
            }
        }
    }

    private static void deleteTemporaryDirectory(Path directory) {

        if (directory == null) {
            return;
        }

        try (Stream<Path> paths = Files.walk(directory)) {

            paths.sorted(Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ex) {
                            path.toFile().deleteOnExit();
                        }
                    });

        } catch (IOException ex) {
            directory.toFile().deleteOnExit();
        }
    }
}
