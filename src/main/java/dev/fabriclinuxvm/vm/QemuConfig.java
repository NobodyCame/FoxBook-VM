package dev.fabriclinuxvm.vm;

import java.nio.file.Path;
import java.util.Objects;

/** Host-specific QEMU executable and resource locations. */
public record QemuConfig(Path executable, Path diskImage, Path installerIso,
                         Path firmwareCode,
                         Path firmwareVars, Path workingDirectory,
                         int memoryMiB, int vcpus, int displayWidth, int displayHeight,
                         boolean showWindow, boolean bootInstaller) {
    public QemuConfig {
        Objects.requireNonNull(executable, "executable");
        Objects.requireNonNull(diskImage, "diskImage");
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        if (memoryMiB < 1024 || vcpus < 1 || displayWidth < 640 || displayHeight < 480)
            throw new IllegalArgumentException("Invalid VM resource/display settings");
        if ((firmwareCode == null) != (firmwareVars == null))
            throw new IllegalArgumentException("UEFI code and vars must be configured together");
    }
}
