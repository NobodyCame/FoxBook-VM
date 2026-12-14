package dev.fabriclinuxvm;

import dev.fabriclinuxvm.vm.VmBackend;
import dev.fabriclinuxvm.vm.VmController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Small progress screen so QEMU extraction/startup never blocks a game tick. */
final class VmLaunchScreen extends Screen {
    private final VmController controller;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile String status = "Запуск Linux…";
    private volatile String error;
    private boolean launchStarted;

    VmLaunchScreen(VmController controller) {
        super(Component.literal("FoxBook VM"));
        this.controller = controller;
    }

    @Override protected void init() {
        addRenderableWidget(Button.builder(Component.literal("Открыть настройки"), button -> {
                    closed.set(true);
                    Minecraft.getInstance().setScreenAndShow(new VmSetupScreen(controller));
                })
                .bounds(width / 2 - 75, height / 2 + 34, 150, 20).build());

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
                status = "Не удалось запустить Linux";
            }
        }));
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        int panelWidth = Math.min(380, width - 24);
        int left = (width - panelWidth) / 2;
        int top = height / 2 - 50;
        graphics.fill(left - 12, top - 12, left + panelWidth + 12, top + 92, 0xE8101420);
        graphics.outline(left - 12, top - 12, panelWidth + 24, 104, 0xFF58677F);
        graphics.centeredText(font, "FoxBook VM", width / 2, top + 2, 0xFFFFFFFF);
        graphics.centeredText(font, error == null ? status : error, width / 2, top + 28,
                error == null ? 0xFFB7C7E0 : 0xFFFF9B8B);
        graphics.centeredText(font, "Esc — отменить открытие экрана", width / 2, top + 56, 0xFFABB6C7);
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void removed() { closed.set(true); }

    @Override public void onClose() {
        closed.set(true);
        Minecraft.getInstance().setScreenAndShow(null);
    }
}
