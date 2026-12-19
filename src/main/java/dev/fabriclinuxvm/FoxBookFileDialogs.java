package dev.fabriclinuxvm;

import static dev.fabriclinuxvm.FoxBookText.tr;

import dev.fabriclinuxvm.platform.HostPlatform;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDLDialog;
import org.lwjgl.sdl.SDLError;
import org.lwjgl.sdl.SDL_DialogFileCallback;
import org.lwjgl.sdl.SDL_DialogFileFilter;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Opens a picker owned by Minecraft, without a desktop portal requirement on Linux. */
final class FoxBookFileDialogs {
    private static volatile Request request;

    private FoxBookFileDialogs() {}

    static void choose(Path initial, boolean folder, Consumer<Result> result) {
        Path start = initial != null && Files.isDirectory(initial) ? initial : null;
        if (HostPlatform.current() == HostPlatform.LINUX) {
            Minecraft game = Minecraft.getInstance();
            game.setScreenAndShow(new FoxBookFilePicker(game.gui.screen(), start, folder, result));
            return;
        }
        if (request != null) {
            if (!request.completed) throw new IllegalStateException(tr("Обзор уже открыт."));
            request.close();
        }
        Request next = new Request(start, result);
        request = next;
        try {
            long window = Minecraft.getInstance().getWindow().handle();
            if (folder) SDLDialog.SDL_ShowOpenFolderDialog(NativeDialog.CALLBACK, 0, window, next.location, false);
            else SDLDialog.SDL_ShowOpenFileDialog(NativeDialog.CALLBACK, 0, window, NativeDialog.ISO, next.location, false);
        } catch (RuntimeException | LinkageError error) {
            next.completed = true;
            throw error;
        }
    }

    private static void complete(long ignored, long files, int filter) {
        Request pending = request;
        if (pending == null || pending.completed) return;
        Result result;
        try {
            if (files == 0) {
                String error = SDLError.SDL_GetError();
                result = new Result(null, error == null || error.isBlank() ? tr("Системный обзор недоступен.") : error);
            } else {
                long first = MemoryUtil.memGetAddress(files);
                result = new Result(first == 0 ? null : Path.of(MemoryUtil.memUTF8(first)).toAbsolutePath().normalize(), null);
            }
        } catch (RuntimeException error) {
            result = new Result(null, tr("Системный обзор вернул неверный путь."));
        }
        pending.completed = true;
        Result finalResult = result;
        Minecraft.getInstance().execute(() -> pending.callback.accept(finalResult));
    }

    record Result(Path path, String error) {}

    private static final class NativeDialog {
        static final SDL_DialogFileCallback CALLBACK = SDL_DialogFileCallback.create(FoxBookFileDialogs::complete);
        static final SDL_DialogFileFilter.Buffer ISO = SDL_DialogFileFilter.calloc(1)
                .name(MemoryUtil.memUTF8("Linux ISO")).pattern(MemoryUtil.memUTF8("iso"));
    }

    private static final class Request {
        final ByteBuffer location;
        final Consumer<Result> callback;
        volatile boolean completed;

        Request(Path location, Consumer<Result> callback) {
            // SDL may read the path asynchronously. Release it when the next dialog opens.
            this.location = location == null ? null : MemoryUtil.memUTF8(location.toString());
            this.callback = callback;
        }

        void close() { MemoryUtil.memFree(location); }
    }
}
