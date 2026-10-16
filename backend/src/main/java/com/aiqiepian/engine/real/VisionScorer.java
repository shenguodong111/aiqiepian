package com.aiqiepian.engine.real;

import com.aiqiepian.service.LocalLlmClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 画面判读通道（可选）：把候选区间抽几帧丢给本机多模态模型（qwen3-vl 一类），
 * 让它判断<b>画面上到底有没有击杀证据</b>，并给这段精彩度打分。
 *
 * <p>开关式接入：设置项 {@code analyze_vision} 关着、或 Ollama 没起、或模型名不在本机清单里，
 * 整个通道直接跳过；单个窗口失败只让那一个窗口回退启发式，绝不抛出（ANALYZE job 不允许失败）。
 *
 * <p>刻意每窗口只抽 3 帧：本机实测 768px 帧约 1050 token/帧，一帧就把 num_ctx 吃掉四分之一，
 * 帧数再多要么爆上下文、要么把 num_ctx 拉高到 8GB 显存放不下（实测 12288 时占 ~6.4GB）。
 *
 * <p>取帧时刻由调用方指定，而不是在区间里等分：击杀横幅只挂 3~4 秒，
 * 等分抽帧大概率正好错过，必须贴着锚点取。
 *
 * <p><b>GPU 预算</b>：这台机器可能正开着游戏（实测 dota2.exe 吃满 8GB 显存时，单帧调用 240 秒不返回）。
 * 整个通道有墙钟预算，且连续两次超时就直接放弃剩余窗口，绝不让分析卡在显存排队上。
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "engine.mode", havingValue = "real")
public class VisionScorer {

    private static final Logger log = LoggerFactory.getLogger(VisionScorer.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final int FRAMES_PER_WINDOW = 3;
    static final int FRAME_WIDTH = 768;
    /**
     * 单次视觉问答的读超时：热态一次 2~3 秒，冷启动加载模型也就十几秒，60 秒已经很宽。
     * 显存被占时请求是纯排队，超时越短，白等得越少（配合 {@link #MAX_CONSECUTIVE_TIMEOUTS} 快速放弃）。
     */
    static final int CALL_TIMEOUT_SEC = 60;
    /** 连续超时几次就认定 GPU 腾不出来，剩余窗口全部放弃 */
    static final int MAX_CONSECUTIVE_TIMEOUTS = 2;

    private final LocalLlmClient llm;

    /**
     * 一个窗口的画面判读。
     *
     * @param score   0..100 精彩度
     * @param subject 画面在放什么
     * @param kill    画面上有没有击杀证据（横幅/击杀播报/淘汰图标/伤害数字/复活倒计时）
     */
    public record Result(int score, String subject, boolean kill) {
    }

    /** 一次判读请求：区间 [start,end] + 具体取帧秒数（贴着锚点取） */
    public record Shot(double start, double end, double[] at) {
    }

    /** 增强是否可用：开关 + 服务可达 + 模型本机存在 */
    public boolean usable() {
        return llm.visionEnabled() && llm.visionModelPresent();
    }

    /**
     * 按 shot 逐个判读。返回与 shots 等长的列表，拿不到结果的元素为 null。
     * 超预算或连续超时即停，剩余位置留 null 由调用方降级处理。
     *
     * @param budgetSec 整个通道的墙钟预算（秒）
     */
    public List<Result> judge(List<Shot> shots, File source, String roomName, long budgetSec) {
        List<Result> out = new ArrayList<>();
        if (shots.isEmpty()) return out;
        Path dir = null;
        long beganAt = System.currentTimeMillis();
        int ok = 0;
        int timeouts = 0;
        boolean gaveUp = false;
        try {
            dir = Files.createTempDirectory("aiqiepian-vl");
            for (int i = 0; i < shots.size(); i++) {
                if (gaveUp) {
                    out.add(null);
                    continue;
                }
                long spentSec = (System.currentTimeMillis() - beganAt) / 1000;
                if (spentSec >= budgetSec) {
                    log.info("画面判读用完预算 {}s，剩余 {} 个窗口不再判读", budgetSec, shots.size() - i);
                    gaveUp = true;
                    out.add(null);
                    continue;
                }
                Shot shot = shots.get(i);
                List<Path> frames = grabFrames(source, shot.at(), dir, i);
                Result res = frames.size() < 2 ? null : judgeOne(frames, shot, roomName);
                out.add(res);
                if (res != null) {
                    ok++;
                    timeouts = 0;
                } else if (++timeouts >= MAX_CONSECUTIVE_TIMEOUTS) {
                    log.warn("画面判读连续 {} 次拿不到结果（显存被占？），放弃剩余 {} 个窗口",
                            timeouts, shots.size() - i - 1);
                    gaveUp = true;
                }
            }
            log.info("画面判读：{} 个窗口成功 {} 个，耗时 {}s{}", shots.size(), ok,
                    (System.currentTimeMillis() - beganAt) / 1000, gaveUp ? "（提前放弃）" : "");
        } catch (Exception e) {
            log.warn("画面判读整体降级（不影响出片）: {}", e.toString());
            while (out.size() < shots.size()) out.add(null);
        } finally {
            deleteQuietly(dir);
        }
        return out;
    }

    /** 按调用方给的秒数逐帧抽取（缩小到 768 宽），失败的帧跳过 */
    private List<Path> grabFrames(File source, double[] at, Path dir, int winIndex) {
        List<Path> files = new ArrayList<>();
        int k = 0;
        for (double sec : at) {
            if (k >= FRAMES_PER_WINDOW) break;
            Path out = dir.resolve("w" + winIndex + "_" + k + ".jpg");
            List<String> cmd = List.of("ffmpeg", "-hide_banner", "-loglevel", "error",
                    "-ss", String.format(java.util.Locale.ROOT, "%.2f", sec),
                    "-i", source.getAbsolutePath(),
                    "-frames:v", "1", "-vf", "scale=" + FRAME_WIDTH + ":-2", "-q:v", "4",
                    "-y", out.toString());
            // -ss 放在 -i 前是快速定位（不解码前面的整段），抽一帧是秒级的
            if (FfmpegSupport.run(cmd, 30, null) == 0 && Files.isReadable(out)) {
                try {
                    if (Files.size(out) > 1024) {
                        files.add(out);
                        k++;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return files;
    }

    private Result judgeOne(List<Path> frames, Shot shot, String roomName) {
        StringBuilder times = new StringBuilder();
        for (int i = 0; i < frames.size(); i++) {
            if (i > 0) times.append("、");
            times.append(String.format("%.0f 秒", i < shot.at().length ? shot.at()[i] : shot.start()));
        }
        String prompt = "你是游戏直播拉片助手。下面 " + frames.size() + " 张图来自同一场直播，"
                + "分别在" + times + "各抽一帧"
                + (roomName == null || roomName.isBlank() ? "" : "（直播间：" + roomName + "）") + "。"
                + "只回答一件事：<b>画面上有没有击杀的证据</b>——例如『A 击杀 B』横幅、屏幕角落的击杀/淘汰播报、"
                + "跳出来的伤害数字、准星命中反馈、顶部英雄头像变灰并出现复活倒计时、击杀数 +1。"
                + "只输出一个 JSON 对象，不要解释、不要代码块，结构："
                + "{\"kill\":true 或 false,\"score\":0到100的整数,\"note\":\"一句话指出你看到的证据，或为什么看不出\"}。"
                + "score 表示这段画面的精彩度：有明显击杀/团战/翻盘给 70 以上，"
                + "菜单、待机、读条、纯聊天画面给 30 以下。看不清就 kill=false，不要猜。";
        String raw = llm.chatVision(frames, prompt, CALL_TIMEOUT_SEC);
        if (raw == null) return null;
        try {
            int head = raw.indexOf('{');
            int tail = raw.lastIndexOf('}');
            if (head < 0 || tail <= head) return null;
            JsonNode j = MAPPER.readTree(raw.substring(head, tail + 1));
            if (!j.has("score")) return null;
            int score = Math.max(0, Math.min(100, j.path("score").asInt(-1)));
            if (score < 0) return null;
            return new Result(score, oneLine(j.path("note").asText("")), j.path("kill").asBoolean(false));
        } catch (Exception e) {
            log.debug("画面判读解析失败: {} raw={}", e.toString(), raw.length() > 160 ? raw.substring(0, 160) : raw);
            return null;
        }
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\\r\\n]+", " ").replaceAll("[\"“”「」]+", "").trim();
        return t.length() > 40 ? t.substring(0, 40) : t;
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null) return;
        try (var stream = Files.list(dir)) {
            stream.forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
        try {
            Files.deleteIfExists(dir);
        } catch (Exception ignored) {
        }
    }
}
