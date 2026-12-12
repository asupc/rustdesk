package com.uurustdesk;

import android.graphics.Bitmap;
import android.view.Choreographer;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.function.Consumer;

/** 在解码线程与界面之间交付最新画面，位图在各阶段独占使用。 */
final class RemoteFrames {
    private static final int BUFFER_COUNT = 3;

    final class Frame {
        private Bitmap bitmap;

        Bitmap bitmap() {
            return bitmap;
        }

        void release() {
            synchronized (lock) {
                releaseLocked(this);
            }
        }

        private boolean copyPixels(int width, int height, ByteBuffer pixels) {
            if (bitmap != null && (width != bitmap.getWidth() || height != bitmap.getHeight())) {
                bitmap.recycle();
                bitmap = null;
            }
            if (bitmap == null) bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            if (bitmap.getRowBytes() != width * 4) return false;
            bitmap.copyPixelsFromBuffer(pixels);
            return true;
        }
    }

    private final Object lock = new Object();
    private final ArrayDeque<Frame> available = new ArrayDeque<>(BUFFER_COUNT);
    private final Choreographer choreographer = Choreographer.getInstance();
    private final Choreographer.FrameCallback frameCallback = this::present;
    private final Consumer<Frame> listener;
    private Frame pending;
    private int pendingDisplay;
    private int selectedDisplay = -1;
    private int displayGeneration;
    private boolean copying;
    private boolean scheduled;
    private boolean closed;

    /** 在主线程创建，屏幕刷新回调也在该线程上执行。 */
    RemoteFrames(Consumer<Frame> listener) {
        this.listener = listener;
        for (int i = 0; i < BUFFER_COUNT; i++) available.addLast(new Frame());
    }

    void submit(int display, int width, int height, ByteBuffer pixels) {
        if (width <= 0 || height <= 0 || (long) width * height * 4 != pixels.remaining()) return;
        Frame buffer;
        int generation;
        synchronized (lock) {
            if (closed || copying || !acceptsDisplay(display)) return;
            buffer = available.pollFirst();
            if (buffer == null) {
                // 画面仍占用其他缓冲时，可以覆盖尚未交付的旧帧。
                buffer = pending;
                if (buffer == null) return;
                pending = null;
            }
            copying = true;
            generation = displayGeneration;
        }

        boolean copied = false;
        try {
            // JNI 的像素指针只在回调返回前有效，复制期间主线程仍可取走待显示帧。
            copied = buffer.copyPixels(width, height, pixels);
        } catch (RuntimeException | OutOfMemoryError ignored) {
            // 分配或复制失败时继续等待后续帧。
        } finally {
            synchronized (lock) {
                copying = false;
                if (copied && !closed && generation == displayGeneration && acceptsDisplay(display)) {
                    if (pending != null) releaseLocked(pending);
                    pending = buffer;
                    pendingDisplay = display;
                    if (!scheduled) {
                        scheduled = true;
                        choreographer.postFrameCallback(frameCallback);
                    }
                } else {
                    releaseLocked(buffer);
                }
            }
        }
    }

    void selectDisplay(int display, boolean discardPending) {
        synchronized (lock) {
            if (selectedDisplay == display && !discardPending) return;
            // 初次确定显示器时，可保留来自该显示器的首帧。
            if (selectedDisplay >= 0 || discardPending) displayGeneration++;
            selectedDisplay = display;
            if (pending != null && (discardPending || !acceptsDisplay(pendingDisplay))) {
                releaseLocked(pending);
                pending = null;
            }
        }
    }

    void close() {
        synchronized (lock) {
            closed = true;
            if (scheduled) choreographer.removeFrameCallback(frameCallback);
            scheduled = false;
            pending = null;
            available.clear();
        }
    }

    private boolean acceptsDisplay(int display) {
        return selectedDisplay < 0 || selectedDisplay == display;
    }

    private void releaseLocked(Frame frame) {
        if (closed) frame.bitmap = null;
        else available.addFirst(frame);
    }

    private void present(long frameTimeNanos) {
        Frame latest;
        synchronized (lock) {
            scheduled = false;
            latest = pending;
            pending = null;
        }
        if (latest != null) listener.accept(latest);
    }
}
