# FoxBook VM

Client-side Fabric mod for Minecraft 26.3 on Windows x64. It launches a persistent Linux virtual machine in bundled QEMU and displays it over Minecraft through the bundled SPICE client. The mod is named **FoxBook VM**; the old mod id and data folder are retained so existing VM disks remain in place.

## First use

1. Install Fabric Loader for Minecraft 26.3 and Fabric API. No separate QEMU or SPICE installation is required. You still need a Linux installer ISO; it is not redistributed with the mod.
2. Put the mod JAR in the instance's `mods` folder and start Minecraft.
3. Press **F10**, choose a Linux ISO, set the virtual disk size, RAM and CPU count, then select **Запустить установщик**. If no disk exists, the mod creates a sparse qcow2 disk automatically before booting the installer.
4. Install Arch Linux to the virtual disk. On later starts, right-click an iron ingot renamed **Ноутбук** or **Laptop**. The first start opens the VM display automatically. F10 opens the control panel.

The VM disk and settings live in `<Minecraft instance>/fabric-linux-vm/`; the persistent disk is `arch-linux.qcow2`. The mod never recreates an existing disk during installer startup. Keep backups before changing files in that folder.

## Controls and settings

- **Right-click the named iron ingot:** start or resume Linux and open its display. The item must be in the main hand. Disable automatic startup in F10 preferences to require manual opening.
- **F10 (Minecraft focused):** open VM controls. If the SPICE display is open, F10 closes it and opens the controls.
- **Escape (Minecraft focused):** close the SPICE display and return to Minecraft; QEMU keeps running.
- **Ctrl+Alt+Q (global):** close the laptop. The setting chooses between leaving QEMU running, pausing QEMU in host RAM, or sending Linux an ACPI shutdown request. It works while either Minecraft or the guest display has focus.
- **VM display:** always stays in a fitted, aspect-ratio-preserving window; adjust the black frame thickness in F10 preferences. Fullscreen mode was removed.

F10 and Escape are deliberately not globally intercepted, so Linux can use them normally while the SPICE display has focus. “Do nothing” closes only the laptop display and leaves Linux running. “Pause in RAM” freezes QEMU without asking Arch to enter ACPI sleep. It preserves the running session only while QEMU remains alive, uses the VM's assigned host RAM, and can be resumed from the item or F10. Closing Minecraft always requests a graceful Linux shutdown regardless of the laptop-close setting. QEMU is never forcibly killed by the mod; if Linux does not shut down before the configured timeout, QEMU is left running to protect the virtual disk.

When the SPICE display closes, FoxBook hides its native window before stopping the viewer process and asks Windows to return foreground focus to Minecraft. This is intended to prevent an invisible native window from intercepting clicks over the old display area.

FoxBook monitors the native SPICE window and its GTK error log while the display is open. If that viewer exits, becomes unresponsive, loses its window, or produces a burst of GTK widget errors, the mod restarts only `remote-viewer` and reconnects it to the existing QEMU SPICE server. It never resets QEMU or the guest disk for display recovery. Repeated recovery failures are capped to avoid a restart loop. When the laptop is opened, FoxBook also asks QEMU for its actual run state and resumes it if it was left paused in host RAM.

When Linux is shut down from inside the guest, FoxBook checks QEMU's status through QMP. Once shutdown is detected, it stops the SPICE viewer instead of reconnecting, returns focus to Minecraft, and automatically closes the VM overlay.

This recovery can repair a frozen SPICE client or a QEMU VM paused through the mod. It cannot safely recover a Linux kernel or desktop that is itself hung while QEMU still reports `running`; resetting that guest automatically could lose unsaved work.

RAM and CPU settings apply at the next VM start. The initial defaults are 2560 MiB and 2 virtual CPUs; with 16 GB of host RAM, avoid assigning so much that Minecraft and Windows run out of memory. Disk capacity is sparse: the file grows as Linux writes data, up to its configured maximum.

## Display, sound and limitations

The mod starts QEMU with WHPX acceleration, QXL graphics, a local SPICE connection and an emulated audio device routed to Windows DirectSound. The SPICE viewer scales its guest display into the Minecraft viewport; guest `spice-vdagent` can improve dynamic resolution behavior. Sound is configured with a low QEMU host buffer, but latency and stability have not been measured on every system.

There is no RTX GPU passthrough. Linux uses a virtual graphics adapter, so desktop composition works but demanding 3D acceleration and games are not the target. Minecraft closing can wait for the guest shutdown timeout; if Linux ignores ACPI, inspect `qemu.log` and shut it down from inside the guest.

The bundled runtime contains Windows x64 QEMU, `qemu-img`, the required firmware/resources and the minimal SPICE `remote-viewer` runtime. It is extracted under the Minecraft instance directory at first use. QEMU/SPICE ports listen on loopback only.

### Enable WHPX acceleration on Windows

FoxBook tries WHPX first. If QEMU cannot start with it, the mod falls back to software TCG and shows a warning; TCG is much slower. To enable acceleration, open **Turn Windows features on or off** (`optionalfeatures.exe`), enable **Windows Hypervisor Platform**, apply the change and restart Windows. Hardware virtualization (AMD-V/SVM or Intel VT-x) must also be enabled in UEFI/BIOS. On Windows Home, this Windows feature can be enabled without installing the Hyper-V Manager. If WHPX still fails, inspect `fabric-linux-vm/qemu.log` in the Minecraft instance directory.

For QEMU file arguments, FoxBook uses the Windows 8.3 short path when available. This avoids Unicode/space path handling problems in some packaged QEMU builds; if short names are disabled on the drive, the regular absolute path is used.

## Building

Gradle 9.6.0 and Java 25 are used. You can build with a local Gradle 9.6 installation. Set `FABRIC_LINUX_VM_PROJECT_CACHE_DIR` to move the Gradle project cache and `FABRIC_LINUX_VM_BUILD_DIR` to move build output to another drive.

```powershell
$env:GRADLE_USER_HOME = 'F:\GradleCache'
$env:FABRIC_LINUX_VM_PROJECT_CACHE_DIR = 'F:\GradleCache\fabric-linux-vm-project-cache'
$env:FABRIC_LINUX_VM_BUILD_DIR = 'F:\FabricLinuxVMBuild'
$env:TEMP = 'F:\FabricLinuxVMTemp'
$env:TMP = $env:TEMP
& gradle compileJava jar --no-daemon
```

The Gradle JAR task packages the mod and selected bundled runtime files. A successful build establishes compilation and packaging only; in-game startup, input, scaling, audio, guest ACPI shutdown and the new iron-ingot model still require a client-side check.

## Licenses and asset credit

Mod source code is GPL-2.0-only. QEMU, EDK2, SPICE/virt-viewer, GTK/GStreamer and JNA retain their respective upstream licenses; see `SOURCE-CODE.md` and the bundled license notices. The selected laptop model and textures originate in the KSEPSP resource pack and are credited in `assets/fabric-linux-vm/ASSET-CREDITS.txt`. They remain the original creators' artwork and are not relicensed under the mod's code license.
