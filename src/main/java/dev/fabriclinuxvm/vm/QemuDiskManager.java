package dev.fabriclinuxvm.vm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Creates a sparse qcow2 disk via the host QEMU image utility. */
public final class QemuDiskManager {
    private final Path qemuImg;

    public QemuDiskManager(Path qemuImg) {
        this.qemuImg = qemuImg;
    }

    public void create(Path disk, String capacity) throws VmBackend.VmException {
        if (Files.exists(disk)) throw new VmBackend.VmException("Refusing to overwrite existing disk: " + disk);
        if (!Files.isRegularFile(qemuImg)) throw new VmBackend.VmException("qemu-img not found: " + qemuImg);
        Path staging = null;
        try {
            Path parent = disk.toAbsolutePath().getParent();
            if (parent == null) throw new VmBackend.VmException("Disk path has no parent directory");
            Files.createDirectories(parent);
            staging = Files.createTempFile(parent, "foxbook-disk-", ".part");
            Process process = new ProcessBuilder(List.of(qemuImg.toAbsolutePath().toString(), "create",
                    "-f", "qcow2", "-o", "preallocation=off,lazy_refcounts=on",
                    staging.getFileName().toString(), capacity))
                    .directory(parent.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(parent.resolve("qemu-img.log").toFile()))
                    .start();
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new VmBackend.VmException("qemu-img create timed out");
            }
            if (process.exitValue() != 0) throw new VmBackend.VmException(
                    "qemu-img create failed with exit code " + process.exitValue());
            Files.move(staging, disk.toAbsolutePath());
        } catch (IOException e) {
            throw new VmBackend.VmException("Could not run qemu-img: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VmBackend.VmException("Interrupted while creating qcow2 disk", e);
        } finally {
            if (staging != null) {
                try { Files.deleteIfExists(staging); } catch (IOException ignored) { }
            }
        }
    }
}
