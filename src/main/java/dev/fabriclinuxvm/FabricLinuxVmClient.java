package dev.fabriclinuxvm;

import com.mojang.blaze3d.platform.InputConstants;
import dev.fabriclinuxvm.vm.VmController;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/** Client entry point and item/key bindings for FoxBook VM. */
public final class FabricLinuxVmClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("FoxBook VM");
    private final VmController vm = new VmController();
    private KeyMapping openControls;
    private boolean wasDown;

    @Override
    public void onInitializeClient() {
        openControls = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.fabric_linux_vm.controls", InputConstants.Type.KEYBOARD,
                        InputConstants.KEY_F10, KeyMapping.Category.MISC));

        UseItemCallback.EVENT.register(this::onUseItem);
        UseBlockCallback.EVENT.register(this::onUseBlock);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> vm.shutdownForClientExit());

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            FoxBookText.language(client.getLanguageManager().getSelected());
            boolean down = openControls.isDown();
            if (down && !wasDown && !(client.gui.screen() instanceof VmViewerScreen)) openControls(client);
            wasDown = down;
        });
        LOGGER.info("FoxBook VM loaded. F10 opens VM controls; right-click a named iron-ingot laptop to open Linux.");
    }

    private InteractionResult onUseItem(Player player, Level level, InteractionHand hand) {
        return handleNotebookUse(player, level, hand);
    }

    private InteractionResult onUseBlock(Player player, Level level, InteractionHand hand,
                                         net.minecraft.world.phys.BlockHitResult hit) {
        return handleNotebookUse(player, level, hand);
    }

    private InteractionResult handleNotebookUse(Player player, Level level, InteractionHand hand) {
        Minecraft client = Minecraft.getInstance();
        if (!level.isClientSide() || hand != InteractionHand.MAIN_HAND || player != client.player) {
            return InteractionResult.PASS;
        }
        ItemStack stack = player.getItemInHand(hand);
        if (stack.getItem() != Items.IRON_INGOT || !stack.has(DataComponents.CUSTOM_NAME)) {
            return InteractionResult.PASS;
        }
        Component customName = stack.get(DataComponents.CUSTOM_NAME);
        if (customName == null || !isLaptopName(customName.getString())) return InteractionResult.PASS;

        boolean settingsShortcut = player.isShiftKeyDown();
        client.execute(() -> {
            if (settingsShortcut) openControls(client);
            else openNotebook(client);
        });
        return InteractionResult.SUCCESS;
    }

    private static boolean isLaptopName(String name) {
        String normalized = name.trim().toLowerCase(Locale.ROOT);
        return normalized.equals("laptop") || normalized.equals("ноутбук");
    }

    private void openControls(Minecraft client) {
        try {
            vm.configure(client.gameDirectory.toPath());
            // The laptop screen handles its own keyboard capture and controls.
            client.setScreenAndShow(VmSetupScreen.entry(vm));
        } catch (Throwable error) {
            LOGGER.error("Could not open FoxBook VM controls", error);
        }
    }

    private void openNotebook(Minecraft client) {
        try {
            vm.configure(client.gameDirectory.toPath());
            if (vm.settings().uiMode() == null || !vm.settings().autoStartFromNotebook() || (!vm.isVmRunning() && !vm.diskExists())) {
                client.setScreenAndShow(VmSetupScreen.entry(vm));
                return;
            }
            client.setScreenAndShow(new VmLaunchScreen(vm));
        } catch (Throwable error) {
            LOGGER.error("Could not open FoxBook laptop", error);
        }
    }
}
