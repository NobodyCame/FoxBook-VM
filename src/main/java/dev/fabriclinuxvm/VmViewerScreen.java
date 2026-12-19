package dev.fabriclinuxvm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.fabriclinuxvm.vm.SpiceTextureViewer;
import dev.fabriclinuxvm.vm.VmBackend;
import dev.fabriclinuxvm.vm.VmController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

/** Renders the guest as a Minecraft GUI texture and forwards captured input to SPICE. */
final class VmViewerScreen extends Screen {
    private static final Logger LOGGER = LoggerFactory.getLogger("FoxBook VM");
    private static final int EDGE = 4;
    private static final int FOOTER_HEIGHT = 20;

    private final VmController controller;
    private SpiceTextureViewer viewer;
    private GpuTexture texture;
    private GpuTextureView textureView;
    private int guestWidth = 1280, guestHeight = 800;
    private Viewport viewport = new Viewport(0, 0, 1, 1);
    private String error;
    private String wakeError;
    private boolean waking;
    private FoxBookTheme.Action wakeButton;
    private boolean captured;
    private int mouseButtons;
    private double scrollRemainder;

    VmViewerScreen(VmController controller) {
        super(Component.literal("FoxBook VM"));
        this.controller = controller;
    }

    @Override protected void init() {
        wakeButton = addRenderableWidget(new FoxBookTheme.Action(120, 22, tr("Разбудить Linux"), true, this::wakeGuest));
        wakeButton.setPosition(width / 2 - 60, height / 2 + 2);
        wakeButton.visible = false;
        if (viewer != null) return;
        try {
            viewer = controller.openDisplayViewer();
        } catch (VmBackend.VmException exception) {
            error = exception.getMessage();
        }
    }

    @Override public void tick() {
        if (viewer != null && viewer.guestStopped()) {
            onClose();
        } else if (captured && (!Minecraft.getInstance().isWindowActive() || !viewer.inputReady())) {
            releaseCapture();
        }
        wakeButton.visible = viewer != null && viewer.guestSuspended();
        wakeButton.active = wakeButton.visible && !waking;
        wakeButton.label(waking ? tr("Пробуждаю…") : tr("Разбудить Linux"));
        if (!wakeButton.visible) wakeError = null;
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        if (viewer != null && error == null) {
            try {
                viewer.consumeFrame(this::upload);
            } catch (RuntimeException failure) {
                error = tr("Не удалось отрисовать экран ВМ. См. журнал Minecraft");
                LOGGER.error("Could not upload the Linux display texture", failure);
                releaseCapture();
                viewer.close();
                closeTexture();
            }
        }

        int frame = controller.settings().frameThickness();
        int availableWidth = Math.max(1, width - 2 * (EDGE + frame));
        int availableHeight = Math.max(1, height - 2 * (EDGE + frame) - FOOTER_HEIGHT);
        double scale = Math.min((double) availableWidth / guestWidth, (double) availableHeight / guestHeight);
        int displayWidth = Math.max(1, (int) Math.floor(guestWidth * scale));
        int displayHeight = Math.max(1, (int) Math.floor(guestHeight * scale));
        viewport = new Viewport((width - displayWidth) / 2, (height - FOOTER_HEIGHT - displayHeight) / 2,
                displayWidth, displayHeight);

        int left = viewport.x(), top = viewport.y();
        int right = left + viewport.width(), bottom = top + viewport.height();
        graphics.fill(left - frame, top - frame, right + frame, bottom + frame, 0xff000000);
        boolean suspended = viewer != null && viewer.guestSuspended();
        if (textureView != null && viewer != null && viewer.hasCurrentFrame()) {
            FilterMode filter = controller.settings().smoothDisplay() ? FilterMode.LINEAR : FilterMode.NEAREST;
            graphics.blit(textureView, RenderSystem.getSamplerCache().getClampToEdge(filter),
                    left, top, right, bottom, 0, 1, 0, 1);
        }
        if (suspended) {
            graphics.centeredText(font, tr("Linux спит"), width / 2, height / 2 - 17, FoxBookTheme.TEXT);
        }
        String hint = error != null ? error : texture == null && viewer != null ? viewer.status()
                : captured ? tr("Ctrl+Alt+G — отпустить ввод  ·  Ctrl+Alt+Q — закрыть ноутбук")
                : tr("Клик — ввод в Linux  ·  F10 — настройки  ·  Esc — назад");
        if (texture != null && viewer != null && !viewer.inputReady()) hint = viewer.status();
        if (suspended && wakeError != null) hint = wakeError;
        if (controller.usingSoftwareEmulation()) hint += tr("  ·  TCG (программная эмуляция)");
        hint = font.plainSubstrByWidth(hint, Math.max(1, width - 12));
        int hintWidth = font.width(hint);
        int hintX = (width - hintWidth) / 2;
        int hintY = height - 14;
        graphics.fill(hintX - 4, hintY - 2, hintX + hintWidth + 4, height - 1, 0x99000000);
        graphics.text(font, hint, hintX, hintY, 0xffe4e8ef);
        super.extractRenderState(graphics, mouseX, mouseY, delta);
    }

    private void wakeGuest() {
        SpiceTextureViewer displayed = viewer;
        if (displayed == null || !displayed.guestSuspended() || waking) return;
        waking = true;
        wakeError = null;
        CompletableFuture.runAsync(() -> {
            try { controller.wakeDisplayedGuest(displayed); }
            catch (VmBackend.VmException error) { throw new java.util.concurrent.CompletionException(error); }
        }).whenComplete((ignored, failure) -> Minecraft.getInstance().execute(() -> {
            if (viewer != displayed) return;
            waking = false;
            if (failure != null) wakeError = failure.getCause() == null ? failure.getMessage() : failure.getCause().getMessage();
        }));
    }

    private void upload(SpiceTextureViewer.Frame frame) {
        if (texture == null || frame.width() != guestWidth || frame.height() != guestHeight) {
            closeTexture();
            guestWidth = frame.width();
            guestHeight = frame.height();
            var device = RenderSystem.getDevice();
            texture = device.createTexture("FoxBook display", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                    GpuFormat.RGBA8_UNORM, guestWidth, guestHeight, 1, 1);
            textureView = device.createTextureView(texture);
        }
        var region = frame.region();
        RenderSystem.getDevice().createCommandEncoder().writeToTexture(texture, frame.rgba(),
                0, 0, region.x(), region.y(), region.width(), region.height());
    }

    @Override public boolean keyPressed(KeyEvent event) {
        if (event.hasControlDown() && event.hasAltDown()) {
            if (event.key() == InputConstants.KEY_Q) {
                closeLaptop();
                return true;
            }
            if (event.key() == InputConstants.KEY_G) {
                releaseCapture();
                return true;
            }
        }
        if (captured) {
            int scanCode = SpiceKeymap.xtCode(event.key());
            if (scanCode != 0) viewer.key(scanCode, true);
            return true;
        }
        if (event.key() == InputConstants.KEY_F10) {
            Minecraft.getInstance().setScreenAndShow(VmSetupScreen.entry(controller));
            return true;
        }
        return super.keyPressed(event);
    }

    @Override public boolean keyReleased(KeyEvent event) {
        if (!captured) return super.keyReleased(event);
        int scanCode = SpiceKeymap.xtCode(event.key());
        if (scanCode != 0) viewer.key(scanCode, false);
        return true;
    }

    @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (viewer != null && viewer.guestSuspended()) return super.mouseClicked(event, doubleClick);
        if (!viewport.contains(event.x(), event.y())) {
            releaseCapture();
            return true;
        }
        if (viewer == null || texture == null || !viewer.inputReady() || !supportedButton(event.button()))
            return true;
        captured = true;
        mouseButtons |= 1 << event.button();
        viewer.button(event.button(), true, guestX(event.x()), guestY(event.y()));
        return true;
    }

    @Override public boolean mouseReleased(MouseButtonEvent event) {
        if (viewer != null && viewer.guestSuspended()) return super.mouseReleased(event);
        if (supportedButton(event.button()) && (mouseButtons & (1 << event.button())) != 0) {
            mouseButtons &= ~(1 << event.button());
            viewer.button(event.button(), false, guestX(event.x()), guestY(event.y()));
        }
        return true;
    }

    @Override public void mouseMoved(double x, double y) {
        if (captured && (viewport.contains(x, y) || mouseButtons != 0)) viewer.move(guestX(x), guestY(y));
    }

    @Override public boolean mouseDragged(MouseButtonEvent event, double deltaX, double deltaY) {
        mouseMoved(event.x(), event.y());
        return captured;
    }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (!captured || !viewport.contains(x, y)) return false;
        scrollRemainder = Math.clamp(scrollRemainder + vertical, -16, 16);
        int steps = (int) scrollRemainder;
        scrollRemainder -= steps;
        if (steps != 0) viewer.wheel(steps > 0 ? 4 : 5, Math.abs(steps), guestX(x), guestY(y));
        return true;
    }

    private static boolean supportedButton(int button) {
        return button >= InputConstants.MOUSE_BUTTON_LEFT && button <= InputConstants.MOUSE_BUTTON_RIGHT;
    }

    private int guestX(double x) {
        return Math.clamp((int) ((x - viewport.x()) * guestWidth / viewport.width()), 0, guestWidth - 1);
    }

    private int guestY(double y) {
        return Math.clamp((int) ((y - viewport.y()) * guestHeight / viewport.height()), 0, guestHeight - 1);
    }

    private void releaseCapture() {
        if (captured) viewer.releaseInput();
        captured = false;
        mouseButtons = 0;
        scrollRemainder = 0;
    }

    private void closeLaptop() {
        onClose();
        CompletableFuture.runAsync(() -> {
            try {
                controller.applyLaptopCloseAction();
            } catch (VmBackend.VmException error) {
                LOGGER.error("FoxBook VM close action failed", error);
            }
        });
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void onClose() { Minecraft.getInstance().setScreenAndShow(null); }

    @Override public void removed() {
        releaseCapture();
        controller.closeDisplayViewer();
        viewer = null;
        closeTexture();
    }

    private void closeTexture() {
        if (textureView != null) textureView.close();
        if (texture != null) texture.close();
        textureView = null;
        texture = null;
    }

    private record Viewport(int x, int y, int width, int height) {
        boolean contains(double px, double py) {
            return px >= x && px < x + width && py >= y && py < y + height;
        }
    }
}
