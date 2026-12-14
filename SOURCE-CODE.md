# Corresponding source and notices

This source package contains the mod source and third-party notices. The SPICE client binaries in the mod JAR come from the virt-viewer 11.0 Windows x64 distribution. Its upstream source is available from the [virt-viewer project](https://gitlab.com/virt-viewer/virt-viewer); the Windows distribution is linked from [virt-manager.org/download](https://virt-manager.org/download). The client is built from open-source GTK, spice-gtk, and related libraries; their runtime licenses are carried in the upstream distribution.

The mod shades JNA 5.17.0 from Maven Central to call Windows window APIs for child-window hosting. JNA is dual-licensed under Apache-2.0 or LGPL-2.1-or-later; its source and license are available from the [JNA project](https://github.com/java-native-access/jna).

The distributable also includes Windows x64 QEMU 11.1.94, built from the upstream revision reported by `qemu-system-x86_64.exe --version`:

```text
v11.2.0-rc4-12141-g2c859dc401
```

The corresponding upstream repository and revision are available at:

```text
https://gitlab.com/qemu-project/qemu/-/tree/2c859dc401
```

The QEMU revision identifier comes from the bundled executable. It does not independently establish whether the Windows packager applied downstream patches. QEMU's `COPYING`/`COPYING.LIB` notices and EDK2 license text are carried in the mod JAR. The mod also retains the prior TigerVNC source and notice files in the source tree, but the SPICE build no longer shades or uses TigerVNC classes.

The mod source code is distributed under GPL-2.0-only. The selected laptop model and textures copied from KSEPSP are separately credited in `src/main/resources/assets/fabric-linux-vm/ASSET-CREDITS.txt`; those artwork files are not relicensed under GPL. The mod JAR contains the selected artwork and the bundled Windows QEMU/SPICE runtime required for installation.

The source ZIP intentionally omits the large prebuilt QEMU and SPICE `bin` directories; it retains Java sources, build configuration, selected laptop assets, runtime manifests, firmware files, and license notices. The ready-to-install mod JAR includes the runtime binaries.
