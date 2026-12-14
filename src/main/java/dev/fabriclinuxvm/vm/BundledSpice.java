package dev.fabriclinuxvm.vm;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Extracts the Windows SPICE client runtime included with the mod. */
final class BundledSpice {
    private static final String RESOURCE_ROOT = "/assets/fabric-linux-vm/spice/";
    private static final String VERSION = "virt-viewer-11.0-win64-1";

    private final Path root;
    private final Path bin;

    private BundledSpice(Path root) {
        this.root = root;
        this.bin = root.resolve("bin");
    }

    static BundledSpice install(Path dataDirectory) throws IOException {
        Path root = dataDirectory.resolve("spice-runtime").resolve(VERSION);
        BundledSpice runtime = new BundledSpice(root);
        Path marker = root.resolve(".complete");
        if (Files.isRegularFile(marker) && Files.isRegularFile(runtime.executable())) return runtime;
        Files.createDirectories(runtime.bin);
        runtime.extractManifest();
        Files.writeString(marker, VERSION, StandardCharsets.UTF_8);
        return runtime;
    }

    private void extractManifest() throws IOException {
        try (InputStream input = BundledSpice.class.getResourceAsStream(RESOURCE_ROOT + "bin-files.txt")) {
            if (input == null) throw new IOException("SPICE runtime manifest is missing");
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String name;
                while ((name = reader.readLine()) != null) {
                    if (name.isBlank()) continue;
                    Path relative = Path.of(name);
                    String normalizedName = name.replace('\\', '/');
                    boolean runtimeData = normalizedName.startsWith("lib/")
                            || normalizedName.startsWith("etc/") || normalizedName.startsWith("share/");
                    Path base = runtimeData ? root : bin;
                    Path target = base.resolve(relative).normalize();
                    if (relative.isAbsolute() || !target.startsWith(base) || name.contains(".."))
                        throw new IOException("Invalid SPICE runtime filename: " + name);
                    Files.createDirectories(target.getParent());
                    String resourceName = runtimeData ? name : "bin/" + name;
                    try (InputStream file = BundledSpice.class.getResourceAsStream(RESOURCE_ROOT + resourceName)) {
                        if (file == null) throw new IOException("Missing SPICE runtime file: " + name);
                        Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    Path executable() { return bin.resolve("remote-viewer.exe"); }
    Path root() { return root; }
    Path bin() { return bin; }
}
