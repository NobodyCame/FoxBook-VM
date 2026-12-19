package dev.fabriclinuxvm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import dev.fabriclinuxvm.vm.VmBackend;
import dev.fabriclinuxvm.vm.VmController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.fabriclinuxvm.FoxBookTheme.*;

/** Small progress screen so QEMU extraction/startup never blocks a game tick. */
final class VmLaunchScreen extends Screen {
    private final VmController controller;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile String status = tr("Запуск Linux…");
    private volatile String error;
    private boolean launchStarted;

    VmLaunchScreen(VmController controller) {
        super(Component.literal("FoxBook VM"));
        this.controller = controller;
    }

    @Override protected void init() {
        Action setup = addRenderableWidget(new Action(130, 20, tr("Открыть настройки"), false, () -> {
            closed.set(true);
            Minecraft.getInstance().setScreenAndShow(VmSetupScreen.entry(controller));
        }));
        setup.setPosition(width / 2 - 65, height / 2 + 29);

        if (launchStarted) return;
        launchStarted = true;

        CompletableFuture.runAsync(() -> {
            try {
                controller.startOrResumeFromNotebook();
            } catch (VmBackend.VmException exception) {
                throw new CompletionException(exception);
            }
        }).whenComplete((ignored, failure) -> Minecraft.getInstance().execute(() -> {
            if (closed.get()) return;
            if (failure == null) {
                Minecraft.getInstance().setScreenAndShow(new VmViewerScreen(controller));
            } else {
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                error = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
                status = tr("Не удалось запустить Linux");
            }
        }));
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        graphics.fillGradient(0, 0, width, height, 0xeb251b22, 0xf011101a);
        int panelWidth = Math.min(350, width - 24);
        int left = (width - panelWidth) / 2;
        int top = height / 2 - 59;
        tile(graphics, left, top, left + panelWidth, top + 117, PANEL);
        graphics.fillGradient(left + 3, top + 1, left + panelWidth - 3, top + 37, 0xff462a30, PANEL);
        fox(graphics, left + 10, top + 10, 2);
        graphics.text(font, "FoxBook VM", left + 46, top + 12, TEXT);
        graphics.text(font, fit(font, status, panelWidth - 57), left + 46, top + 25, error == null ? MUTED : ALERT);
        if (error == null) {
            int track = panelWidth - 24;
            int start = (int) ((System.nanoTime() / 12_000_000L) % Math.max(1, track - 40));
            int y = top + 57;
            graphics.fill(left + 12, y, left + 12 + track, y + 3, BORDER);
            graphics.fill(left + 12 + start, y, left + 12 + start + Math.min(track, 40), y + 3, ACCENT);
            graphics.centeredText(font, tr("Esc — вернуться в игру"), width / 2, top + 72, MUTED);
        } else {
            graphics.enableScissor(left + 11, top + 41, left + panelWidth - 11, top + 84);
            graphics.textWithWordWrap(font, Component.literal(error), left + 12, top + 44, panelWidth - 24, ALERT);
            graphics.disableScissor();
        }
        super.extractRenderState(graphics, mouseX, mouseY, delta);
    }

    @Override public void extractBackground(GuiGraphicsExtractor graphics, int x, int y, float delta) {}

    @Override public boolean isPauseScreen() { return false; }

    @Override public void removed() { closed.set(true); }

    @Override public void onClose() {
        closed.set(true);
        Minecraft.getInstance().setScreenAndShow(null);
    }
}
