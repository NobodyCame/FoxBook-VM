# FoxBook VM

Client-side Fabric mod for Minecraft 26.3 on Windows and Linux x86-64. The same **FoxBook VM** JAR launches a persistent Linux virtual machine and draws its SPICE display as a texture in Minecraft.

## First use

1. Install Minecraft 26.3, Java 25, Fabric Loader 0.19.3 or newer, and Fabric API 0.169.0+26.3 or newer for Minecraft 26.3. Windows includes QEMU and SPICE. On Linux, see [Host packages](#linux-host-packages).
2. Put the mod JAR in the instance's `mods` folder and start Minecraft.
3. Open FoxBook with **F10**. Choose the recommended graphical dashboard or the terminal. Download the ready Linux image, select an existing disk, or load a Linux installer ISO under **Диски**. When no disk is available, the installer can create a sparse QCOW2 disk.
4. To open Linux, use the dashboard or right-click an iron ingot renamed **Ноутбук** or **Laptop**.

FoxBook periodically scans the configured disk folder for `.qcow2` images while the dashboard is open. The disk selected in **Диски** is used on the next boot. New empty disks use `linux.qcow2` and numbered names when needed. The default disk folder, preferences and backup folder live in `<Minecraft instance>/fabric-linux-vm/`.

The **Система** tab provides three presets, independent RAM and CPU controls, display frame rate and scaling. **Ноутбук** controls startup and closing behavior. **Помощь** opens the data folder, backups and logs.

## Terminal mode

The FoxBook terminal opens with `fastfetch`. Use `help`, `help set`, **Tab** for suggestions, **↑/↓** for command history and `clear` or **Ctrl+L** to clear the output. These commands manage FoxBook. Use the guest desktop for Linux shell commands.

- `ls`, `mount 2` or `mount "my disk.qcow2"` select a disk to boot. `umount` clears the boot disk and `mount auto` restores automatic selection.
- `boot`, `boot iso`, `pause`, `resume`, and `shutdown` control the virtual machine.
- `folder browse`, `iso browse`, `mkdisk`, `download`, `cancel`, `backup` and `logs` manage installation, storage and diagnostics.
- `settings`, `set fps 30`, and `profile balanced` manage preferences. `gui` returns to the graphical dashboard. Its **Ноутбук** and **Помощь** tabs can reopen the terminal.

## Controls and settings

The interface defaults to English. Select Russian in Minecraft's language settings before opening FoxBook to use the Russian interface.

Use **F10 → Home → Emergency stop** or `poweroff` in the FoxBook terminal if the guest cannot shut down. Confirming this action terminates QEMU immediately. Unsaved data can be lost and the guest filesystem can need repair.

- **Right-click the named iron ingot:** start or resume Linux and open its display. The item must be in the main hand. Disable automatic startup in F10 preferences to require manual opening.
- **Shift + right-click the named iron ingot:** open FoxBook settings without starting Linux.
- **Click the Linux display:** route mouse and keyboard input to the guest. The pointer can still leave the display.
- **Ctrl+Alt+G** or **click outside the display:** return input to the Minecraft screen.
- **F10 / Escape:** when input has been released, open VM controls or return to Minecraft. While captured, Linux receives both keys.
- **Ctrl+Alt+Q:** close the laptop. Its configured action can leave QEMU running, pause it in host RAM, or request ACPI shutdown.

“Pause in RAM” freezes QEMU, preserves its assigned RAM, and resumes from the notebook item or F10. Closing Minecraft requests graceful Linux shutdown. If Linux takes longer than the configured timeout, QEMU keeps running to protect the virtual disk.

The next Minecraft session can reattach to that same QEMU process. Open the notebook to reconnect, or use F10 to shut the guest down again. FoxBook validates the running session before it sends control commands. On Windows it can also recognize older FoxBook processes launched from that instance's bundled QEMU.

FoxBook monitors the background display process and reconnects it to the running QEMU after a failure. During ACPI sleep, the display waits. Reopening the laptop or clicking **Разбудить Linux** wakes the guest if QEMU supports it. When Linux powers off or QEMU exits, the mod closes its display. The display process logs to `fabric-linux-vm/spice-viewer.log`.

RAM and CPU settings apply at the next VM start. The initial defaults are 2560 MiB and 2 virtual CPUs; with 16 GB of host RAM, leave enough memory for Minecraft and the host OS. A sparse disk file grows as Linux writes data, up to its configured maximum.

## Display, sound and limitations

The bundled SPICE bridge receives pixels in a background process and sends a complete frame through shared memory when the guest display changes. Minecraft uploads it to one GPU texture, at up to 30 updates per second by default with a configurable cap from 15 to 60. A static desktop generates no repeat uploads. FoxBook displays one guest screen up to 3840×2160 and fits it into the available area.

QEMU starts with QXL graphics and a local SPICE connection. Windows tries WHPX and sends guest audio to DirectSound. Linux tries KVM and uses a QEMU backend for an available PulseAudio, PipeWire or ALSA host device. With no available backend, the guest starts without sound. Both hosts fall back to software TCG when hardware acceleration fails.

There is no RTX GPU passthrough. Linux uses a virtual graphics adapter, so desktop composition works but demanding 3D acceleration and games are not the target. Minecraft closing can wait for the guest shutdown timeout; if Linux ignores ACPI, inspect `qemu.log` and shut it down from inside the guest.

The bundled runtime contains Windows x64 QEMU, `qemu-img`, its SPICE libraries, and the shared UEFI firmware and bridge. The mod extracts the required files under the Minecraft instance directory at first use. QMP and SPICE ports listen on loopback only.

### Enable WHPX acceleration on Windows

FoxBook tries WHPX first. If QEMU cannot start with it, the mod falls back to software TCG and shows a warning; TCG is much slower. To enable acceleration, open **Turn Windows features on or off** (`optionalfeatures.exe`), enable **Windows Hypervisor Platform**, apply the change and restart Windows. Hardware virtualization (AMD-V/SVM or Intel VT-x) must also be enabled in UEFI/BIOS. On Windows Home, this Windows feature can be enabled without installing the Hyper-V Manager. If WHPX still fails, inspect `fabric-linux-vm/qemu.log` in the Minecraft instance directory.

For QEMU file arguments, FoxBook uses the Windows 8.3 short path when available. This avoids Unicode/space path handling problems in some packaged QEMU builds; if short names are disabled on the drive, the regular absolute path is used.

### Linux host packages

FoxBook uses the host's `qemu-system-x86_64`, `qemu-img` and SpiceClientGLib. An existing installation with QXL and SPICE support needs no additional download. Use a native desktop launcher with access to the host programs, libraries and `/dev/kvm`. A sandboxed launcher such as Flatpak may hide these resources.

Run the matching command on the host if the packages are missing. The **Помощь** tab can copy a command to your clipboard. The FoxBook terminal's `deps` command lists all three.

**Debian 13 or Ubuntu 24.04/26.04**

```sh
sudo apt update
sudo apt install qemu-system-x86 qemu-utils qemu-system-modules-spice qemu-system-gui libspice-client-glib-2.0-8
```

**Arch Linux**

```sh
sudo pacman -S --needed qemu-system-x86 qemu-img qemu-hw-display-qxl qemu-ui-spice-core qemu-audio-pa spice-gtk
```

**Fedora**

```sh
sudo dnf install qemu-system-x86 qemu-img qemu-device-display-qxl qemu-ui-spice-core qemu-audio-pa spice-glib
```

If F10 reports TCG on Linux, inspect `fabric-linux-vm/qemu.log` and check whether your login has read and write access to `/dev/kvm`. On systems where that device belongs to the `kvm` group, add the normal desktop account with `sudo usermod -aG kvm "$USER"` and sign out and back in. Enable AMD‑V/SVM or VT‑x in firmware if the device is absent.

If QEMU stays open but a guest stalls with hardware acceleration, choose **TCG** under **Система → Ускорение** or run `set accel tcg` in the FoxBook terminal. This setting takes effect on the next VM start.

**Browse** in the **Диски** tab, `iso browse` and `folder browse` open an in-game picker on Linux. Use the directory list, Home, Up, or the path box. You can paste an absolute path or a path starting with `~/`. Opening logs and directories in a desktop app uses `xdg-open`.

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
