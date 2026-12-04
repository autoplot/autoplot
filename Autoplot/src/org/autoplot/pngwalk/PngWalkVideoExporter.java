package org.autoplot.pngwalk;

import java.awt.Component;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;
import javax.swing.JOptionPane;
import org.das2.util.monitor.ProgressMonitor;

public final class PngWalkVideoExporter {

    private static final String FFMPEG = "ffmpeg";

    private PngWalkVideoExporter() {
    }

    private static Boolean ffmpegAvailable= null;
    
    
    /**
     * Return true if FFmpeg is installed and available
     * to the current Java process.
     * @return true if it is available
     */
    public synchronized static boolean isFFmpegAvailable() {

        if ( ffmpegAvailable!=null ) {
            return ffmpegAvailable;
        }
        
        Process process = null;

        try {
            process = new ProcessBuilder(FFMPEG, "-version")
                    .redirectErrorStream(true)
                    .start();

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

    /**
     * Explain how to install FFmpeg.
     * Call this on the event dispatch thread.
     */
    public static void showInstallDialog(Component parent) {

        JOptionPane.showMessageDialog(parent,
                "<html>"
                + "<h2>FFmpeg is required</h2>"
                + "PNGWalk uses FFmpeg to create MP4 videos."
                + "<br><br>"
                + "<b>Linux (Ubuntu, Debian, Mint):</b><br>"
                + "<tt>sudo apt install ffmpeg</tt><br><br>"
                + "<b>macOS (Homebrew):</b><br>"
                + "<tt>brew install ffmpeg</tt><br><br>"
                + "<b>Windows:</b><br>"
                + "<tt>winget install Gyan.FFmpeg</tt><br><br>"
                + "See https://ffmpeg.org/download.html"
                + "<br><br>"
                + "Make sure ffmpeg is on your PATH,"
                + "<br>then restart Autoplot."
                + "</html>",
                "FFmpeg Not Available",
                JOptionPane.INFORMATION_MESSAGE);
    }

    /**
     * Convert an animated GIF to an MP4 video, preserving
     * the timing of the animated GIF.This method blocks and must not be called on the EDT.The caller owns the 
     * progress monitor lifecycle.
     *
     * @param gifFile
     * @param mp4File
     * @param monitor
     * @return true if successful, false if cancelled
     * @throws java.io.IOException
     * @throws java.lang.InterruptedException
     */
    public static boolean convertGifToMp4(
            File gifFile,
            File mp4File,
            ProgressMonitor monitor)
            throws IOException, InterruptedException {

        Path output = mp4File.getAbsoluteFile().toPath();

        Path partialOutput = null;
        Path logFile = null;
        Process process = null;

        try {
            partialOutput = Files.createTempFile(
                    output.getParent(), ".pngwalk-", ".mp4");

            logFile = Files.createTempFile(
                    "pngwalk-ffmpeg-", ".log");

            if (monitor.isCancelled()) {
                return false;
            }

            monitor.setProgressMessage(
                    "Converting animated GIF to MP4...");

            ProcessBuilder builder = new ProcessBuilder(
                    FFMPEG,
                    "-i", gifFile.getAbsolutePath(),
                    "-y",
                    "-movflags", "faststart",
                    "-pix_fmt", "yuv420p",
                    "-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2",
                    partialOutput.toString()
            );

            builder.redirectErrorStream(true);
            builder.redirectOutput(logFile.toFile());

            process = builder.start();

            while (!process.waitFor(
                    200, TimeUnit.MILLISECONDS)) {

                if (monitor.isCancelled()) {
                    process.destroyForcibly();
                    process.waitFor();
                    return false;
                }
            }

            if (monitor.isCancelled()) {
                return false;
            }

            if (process.exitValue() != 0) {

                String log = new String(
                        Files.readAllBytes(logFile),
                        StandardCharsets.UTF_8);

                throw new IOException(
                        "FFmpeg exited with status "
                        + process.exitValue()
                        + "\n" + log);
            }

            // Replace the destination only after successful
            // encoding. Preserve existing files on failure.
            Files.move(partialOutput, output,
                    StandardCopyOption.REPLACE_EXISTING);

            return true;

        } finally {

            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                process.waitFor();
            }

            deleteTemporaryFile(partialOutput);
            deleteTemporaryFile(logFile);
        }
    }

    private static void deleteTemporaryFile(Path path) {

        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ex) {
                path.toFile().deleteOnExit();
            }
        }
    }
}