package dev.fabriclinuxvm.platform;

import static dev.fabriclinuxvm.FoxBookText.tr;

import java.util.Locale;

public enum HostPlatform {
    WINDOWS("whpx"), LINUX("kvm"), UNSUPPORTED("");

    private final String accelerator;

    HostPlatform(String accelerator) { this.accelerator = accelerator; }

    public static HostPlatform current() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (!arch.equals("amd64") && !arch.equals("x86_64")) return UNSUPPORTED;
        if (os.startsWith("windows")) return WINDOWS;
        if (os.equals("linux")) return LINUX;
        return UNSUPPORTED;
    }

    public String accelerator() { return accelerator; }

    public String accelerationHint() {
        return this == WINDOWS ? tr("Включи Windows Hypervisor Platform (WHPX) в компонентах Windows.")
                : tr("Для KVM включи виртуализацию в UEFI и проверь доступ к /dev/kvm.");
    }
}
