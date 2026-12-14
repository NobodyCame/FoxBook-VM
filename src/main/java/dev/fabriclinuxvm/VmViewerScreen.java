package dev.fabriclinuxvm;

import dev.fabriclinuxvm.vm.SpiceEmbeddedViewer;
import dev.fabriclinuxvm.vm.VmBackend;
import dev.fabriclinuxvm.vm.VmController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

/** Minimal transparent overlay for the native SPICE display window. */
final class VmViewerScreen extends Screen {
    private static final Logger LOGGER = LoggerFactory.getLogger("FoxBook VM");
    private static final int GUEST_WIDTH = 1280;
    private static final int GUEST_HEIGHT = 800;
    private static final int EDGE = 4;
    private static final int FOOTER_HEIGHT = 20;

    private final VmController controller;
    private SpiceEmbeddedViewer viewer;
    private String error;
    private volatile boolean active = true;

    VmViewerScreen(VmController controller) {
        super(Component.literal("FoxBook VM"));
        this.controller = controller;
    }

    @Override protected void init() {
        try {
            viewer = controller.openDisplayViewer();
            viewer.setHotkeyCallbacks(new SpiceEmbeddedViewer.HotkeyCallbacks() {
                @Override public void closeLaptop() {
                    if (!active) return;
                    active = false;
                    CompletableFuture.runAsync(() -> {
                        try { controller.closeLaptop(); }
                        catch (VmBackend.VmException exception) {
                            LOGGER.error("FoxBook VM close action failed: {}", exception.getMessage());
                        }
                    });
                    Minecraft.getInstance().execute(() -> Minecraft.getInstance().setScreenAndShow(null));
                }

            });
        } catch (VmBackend.VmException exception) {
            error = exception.getMessage();
        }
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        if (active && viewer != null && viewer.status().startsWith("Linux выключен")) {
            active = false;
            Minecraft minecraft = Minecraft.getInstance();
            minecraft.execute(() -> minecraft.setScreenAndShow(null));
        }
        super.extractRenderState(graphics, mouseX, mouseY, delta);

        int frame = controller.settings().frameThickness();
        int availableWidth = Math.max(1, width - EDGE * 2 - frame * 2);
        int availableHeight = Math.max(1, height - EDGE * 2 - frame * 2 - FOOTER_HEIGHT);
        double scale = Math.min((double) availableWidth / GUEST_WIDTH,
                (double) availableHeight / GUEST_HEIGHT);
        int displayWidth = Math.max(1, (int) Math.floor(GUEST_WIDTH * scale));
        int displayHeight = Math.max(1, (int) Math.floor(GUEST_HEIGHT * scale));
        int displayX = (width - displayWidth) / 2;
        int displayY = (height - FOOTER_HEIGHT - displayHeight) / 2;

        // Keep a simple adjustable black frame around the SPICE display.
        if (frame > 0) {
            graphics.fill(displayX - frame, displayY - frame,
                    displayX + displayWidth + frame, displayY + displayHeight + frame, 0xFF000000);
        }

        if (viewer != null) {
            Minecraft minecraft = Minecraft.getInstance();
            viewer.updateBounds(displayX, displayY, displayWidth, displayHeight,
                    width, height,
                    minecraft.getWindow().getWidth(), minecraft.getWindow().getHeight());
        }

        String hint = error != null ? error
                : viewer == null ? "SPICE display unavailable"
                : controller.usingSoftwareEmulation()
                    ? "ВНИМАНИЕ: WHPX выключен — используется медленный TCG. Включите Windows Hypervisor Platform для ускорения."
                : viewer.status().startsWith("SPICE connected")
                    ? "F10/Esc work when Minecraft has focus  ·  Ctrl+Alt+Q closes laptop from either window"
                    : viewer.status();
        int hintWidth = font.width(hint);
        int hintX = Math.max(2, (width - hintWidth) / 2);
        int hintY = height - 14;
        graphics.fill(hintX - 4, hintY - 2, Math.min(width, hintX + hintWidth + 4), height - 1,
                0x99000000);
        graphics.text(font, hint, hintX, hintY, 0xFFE4E8EF);
    }

    @Override public boolean isPauseScreen() {
        return false;
    }

    @Override public void onClose() {
        active = false;
        controller.closeDisplayViewer();
        Minecraft.getInstance().setScreenAndShow(null);
    }

    @Override public void removed() { active = false; }
}
