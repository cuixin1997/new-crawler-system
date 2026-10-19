package com.crawler.executor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Bounded, same-scale RGB template matching. Score is pixel similarity, not a confidence probability. */
final class TemplateMatcher {
    static final long DEFAULT_COMPARISON_BUDGET = 80_000_000L;
    private static final int RETAINED_CANDIDATES = 64;

    static final class Match {
        final int left, top, width, height;
        final double score;

        Match(int left, int top, int width, int height, double score) {
            this.left = left;
            this.top = top;
            this.width = width;
            this.height = height;
            this.score = score;
        }
    }

    private static final class Candidate {
        final int x, y;
        final double score;
        Candidate(int x, int y, double score) { this.x = x; this.y = y; this.score = score; }
    }

    private static final class Budget {
        final BooleanSupplier active;
        final long deadline, limit;
        long comparisons;
        Budget(BooleanSupplier active, long deadline, long limit) {
            this.active = active;
            this.deadline = deadline;
            this.limit = limit;
        }
        void check() {
            if (!active.getAsBoolean() || Thread.currentThread().isInterrupted())
                throw new CancellationException("识图已取消或任务已超时");
            if (System.nanoTime() - deadline >= 0)
                throw new IllegalStateException("模板匹配超过 15 秒，请缩小 region 或模板");
            if (comparisons > limit)
                throw new IllegalStateException("模板匹配超过像素比较预算，请缩小 region 或使用更有辨识度的模板");
        }
        void pixel() { if ((++comparisons & 4095) == 0) check(); }
    }

    static Match find(int[] image, int imageWidth, int imageHeight,
                      int[] template, int templateWidth, int templateHeight,
                      int left, int top, int right, int bottom, double threshold,
                      BooleanSupplier active, long deadlineNanos, long comparisonBudget) {
        if (!Double.isFinite(threshold) || threshold < 0 || threshold > 1)
            throw new IllegalArgumentException("threshold 必须在 0~1 之间");
        dimensions(image, imageWidth, imageHeight);
        dimensions(template, templateWidth, templateHeight);
        if (left < 0 || top < 0 || right > imageWidth || bottom > imageHeight || right <= left || bottom <= top)
            throw new IllegalArgumentException("region 必须是图像内非空矩形");
        if (comparisonBudget <= 0) throw new IllegalArgumentException("像素预算必须大于 0");
        Budget budget = new Budget(active, deadlineNanos, comparisonBudget);
        budget.check();
        int[] opaque = new int[template.length];
        int count = 0, firstColor = -1;
        boolean varied = false;
        long totalAlpha = 0;
        int[] colorBuckets = new int[4096]; // Quantize each RGB channel to 4 bits.
        int largestBucket = 0;
        long[] weightedSum = new long[3], weightedSquares = new long[3];
        for (int i = 0; i < template.length; i++) {
            if ((i & 4095) == 0) budget.check();
            int alpha = template[i] >>> 24;
            if (alpha < 16) continue; // PNG transparent pixels are a mask, not black pixels.
            opaque[count++] = i;
            totalAlpha += alpha;
            int color = template[i] & 0x00ffffff;
            int red = (color >>> 16) & 255, green = (color >>> 8) & 255, blue = color & 255;
            int bucket = ((red >>> 4) << 8) | ((green >>> 4) << 4) | (blue >>> 4);
            largestBucket = Math.max(largestBucket, ++colorBuckets[bucket]);
            weightedSum[0] += (long) red * alpha;
            weightedSum[1] += (long) green * alpha;
            weightedSum[2] += (long) blue * alpha;
            weightedSquares[0] += (long) red * red * alpha;
            weightedSquares[1] += (long) green * green * alpha;
            weightedSquares[2] += (long) blue * blue * alpha;
            if (firstColor == -1) firstColor = color;
            else if (color != firstColor) varied = true;
        }
        if (count < 4)
            throw new IllegalArgumentException("模板至少需要 4 个有效像素，完全透明模板不能用于识图");
        if (!varied)
            throw new IllegalArgumentException("模板有效像素完全纯色，请裁剪含边缘或纹理的模板");
        // A single speck must not turn a flat background into a clickable template. Small textured
        // templates still work: require at most one quarter of the valid pixels, normally 4 or 1%.
        int minimumVariation = Math.min(count / 4, Math.max(4, (count + 99) / 100));
        if (count - largestBucket < minimumVariation)
            throw new IllegalArgumentException("模板近乎纯色，有效变化像素过少，请裁剪含清晰文字或边缘的模板");
        double variance = 0;
        for (int channel = 0; channel < 3; channel++) {
            double mean = weightedSum[channel] / (double) totalAlpha;
            variance += Math.max(0, weightedSquares[channel] / (double) totalAlpha - mean * mean);
        }
        // Colors straddling adjacent quantization buckets may still differ by only one RGB level.
        // Require an alpha-weighted per-channel RMS standard deviation of at least 3/255.
        if (variance / 3.0 < 9.0)
            throw new IllegalArgumentException("模板对比度过低，请裁剪含清晰文字或边缘的模板");
        if (templateWidth > right - left || templateHeight > bottom - top) return null;

        int[] probes = probes(template, opaque, count, Math.min(8, count));
        int[] samples = probes(template, opaque, count, Math.min(96, count));
        Comparator<Candidate> worstFirst = Comparator.comparingDouble((Candidate c) -> c.score)
                .thenComparing((Candidate c) -> -c.y).thenComparing(c -> -c.x);
        PriorityQueue<Candidate> candidates = new PriorityQueue<>(worstFirst);
        for (int y = top; y <= bottom - templateHeight; y++) {
            budget.check();
            for (int x = left; x <= right - templateWidth; x++) {
                // Scan every position, including odd coordinates. Only the probe set is sampled.
                double coarse = sampledScore(image, imageWidth, template, templateWidth, probes, x, y, budget);
                if (coarse + 0.12 < threshold) continue;
                double score = sampledScore(image, imageWidth, template, templateWidth, samples, x, y, budget);
                if (score + 0.05 < threshold) continue;
                if (score == 1.0) {
                    // Do not lose an exact match behind 64 probe-identical decoys. Verification exits
                    // on the first differing pixel and is still charged to the shared pixel budget.
                    boolean exact = true;
                    for (int i = 0; i < count; i++) {
                        budget.pixel();
                        int index = opaque[i];
                        if (difference(template[index], image[(y + index / templateWidth) * imageWidth
                                + x + index % templateWidth]) != 0) { exact = false; break; }
                    }
                    if (exact) {
                        budget.check();
                        return new Match(x, y, templateWidth, templateHeight, 1.0);
                    }
                }
                Candidate candidate = new Candidate(x, y, score);
                if (candidates.size() < RETAINED_CANDIDATES) candidates.add(candidate);
                else if (worstFirst.compare(candidate, candidates.peek()) > 0) {
                    candidates.remove();
                    candidates.add(candidate);
                }
            }
        }
        ArrayList<Candidate> ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator.comparingDouble((Candidate c) -> -c.score)
                .thenComparingInt(c -> c.y).thenComparingInt(c -> c.x));
        Match best = null;
        for (Candidate candidate : ordered) {
            budget.check();
            double required = best == null ? threshold : Math.max(threshold, best.score);
            double maxError = (1.0 - required) * 765.0 * totalAlpha + 0.0001;
            long error = 0;
            for (int i = 0; i < count; i++) {
                budget.pixel();
                int index = opaque[i];
                int color = template[index];
                int pixel = image[(candidate.y + index / templateWidth) * imageWidth
                        + candidate.x + index % templateWidth];
                error += (long) difference(color, pixel) * (color >>> 24);
                if (error > maxError) break;
            }
            double score = 1.0 - error / (765.0 * totalAlpha);
            if (error <= maxError && score >= threshold && (best == null || score > best.score)) {
                best = new Match(candidate.x, candidate.y, templateWidth, templateHeight, score);
                if (score == 1.0) break;
            }
        }
        budget.check();
        return best;
    }

    private static void dimensions(int[] pixels, int width, int height) {
        if (pixels == null || width <= 0 || height <= 0 || (long) width * height != pixels.length)
            throw new IllegalArgumentException("图像尺寸与像素数组不一致");
    }

    private static int[] probes(int[] template, int[] opaque, int count, int amount) {
        int[] result = new int[amount];
        int darkest = opaque[0], brightest = opaque[0], min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (int i = 0; i < count; i++) {
            int index = opaque[i], color = template[index];
            int luminance = ((color >>> 16) & 255) * 3 + ((color >>> 8) & 255) * 6 + (color & 255);
            if (luminance < min) { min = luminance; darkest = index; }
            if (luminance > max) { max = luminance; brightest = index; }
        }
        for (int i = 0; i < amount; i++) result[i] = opaque[(int) ((long) i * (count - 1) / (amount - 1))];
        if (amount > 2) { result[0] = darkest; result[1] = brightest; }
        return result;
    }

    private static double sampledScore(int[] image, int imageWidth, int[] template, int templateWidth,
                                       int[] probes, int x, int y, Budget budget) {
        long error = 0, weight = 0;
        for (int index : probes) {
            budget.pixel();
            int color = template[index], alpha = color >>> 24;
            int pixel = image[(y + index / templateWidth) * imageWidth + x + index % templateWidth];
            error += (long) difference(color, pixel) * alpha;
            weight += alpha;
        }
        return 1.0 - error / (765.0 * weight);
    }

    private static int difference(int first, int second) {
        return Math.abs(((first >>> 16) & 255) - ((second >>> 16) & 255))
                + Math.abs(((first >>> 8) & 255) - ((second >>> 8) & 255))
                + Math.abs((first & 255) - (second & 255));
    }
}
