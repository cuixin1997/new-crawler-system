package com.crawler.executor;

import android.content.Context;
import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.os.Looper;

import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Offline visual primitives for an active task. No cloud calls and no device-wide file access. */
public final class NativeVision {
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final long MAX_FILE_BYTES = 32L * 1024 * 1024;
    private static final int MAX_IMAGE_PIXELS = 8_000_000;
    private static final int MAX_TEMPLATE_PIXELS = 1_000_000;
    // A timed-out ML Kit task may still be finishing; do not queue unbounded native OCR work.
    private static final Semaphore OCR_SLOT = new Semaphore(1);
    private static final Object SCREENSHOT_LOCK = new Object();
    private static long lastScreenshotNanos;
    private final Context context;
    private final BooleanSupplier active;
    private final Supplier<String> screenshot;

    public NativeVision(Context context, BooleanSupplier active, Supplier<String> screenshot) {
        this.context = Objects.requireNonNull(context).getApplicationContext();
        this.active = Objects.requireNonNull(active);
        this.screenshot = Objects.requireNonNull(screenshot);
    }

    /** Same pixel scale only; rejects flat/near-flat/low-contrast templates. Score is RGB similarity,
     * not a confidence probability. Null screenshotPath takes and disposes of a fresh screenshot. */
    public String findImage(String templateAbsolutePath, String screenshotPath, double threshold, String regionJson) {
        long deadline = begin();
        if (!Double.isFinite(threshold) || threshold < 0 || threshold > 1)
            throw new IllegalArgumentException("threshold 必须在 0~1 之间");
        Bitmap template = null;
        try (ImageSource source = source(screenshotPath, deadline)) {
            template = decode(templateAbsolutePath, MAX_TEMPLATE_PIXELS);
            check(deadline);
            Rect region = region(regionJson, source.bitmap.getWidth(), source.bitmap.getHeight());
            int[] screenPixels = pixels(source.bitmap);
            int[] templatePixels = pixels(template);
            check(deadline);
            TemplateMatcher.Match match = TemplateMatcher.find(screenPixels, source.bitmap.getWidth(), source.bitmap.getHeight(),
                    templatePixels, template.getWidth(), template.getHeight(), region.left, region.top, region.right, region.bottom,
                    threshold, active, deadline, TemplateMatcher.DEFAULT_COMPARISON_BUDGET);
            if (match == null) return "null";
            return new JSONObject().put("x", match.left + match.width / 2).put("y", match.top + match.height / 2)
                    .put("bounds", bounds(new Rect(match.left, match.top, match.left + match.width, match.top + match.height), 0, 0))
                    .put("score", match.score).put("width", source.bitmap.getWidth()).put("height", source.bitmap.getHeight())
                    .put("method", "rgb-mae").put("scale", 1).toString();
        } catch (JSONException error) {
            throw new IllegalStateException("识图结果无法序列化", error);
        } finally {
            if (template != null) template.recycle();
        }
    }

    /** Bundled ML Kit Chinese+Latin OCR. Width/height and all bounds refer to the full input image. */
    public String ocr(String screenshotPath, String regionJson) {
        long deadline = begin();
        Bitmap input = null;
        TextRecognizer recognizer = null;
        boolean permit = false, submitted = false;
        try (ImageSource source = source(screenshotPath, deadline)) {
            Rect region = region(regionJson, source.bitmap.getWidth(), source.bitmap.getHeight());
            int width = source.bitmap.getWidth(), height = source.bitmap.getHeight();
            while (!(permit = OCR_SLOT.tryAcquire(100, TimeUnit.MILLISECONDS))) check(deadline);
            check(deadline);
            // Always own a separate bitmap. A cancelled task must not recycle ML Kit's in-flight input.
            input = Bitmap.createBitmap(source.bitmap, region.left, region.top, region.width(), region.height());
            if (input == source.bitmap) input = source.bitmap.copy(Bitmap.Config.ARGB_8888, false);
            if (input == null) throw new IllegalStateException("无法创建 OCR 图像");
            recognizer = TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
            Task<Text> task = recognizer.process(InputImage.fromBitmap(input, 0));
            CountDownLatch completed = new CountDownLatch(1);
            Bitmap ownedInput = input;
            TextRecognizer ownedRecognizer = recognizer;
            task.addOnCompleteListener(Runnable::run, ignored -> {
                try {
                    ownedRecognizer.close();
                } finally {
                    ownedInput.recycle();
                    OCR_SLOT.release();
                    completed.countDown();
                }
            });
            submitted = true;
            while (!completed.await(100, TimeUnit.MILLISECONDS)) check(deadline);
            check(deadline);
            if (!task.isSuccessful()) throw new IllegalStateException("离线 OCR 识别失败", task.getException());
            Text result = task.getResult();
            JSONArray blocks = new JSONArray();
            for (Text.TextBlock block : result.getTextBlocks()) {
                check(deadline);
                JSONArray lines = new JSONArray();
                for (Text.Line line : block.getLines()) {
                    JSONArray elements = new JSONArray();
                    for (Text.Element element : line.getElements()) {
                        elements.put(new JSONObject().put("text", element.getText())
                                .put("bounds", bounds(element.getBoundingBox(), region.left, region.top)));
                    }
                    lines.put(new JSONObject().put("text", line.getText())
                            .put("bounds", bounds(line.getBoundingBox(), region.left, region.top)).put("elements", elements));
                }
                blocks.put(new JSONObject().put("text", block.getText())
                        .put("bounds", bounds(block.getBoundingBox(), region.left, region.top)).put("lines", lines));
            }
            return new JSONObject().put("width", width).put("height", height).put("text", result.getText())
                    .put("blocks", blocks).put("engine", "mlkit-chinese-bundled").toString();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new CancellationException("OCR 等待被中断");
        } catch (JSONException error) {
            throw new IllegalStateException("OCR 结果无法序列化", error);
        } finally {
            // If ML Kit is running, its completion listener owns cleanup, including after timeout/cancel.
            if (!submitted) {
                try { if (recognizer != null) recognizer.close(); }
                finally {
                    if (input != null) input.recycle();
                    if (permit) OCR_SLOT.release();
                }
            }
        }
    }

    private long begin() {
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        check(deadline);
        if (Looper.myLooper() == Looper.getMainLooper())
            throw new IllegalStateException("识图/OCR 必须在任务工作线程调用，不能阻塞 UI 主线程");
        return deadline;
    }

    private void check(long deadline) {
        if (!active.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new CancellationException("识图/OCR 已取消或任务已超时");
        if (System.nanoTime() - deadline >= 0)
            throw new IllegalStateException("识图/OCR 超过 15 秒，请缩小识别区域后重试");
    }

    private ImageSource source(String requestedPath, long deadline) {
        boolean automatic = requestedPath == null || requestedPath.trim().isEmpty();
        String path = automatic ? takeScreenshot(deadline) : requestedPath;
        File file = absoluteFile(path);
        try {
            check(deadline);
            return new ImageSource(file, decode(file.getAbsolutePath(), MAX_IMAGE_PIXELS), automatic);
        } catch (RuntimeException error) {
            if (automatic) removeScreenshot(file);
            throw error;
        }
    }

    private String takeScreenshot(long deadline) {
        synchronized (SCREENSHOT_LOCK) {
            for (int attempt = 0; attempt < 3; attempt++) {
                long earliest = lastScreenshotNanos + TimeUnit.MILLISECONDS.toNanos(350);
                while (System.nanoTime() - earliest < 0) {
                    check(deadline);
                    try { Thread.sleep(25); }
                    catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException("截图等待被中断");
                    }
                }
                check(deadline);
                lastScreenshotNanos = System.nanoTime();
                try { return screenshot.get(); }
                catch (RuntimeException error) {
                    String message = error.getMessage();
                    String intervalCode = "错误码 " + AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT + "）";
                    if (attempt == 2 || message == null || !message.contains(intervalCode)) throw error;
                }
            }
            throw new IllegalStateException("截图调用没有返回结果");
        }
    }

    private static File absoluteFile(String path) {
        if (path == null || path.trim().isEmpty() || !new File(path).isAbsolute())
            throw new IllegalArgumentException("图像路径必须是设备上的绝对路径");
        File file = new File(path);
        if (!file.isFile() || !file.canRead()) throw new IllegalArgumentException("图像文件不存在或不可读");
        if (file.length() <= 0 || file.length() > MAX_FILE_BYTES)
            throw new IllegalArgumentException("图像文件必须为 1 字节~32 MiB");
        return file;
    }

    private static Bitmap decode(String path, int pixelLimit) {
        File file = absoluteFile(path);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (options.outWidth <= 0 || options.outHeight <= 0 || options.outWidth > 8192 || options.outHeight > 8192
                || (long) options.outWidth * options.outHeight > pixelLimit)
            throw new IllegalArgumentException("图像无法解码或超过像素上限（截图 800 万、模板 100 万）");
        options.inJustDecodeBounds = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inScaled = false;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (bitmap == null) throw new IllegalArgumentException("图像解码失败");
        return bitmap;
    }

    private static int[] pixels(Bitmap bitmap) {
        int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
        bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
        return pixels;
    }

    private static Rect region(String json, int width, int height) {
        if (json == null || json.trim().isEmpty()) return new Rect(0, 0, width, height);
        try {
            JSONObject object = new JSONObject(json);
            Rect rect = new Rect(integer(object, "left"), integer(object, "top"), integer(object, "right"), integer(object, "bottom"));
            if (rect.left < 0 || rect.top < 0 || rect.right > width || rect.bottom > height || rect.isEmpty())
                throw new IllegalArgumentException("region 必须是完整图像坐标内的非空矩形");
            return rect;
        } catch (JSONException error) {
            throw new IllegalArgumentException("region 必须包含整数 left/top/right/bottom", error);
        }
    }

    private static int integer(JSONObject object, String key) throws JSONException {
        Object value = object.get(key);
        if (!(value instanceof Number) || !Double.isFinite(((Number) value).doubleValue())
                || ((Number) value).doubleValue() != ((Number) value).intValue())
            throw new IllegalArgumentException("region " + key + " 必须是整数");
        return ((Number) value).intValue();
    }

    private static Object bounds(Rect rect, int xOffset, int yOffset) throws JSONException {
        if (rect == null) return JSONObject.NULL;
        return new JSONObject().put("left", rect.left + xOffset).put("top", rect.top + yOffset)
                .put("right", rect.right + xOffset).put("bottom", rect.bottom + yOffset);
    }

    private void removeScreenshot(File file) {
        try {
            // The injected supplier must create a fresh screenshot in app-private storage.
            String parent = context.getFilesDir().getCanonicalPath() + File.separator;
            if (file.getCanonicalPath().startsWith(parent)) file.delete();
        } catch (IOException ignored) { /* Cleanup does not replace the original command result. */ }
    }

    private final class ImageSource implements AutoCloseable {
        final File file;
        final Bitmap bitmap;
        final boolean automatic;
        ImageSource(File file, Bitmap bitmap, boolean automatic) { this.file = file; this.bitmap = bitmap; this.automatic = automatic; }
        @Override public void close() {
            bitmap.recycle();
            if (automatic) removeScreenshot(file);
        }
    }
}
