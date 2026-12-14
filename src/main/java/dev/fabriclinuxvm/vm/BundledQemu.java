package dev.fabriclinuxvm.vm;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Installs the small, self-contained Windows x64 QEMU runtime shipped in the mod. */
public final class BundledQemu {
    private static final String RESOURCE_ROOT = "/assets/fabric-linux-vm/qemu/";
    private static final String BUNDLE_VERSION = "11.1.94-win-x64-1";

    private final Path root;
    private final Path bin;
    private final Path share;

    private BundledQemu(Path root) {
        this.root = root;
        this.bin = root.resolve("bin");
        this.share = root.resolve("share");
    }

    public static BundledQemu install(Path vmDirectory) throws VmBackend.VmException {
        Path root = vmDirectory.resolve("qemu-runtime").resolve(BUNDLE_VERSION);
        BundledQemu bundle = new BundledQemu(root);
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
                    String fileResource = RESOURCE_ROOT + (destination.equals(bin) ? "bin/" : "share/")
                            + name.replace('\\', '/');
                    try (InputStream file = BundledQemu.class.getResourceAsStream(fileResource)) {
                        if (file == null) throw new IOException("Missing bundled QEMU file: " + name);
                        Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    public Path systemEmulator() { return bin.resolve("qemu-system-x86_64.exe"); }
    public Path imageTool() { return bin.resolve("qemu-img.exe"); }
    public Path firmwareCode() { return share.resolve("edk2-x86_64-code.fd"); }
    public Path firmwareVarsTemplate() { return share.resolve("edk2-i386-vars.fd"); }
    public Path dataDirectory() { return share; }
    public Path root() { return root; }
}
