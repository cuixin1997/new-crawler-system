package com.crawler.executor;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

/** Host tests run the real production algorithm; no Bitmap or mocked matching result. */
public final class TemplateMatcherRegression {
    private static int checks;
    private static long deadline() { return System.nanoTime() + TimeUnit.SECONDS.toNanos(15); }
    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
    private static void throwsType(Class<? extends Throwable> expected, Runnable operation, String reason) {
        try { operation.run(); }
        catch (Throwable error) { check(expected.isInstance(error), reason + ": " + error); return; }
        throw new AssertionError("Expected " + expected.getName() + ": " + reason);
    }
    private static TemplateMatcher.Match match(int[] screen, int width, int height, int[] template,
                                                int tw, int th, double threshold) {
        return TemplateMatcher.find(screen, width, height, template, tw, th, 0, 0, width, height,
                threshold, () -> true, deadline(), TemplateMatcher.DEFAULT_COMPARISON_BUDGET);
    }
    private static void paste(int[] screen, int width, int[] template, int tw, int th, int x, int y) {
        for (int row = 0; row < th; row++) System.arraycopy(template, row * tw, screen, (y + row) * width + x, tw);
    }
    public static void main(String[] args) {
        int[] pattern = {0xff102030, 0xffe0d0c0, 0xff805010, 0xff0050f0, 0xffddeeff, 0xff8000aa};
        int[] screen = new int[20 * 17];
        Arrays.fill(screen, 0xff444444);
        paste(screen, 20, pattern, 3, 2, 7, 11);
        TemplateMatcher.Match result = match(screen, 20, 17, pattern, 3, 2, 1);
        check(result != null && result.left == 7 && result.top == 11 && result.score == 1,
                "exact match must include non-grid-aligned coordinates");
        check(match(screen, 20, 17, pattern, 3, 2, 0.999) != null, "high threshold match");
        check(TemplateMatcher.find(screen, 20, 17, pattern, 3, 2, 0, 0, 6, 7, 0.999,
                () -> true, deadline(), 100000) == null, "region excludes original match");
        result = TemplateMatcher.find(screen, 20, 17, pattern, 3, 2, 5, 10, 15, 15, 1,
                () -> true, deadline(), 100000);
        check(result != null && result.left == 7 && result.top == 11, "region keeps full-image coordinates");

        int[] tinted = pattern.clone();
        for (int i = 0; i < tinted.length; i++) tinted[i] = (tinted[i] & 0xff00ffff) | ((((tinted[i] >>> 16) & 255) + 5) << 16);
        result = match(tinted, 3, 2, pattern, 3, 2, 0.99);
        check(result != null && Math.abs(result.score - (1 - 5.0 / 765)) < 0.000001,
                "score is full alpha-weighted RGB mean absolute error");
        check(match(tinted, 3, 2, pattern, 3, 2, 1) == null, "strict threshold rejects color differences");

        int[] transparent = {0, 0, 0, 0, 0xff102030, 0xffe0d0c0, 0, 0xff805010, 0xff0050f0};
        int[] masked = new int[8 * 8];
        Arrays.fill(masked, 0xffff00ff);
        for (int i = 0; i < transparent.length; i++) if ((transparent[i] >>> 24) != 0)
            masked[(3 + i / 3) * 8 + 1 + i % 3] = transparent[i];
        result = match(masked, 8, 8, transparent, 3, 3, 1);
        check(result != null && result.left == 1 && result.top == 3, "transparent PNG pixels must ignore background color");

        int[] duplicate = new int[12 * 8];
        paste(duplicate, 12, pattern, 3, 2, 1, 1);
        paste(duplicate, 12, pattern, 3, 2, 7, 4);
        result = match(duplicate, 12, 8, pattern, 3, 2, 1);
        check(result != null && result.left == 1 && result.top == 1, "equal matches choose top-left deterministically");
        int[] detailed = new int[20 * 20];
        for (int i = 0; i < detailed.length; i++) detailed[i] = 0xff000000 | i;
        int[] decoy = detailed.clone();
        decoy[27] = 0xffffffff; // Outside the 8/96 sparse probes: only full verification detects this.
        int[] decoyScreen = new int[220 * 180];
        for (int i = 0; i < 65; i++) paste(decoyScreen, 220, decoy, 20, 20, i % 10 * 22, i / 10 * 22);
        paste(decoyScreen, 220, detailed, 20, 20, 154, 154);
        result = match(decoyScreen, 220, 180, detailed, 20, 20, 1);
        check(result != null && result.left == 154 && result.top == 154,
                "full verification rejects sparse-probe decoys without hiding a later exact match");
        check(match(pattern, 3, 2, new int[]{0xff000000,0xffffffff,0xff0000ff,0xff00ff00}, 4, 1, 0.9) == null,
                "a template larger than the region has no match");
        throwsType(IllegalArgumentException.class, () -> match(new int[4], 2, 2, new int[4], 2, 2, 0.9), "fully transparent");
        throwsType(IllegalArgumentException.class, () -> match(pattern, 3, 2,
                new int[]{0xff000000, 0xff000000, 0xff000000, 0xff000000}, 2, 2, 0.9), "pure color");
        int[] whiteScreen = new int[100], sparse = new int[100];
        Arrays.fill(whiteScreen, 0xffffffff);
        Arrays.fill(sparse, 0xffffffff);
        sparse[55] = 0xff000000;
        throwsType(IllegalArgumentException.class, () -> {
            TemplateMatcher.Match unsafe = match(whiteScreen, 10, 10, sparse, 10, 10, 0.99);
            if (unsafe != null) throw new AssertionError("one black pixel over white incorrectly matched white screen: score=" + unsafe.score);
        }, "almost-solid template must not match its background at 0.99");
        int[] boundaryColors = new int[100];
        for (int i = 0; i < boundaryColors.length; i++) boundaryColors[i] = i % 2 == 0 ? 0xff0f0f0f : 0xff101010;
        throwsType(IllegalArgumentException.class, () -> match(boundaryColors, 10, 10, boundaryColors, 10, 10, 0.99),
                "near-flat colors crossing a quantization bucket must still be rejected");
        int[] button = new int[100];
        Arrays.fill(button, 0xffffffff);
        for (int i : new int[]{22, 23, 32, 42, 43, 52}) button[i] = 0xff444444;
        result = match(button, 10, 10, button, 10, 10, 0.99);
        check(result != null && result.score == 1, "ordinary sparse button glyph must remain supported");
        int[] tiny = {0xff000000, 0xffffffff, 0xffffffff, 0xffffffff};
        check(match(tiny, 2, 2, tiny, 2, 2, 1) != null, "tiny high-contrast template must remain supported");
        throwsType(IllegalArgumentException.class, () -> match(screen, 20, 17, pattern, 3, 2, Double.NaN), "NaN threshold");
        throwsType(IllegalArgumentException.class, () -> match(screen, 20, 17, pattern, 3, 2, 1.01), "threshold range");
        throwsType(IllegalArgumentException.class, () -> TemplateMatcher.find(screen, 20, 17, pattern, 3, 2,
                -1, 0, 20, 17, 1, () -> true, deadline(), 1000), "region bounds");
        throwsType(CancellationException.class, () -> TemplateMatcher.find(screen, 20, 17, pattern, 3, 2,
                0, 0, 20, 17, 1, () -> false, deadline(), 1000), "task cancellation");
        throwsType(IllegalStateException.class, () -> TemplateMatcher.find(screen, 20, 17, pattern, 3, 2,
                0, 0, 20, 17, 0, () -> true, deadline(), 1), "low threshold is bounded by comparison budget");
        throwsType(IllegalStateException.class, () -> TemplateMatcher.find(screen, 20, 17, pattern, 3, 2,
                0, 0, 20, 17, 1, () -> true, System.nanoTime() - 1, 1000), "time budget");

        // Full-size phone input exercises the staged search rather than only tiny fixtures.
        int width = 1080, height = 2400, tw = 32, th = 24;
        int[] phone = new int[width * height], phoneTemplate = new int[tw * th];
        Random random = new Random(20261019);
        for (int i = 0; i < phone.length; i++) phone[i] = 0xff000000 | random.nextInt(0xffffff);
        for (int i = 0; i < phoneTemplate.length; i++) phoneTemplate[i] = 0xff000000 | random.nextInt(0xffffff);
        paste(phone, width, phoneTemplate, tw, th, 791, 1777);
        long started = System.nanoTime();
        result = match(phone, width, height, phoneTemplate, tw, th, 0.99);
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        check(result != null && result.left == 791 && result.top == 1777 && result.score == 1,
                "phone-size image must return real planted pixels");
        System.out.println("TemplateMatcher regression: " + checks + " checks passed; 1080x2400 search " + millis + " ms");
    }
}
