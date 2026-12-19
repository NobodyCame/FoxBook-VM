package dev.fabriclinuxvm.vm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import dev.fabriclinuxvm.platform.HostPlatform;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Selects the host's QEMU and installs the shared UEFI firmware. */
public final class BundledQemu {
    private static final String RESOURCE_ROOT = "/assets/fabric-linux-vm/qemu/";
    private static final String BUNDLE_VERSION = "11.1.94-win-x64-1";

    private static final String FIRMWARE_VERSION = "11.1.94-uefi-1";
    private final Path bin;
    private final Path share;
    private final Path systemEmulator;
    private final Path imageTool;

    private BundledQemu(Path root, Path systemEmulator, Path imageTool) {
        this.bin = root.resolve("bin");
        this.share = root.resolve("share");
        this.systemEmulator = systemEmulator;
        this.imageTool = imageTool;
    }

    public static BundledQemu install(Path vmDirectory) throws VmBackend.VmException {
        return switch (HostPlatform.current()) {
            case WINDOWS -> installWindows(vmDirectory);
            case LINUX -> installLinux(vmDirectory);
            case UNSUPPORTED -> throw new VmBackend.VmException(tr("FoxBook поддерживает Windows и Linux x86-64."));
        };
    }

    private static BundledQemu installWindows(Path vmDirectory) throws VmBackend.VmException {
        Path root = vmDirectory.resolve("qemu-runtime").resolve(BUNDLE_VERSION);
        BundledQemu bundle = new BundledQemu(root, root.resolve("bin/qemu-system-x86_64.exe"), root.resolve("bin/qemu-img.exe"));
        Path marker = root.resolve(".complete");
        try {
            if (Files.isRegularFile(marker) && Files.isRegularFile(bundle.systemEmulator())
                    && Files.isRegularFile(bundle.imageTool()) && Files.isRegularFile(bundle.firmwareCode())
                    && Files.isRegularFile(bundle.firmwareVarsTemplate())
                    && Files.isRegularFile(bundle.share.resolve("vgabios-qxl.bin"))
                    && Files.isRegularFile(bundle.share.resolve("keymaps").resolve("en-us"))
                    && Files.isRegularFile(bundle.bin.resolve("SDL3.dll"))) return bundle;

            Files.createDirectories(bundle.bin);
            Files.createDirectories(bundle.share);
            bundle.extractManifest("bin-files.txt", bundle.bin);
            bundle.extractManifest("share-files.txt", bundle.share);
            Files.writeString(marker, BUNDLE_VERSION, StandardCharsets.UTF_8);
            return bundle;
        } catch (IOException e) {
            throw new VmBackend.VmException("Could not unpack the bundled QEMU runtime: " + e.getMessage(), e);
        }
    }

    private static BundledQemu installLinux(Path vmDirectory) throws VmBackend.VmException {
        Path emulator = findExecutable("qemu-system-x86_64");
        Path imageTool = findExecutable("qemu-img");
        Path root = vmDirectory.resolve("qemu-runtime").resolve(FIRMWARE_VERSION);
        BundledQemu runtime = new BundledQemu(root, emulator, imageTool);
        try {
            Files.createDirectories(runtime.share);
            for (Path firmware : new Path[]{runtime.firmwareCode(), runtime.firmwareVarsTemplate()}) {
                if (!Files.isRegularFile(firmware)) {
                    Path temporary = Files.createTempFile(runtime.share, "firmware-", ".part");
                    try {
                        runtime.extractFile("share/" + firmware.getFileName(), temporary);
                        Files.move(temporary, firmware, StandardCopyOption.ATOMIC_MOVE);
                    } finally {
                        Files.deleteIfExists(temporary);
                    }
                }
            }
            return runtime;
        } catch (IOException e) {
            throw new VmBackend.VmException(tr("Не удалось распаковать UEFI: ") + e.getMessage(), e);
        }
    }

    private static Path findExecutable(String name) throws VmBackend.VmException {
        String paths = System.getenv().getOrDefault("PATH", "") + ":/usr/local/bin:/usr/bin";
        for (String entry : paths.split(":")) {
            Path directory = Path.of(entry);
            if (!directory.isAbsolute()) continue;
            Path candidate = directory.resolve(name);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate;
        }
        throw new VmBackend.VmException(tr("Не найден ") + name
                + tr(". Установи QEMU x86-64 с SPICE/QXL и qemu-img. См. инструкцию FoxBook для Linux."));
    }

    private void extractManifest(String manifest, Path destination) throws IOException {
        String resource = RESOURCE_ROOT + manifest;
        try (InputStream input = BundledQemu.class.getResourceAsStream(resource)) {
            if (input == null) throw new IOException("Missing bundled file list: " + manifest);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String name;
                while ((name = reader.readLine()) != null) {
                    if (name.isBlank()) continue;
                    Path fileName = Path.of(name);
                    Path target = destination.resolve(fileName).normalize();
                    if (fileName.isAbsolute() || target.isAbsolute() != destination.isAbsolute()
                            || !target.startsWith(destination.normalize()) || fileName.toString().contains(".."))
                        throw new IOException("Invalid bundled filename: " + name);
                    Files.createDirectories(target.getParent());
                    String fileResource = (destination.equals(bin) ? "bin/" : "share/")
                            + name.replace('\\', '/');
                    extractFile(fileResource, target);
                }
            }
        }
    }

    private void extractFile(String resource, Path target) throws IOException {
        try (InputStream file = BundledQemu.class.getResourceAsStream(RESOURCE_ROOT + resource)) {
            if (file == null) throw new IOException("Missing bundled QEMU file: " + resource);
            Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public Path systemEmulator() { return systemEmulator; }
    public Path imageTool() { return imageTool; }
    public Path firmwareCode() { return share.resolve("edk2-x86_64-code.fd"); }
    public Path firmwareVarsTemplate() { return share.resolve("edk2-i386-vars.fd"); }
}
