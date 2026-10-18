package com.aiqiepian.common;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 作品选段清单（{@code work.reel_segments}）的读写原语：一串 {@code start,end} 区间。
 *
 * <p>区间一律是<b>原始录制文件的绝对秒</b>，不是成片里的相对秒——渲染端就是拿它去源文件上逐段切下来再拼接的。
 * 入参允许小数（前端时间轴拖出来的是浮点），落库前统一取整：渲染端的解析只认 int，
 * 写进 "12.5,40" 会让那一段被静默丢掉，她看到的就是"我明明剪了一段，怎么没生效"。
 */
public final class SegmentSpec {

    /** 短于这个秒数的区间直接不要：渲染端本来就会跳过，留着只会让她误以为剪进去了 */
    public static final int MIN_SEC = 2;

    /** 段数上限：一场直播手动切到几百段已超出可用范围，重剪时长也会失控 */
    public static final int MAX_SEGMENTS = 200;

    private SegmentSpec() {
    }

    /** 解析落库字符串；非法项忽略，null/空返回空表 */
    public static List<int[]> parse(String spec) {
        List<int[]> out = new ArrayList<>();
        if (spec == null || spec.isBlank()) return out;
        for (String part : spec.split(";")) {
            String[] xy = part.split(",");
            if (xy.length != 2) continue;
            try {
                int s = Integer.parseInt(xy[0].trim());
                int e = Integer.parseInt(xy[1].trim());
                if (e > s) out.add(new int[]{s, e});
            } catch (NumberFormatException ignored) {
                // 脏数据忽略，不让一整串选段解析失败
            }
        }
        return out;
    }

    /** 钳进 [0,duration]、丢掉过短的、排序并合并重叠或首尾相接的段；没有有效段时返回空表 */
    public static List<int[]> normalize(List<int[]> raw, int duration) {
        List<int[]> valid = new ArrayList<>();
        if (raw == null || duration <= 0) return valid;
        for (int[] r : raw) {
            if (r == null || r.length < 2) continue;
            int s = Math.max(0, Math.min(duration, r[0]));
            int e = Math.max(0, Math.min(duration, r[1]));
            if (e - s >= MIN_SEC) valid.add(new int[]{s, e});
        }
        valid.sort(Comparator.comparingInt(a -> a[0]));
        List<int[]> merged = new ArrayList<>();
        for (int[] r : valid) {
            int[] last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (last != null && r[0] <= last[1]) {
                last[1] = Math.max(last[1], r[1]);   // 重叠或相接：并成一段，剪出来才没有接缝
            } else {
                merged.add(r);
            }
            if (merged.size() > MAX_SEGMENTS) break;
        }
        return merged;
    }

    /** 前端传来的 [[s,e],…] JSON 数组（Jackson 给的是 List&lt;List&lt;Number&gt;&gt;）转成区间表 */
    public static List<int[]> fromBody(Object value) {
        List<int[]> out = new ArrayList<>();
        if (!(value instanceof List<?> rows)) return out;
        for (Object row : rows) {
            if (!(row instanceof List<?> pair) || pair.size() < 2) continue;
            Number a = asNumber(pair.get(0));
            Number b = asNumber(pair.get(1));
            if (a == null || b == null) continue;
            out.add(new int[]{(int) Math.round(a.doubleValue()), (int) Math.round(b.doubleValue())});
        }
        return out;
    }

    /** 从 [baseStart, baseEnd] 里挖掉 cuts，剩下的就是保留清单——「删掉中间那一段」走这条 */
    public static List<int[]> complement(List<int[]> cuts, int baseStart, int baseEnd) {
        List<int[]> keep = new ArrayList<>();
        int cursor = baseStart;
        for (int[] c : normalize(cuts, baseEnd)) {
            if (c[0] > cursor) keep.add(new int[]{cursor, Math.min(c[0], baseEnd)});
            cursor = Math.max(cursor, c[1]);
            if (cursor >= baseEnd) break;
        }
        if (cursor < baseEnd) keep.add(new int[]{cursor, baseEnd});
        return normalize(keep, baseEnd);
    }

    /** 序列化成落库格式；空表返回 null，语义是"没剪，整条原片就是成片" */
    public static String toSpec(List<int[]> segs) {
        if (segs == null || segs.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (int[] r : segs) {
            if (sb.length() > 0) sb.append(';');
            sb.append(r[0]).append(',').append(r[1]);
        }
        return sb.toString();
    }

    /** 选段总时长（秒）——界面上的"选中 12 分 30 秒"和"要不要重剪"的判据都来自这里 */
    public static int totalSec(List<int[]> segs) {
        int sum = 0;
        if (segs != null) for (int[] r : segs) sum += Math.max(0, r[1] - r[0]);
        return sum;
    }

    /** 转成给前端的 [[s,e],…] */
    public static List<List<Integer>> toList(List<int[]> segs) {
        List<List<Integer>> out = new ArrayList<>();
        if (segs != null) for (int[] r : segs) out.add(List.of(r[0], r[1]));
        return out;
    }

    private static Number asNumber(Object v) {
        return v instanceof Number n ? n : null;
    }
}
