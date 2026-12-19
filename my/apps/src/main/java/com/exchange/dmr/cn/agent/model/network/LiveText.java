package com.exchange.dmr.cn.agent.model.network;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.model.protocol.JsonMapping;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * Optional preview side channel. Never used to commit an answer, a tool operation or usage.
 */
public final class LiveText {
    private LiveText() {
    }

    private static final ThreadLocal<Consumer<String>> VIEW = new ThreadLocal<>();
    private static final ThreadLocal<Frames> STREAM = new ThreadLocal<>();

    public static <T> T preview(Consumer<String> view, Callable<T> work) throws Exception {
        var old = VIEW.get();
        VIEW.set(view);
        try {
            return work.call();
        } finally {
            if (old == null) VIEW.remove();
            else VIEW.set(old);
        }
    }

    public static <T> T receive(String pointer, Callable<T> work) throws Exception {
        var view = VIEW.get();
        if (view == null || pointer == null) return work.call();
        var old = STREAM.get();
        STREAM.set(new Frames(pointer, view));
        try {
            return work.call();
        } finally {
            if (old == null) STREAM.remove();
            else STREAM.set(old);
        }
    }

    static <T> T suppress(Callable<T> work) throws Exception {
        var old = STREAM.get();
        STREAM.remove();
        try {
            return work.call();
        } finally {
            if (old != null) STREAM.set(old);
        }
    }

    public static void read(InputStream in, ByteArrayOutputStream out, int n, boolean exact) throws IOException {
        byte[] buf = new byte[Math.min(8192, n)];
        while (n > 0) {
            int k = in.read(buf, 0, Math.min(buf.length, n));
            if (k < 0) {
                if (exact) throw new EOFException();
                break;
            }
            out.write(buf, 0, k);
            n -= k;
            var frames = STREAM.get();
            if (frames != null) frames.accept(buf, k);
        }
    }

    private static final class Frames {
        final String pointer;
        final Consumer<String> view;
        final ByteArrayOutputStream line = new ByteArrayOutputStream();
        final StringBuilder frame = new StringBuilder(), text = new StringBuilder();
        boolean stopped;

        Frames(String p, Consumer<String> v) {
            pointer = p;
            view = v;
        }

        void accept(byte[] bytes, int count) {
            for (int i = 0; i < count && !stopped; i++) {
                if (bytes[i] != '\n') {
                    if (bytes[i] != '\r') line.write(bytes[i]);
                    continue;
                }
                String l = line.toString(StandardCharsets.UTF_8);
                line.reset();
                if (l.startsWith("data:")) {
                    if (!frame.isEmpty()) frame.append('\n');
                    frame.append(l.substring(5).stripLeading());
                }
                if (!l.isEmpty() || frame.isEmpty()) continue;
                String raw = frame.toString();
                frame.setLength(0);
                if (raw.equals("[DONE]")) {
                    stopped = true;
                    return;
                }
                try {
                    Object value = JsonMapping.pointer(Json.parse(raw), pointer);
                    if (value instanceof String delta && !delta.isEmpty()) {
                        if (text.length() + delta.length() > 32000) {
                            stopped = true;
                            return;
                        }
                        text.append(delta);
                        view.accept(text.toString());
                    }
                } catch (
                        RuntimeException ignored) {/* usage frame, no text; final parser validates the complete stream */}
            }
        }
    }
}
