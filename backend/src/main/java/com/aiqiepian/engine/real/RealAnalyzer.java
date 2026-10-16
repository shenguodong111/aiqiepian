package com.aiqiepian.engine.real;

import com.aiqiepian.common.SessionFiles;
import com.aiqiepian.engine.Analyzer;
import com.aiqiepian.entity.Clip;
import com.aiqiepian.entity.LiveRoom;
import com.aiqiepian.entity.RecordingSession;
import com.aiqiepian.mapper.LiveRoomMapper;
import com.aiqiepian.service.LocalLlmClient;
import com.aiqiepian.service.SettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 真实片段分析引擎（M2）：本地音频/画面分析为主通道，弹幕 jsonl 为可选增强通道。
 * <ol>
 *   <li>响度曲线：ffmpeg -map a -af ebur128，解析 stderr 每 100ms 的 M:（瞬时响度 LKFS）；</li>
 *   <li>场景切换：ffmpeg select=gt(scene,0.35)+showinfo 取 pts_time 时间戳；</li>
 *   <li>融合评分：30–150s 自适应窗口滑动，得分 = 归一化响度峰值×权重 + 场景密度×权重
 *       （存在弹幕文件时再叠加弹幕热度），非重叠 Top 3–8 窗口产出候选（任务书 ClipCandidate，
 *       即本引擎接口约定的 Clip 实体），score 映射 60–98，ai_reason 中文给出依据；</li>
 *   <li>所有区间钳制在 ffprobe 真实时长内（同时消除 mock clip 区间超时长的遗留问题）；</li>
 *   <li>任何一步失败静默降级（空/部分结果），绝不抛出——ANALYZE job 不允许失败。</li>
 * </ol>
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "engine.mode", havingValue = "real")
public class RealAnalyzer implements Analyzer {

    private static final Logger log = LoggerFactory.getLogger(RealAnalyzer.class);

    /** ebur128 每 100ms 行：t: 1.5 TARGET:-23 LUFS M: -24.3 / M:-120.7 */
    private static final Pattern LOUD_LINE =
            Pattern.compile("t:\\s*([0-9]+(?:\\.[0-9]+)?).*?M:\\s*(-?[0-9]+(?:\\.[0-9]+)?)");
    /** showinfo 行：... pts_time:12.345 ... */
    private static final Pattern SCENE_LINE = Pattern.compile("pts_time:([0-9]+(?:\\.[0-9]+)?)");
    /** 场景切换阈值 */
    static final double SCENE_THRESHOLD = 0.35;
    /** 场景探测的降采样宽度（宽=-2 保持比例）：比对用小图即可，全尺寸逐帧比对纯属浪费 */
    static final int SCENE_PROBE_WIDTH = 480;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 片段最低主播说话覆盖度：语音时间轴可用时，选出的每段至少要有这个比例是有人在讲话的 */
    static final double SPEECH_MIN_COVERAGE = 0.2;

    private final SettingsService settings;
    private final LiveRoomMapper liveRoomMapper;
    /** 可选增强：本地大模型对候选高光重排并生成自然理由；不可用时静默回退启发式 */
    private final LocalLlmClient llm;
    /** 可选增强：无弹幕时用本地 ASR 语音活动(VAD)识别"主播在说话"窗口，融入选段评分 */
    private final AsrClient asr;
    /** 可选增强：抽帧给本机多模态模型判读画面内容（analyze_vision 开关） */
    private final VisionScorer vision;

    @Override
    public List<Clip> analyze(RecordingSession session) {
        List<Clip> clips = new ArrayList<>();
        try {
            File source = resolveSource(session);
            if (source == null) {
                log.warn("真实分析降级：会话 {} 无可用录制文件（filePath={}），返回空片段",
                        session.getId(), session.getFilePath());
                return clips;
            }
            double duration = FfmpegSupport.probeDuration(source);
            if (duration <= 1) {
                log.warn("真实分析降级：文件 {} 时长探测失败或过短（{}s）", source, duration);
                return clips;
            }

            List<double[]> loudness = extractLoudness(source, duration);   // [t秒, LKFS]
            List<Double> scenes = extractSceneChanges(source, duration);   // 切换时间戳
            List<DanmakuEntry> danmakuEntries = loadDanmakuEntries(session); // 全量弹幕（相对秒/uid/文本）
            List<Integer> danmakuRelSec = new ArrayList<>();               // 相对录制开始的秒；无文件为空
            for (DanmakuEntry d : danmakuEntries) danmakuRelSec.add(d.relSec);
            String anchorName = resolveAnchorName(session);

            // 无/稀疏弹幕：启用语音活动通道（主播在说话的时间窗），作为选段主信号之一
            boolean danmakuSparse = danmakuRelSec.size() * 60.0 < duration; // 平均每分钟不足 1 条即视为稀疏
            AsrClient.Speech speech = AsrClient.Speech.EMPTY;
            if (danmakuSparse && asr.enabled() && asr.available()) {
                speech = asr.speechTimeline(source, duration);
            }
            List<double[]> speechWindows = speech.windows();

            // 击杀锚点：观众刷的击杀语境 + 主播口播用词 + 响度突增。
            // 实测（40 分钟 DOTA2 录像）同样剪 35% 的时长时，锚点选段能覆盖 78% 的击杀时刻，
            // 而原来的"全片滑窗挑最吵最话痨的段落"只有 35%——和瞎选没差别，正是"错过击杀"的根因。
            List<Anchor> anchors = collectAnchors(danmakuEntries, speech.words(), loudness);

            boolean speechGate = !speechWindows.isEmpty();
            List<Window> windows;
            List<Window> picked;
            long wordAnchors = anchors.stream().filter(a -> a.kind() != Anchor.Kind.AUDIO).count();
            boolean anchored = wordAnchors >= MIN_ANCHORS && settings.getBool("anchor_select", true);
            if (anchored) {
                windows = eventWindows(anchors, duration);
                fillSignals(windows, loudness, scenes, danmakuRelSec, speechWindows);
                assignBase(windows, !danmakuRelSec.isEmpty(), speechGate, true);
                picked = topEvents(windows, duration);
                // 先定"选哪几波"再定"每波多宽"：反过来会让边界细化去改动排名（实测覆盖率从 71% 掉到 64%），
                // 而它该管的只有区间边界
                picked = refineBounds(picked, loudness, scenes, anchors, duration);
                if (picked.size() < MIN_ANCHORS) anchored = false;   // 事件太少，退回滑窗
            } else {
                windows = List.of();
                picked = List.of();
            }
            if (!anchored) {
                windows = scoreWindows(duration, loudness, scenes, danmakuRelSec, speechWindows);
                picked = nonOverlapTopK(windows, duration, speechGate);
            }
            if (speechGate) {
                long talkable = windows.stream().filter(w -> w.speechCov >= SPEECH_MIN_COVERAGE).count();
                log.info("真实分析 session={}：{}选段，含说话窗口 {}/{}，选段 {}",
                        session.getId(), anchored ? "击杀锚点" : "滑窗", talkable, windows.size(), picked.size());
            }

            // 画面高光增强（analyze_vision 开关）：抽帧问本机多模态模型，把"画面上到底在发生什么"
            // 作为第四个信号融进评分。放在这里而不是滑窗阶段，是因为滑窗有几百个，
            // 每个都问一次模型一场长直播要跑几小时；只问已经选出的候选（几条到十几条）。
            applyVision(source, picked, session.getRoomName());

            // 本地大模型增强：对候选高光重排 + 自然理由（不可用/失败静默回退启发式顺序与理由）
            boolean llmReranked = false;
            if (llm.available()) {
                llmReranked = rerankWithLlm(picked, danmakuEntries, session.getRoomName());
            }

            double maxBase = picked.stream().mapToDouble(w -> w.base).max().orElse(0);
            int idx = 0;
            for (Window w : picked) {
                idx++;
                int score = mapScore(maxBase <= 0 ? 0 : w.base / maxBase);
                Clip c = new Clip();
                c.setSessionId(session.getId());
                c.setRoomId(session.getRoomId());
                c.setRoomName(session.getRoomName());
                int start = Math.max(0, (int) Math.ceil(w.start));            // 向内取整，保证非重叠
                int end = Math.min((int) Math.floor(duration), (int) Math.floor(w.end));
                if (end - start < 5) {
                    end = Math.min((int) Math.floor(duration), start + 5);
                }
                if (end <= start) {
                    continue; // 取整后无效区间（极短文件边缘），跳过
                }
                c.setStartSec(start);
                c.setEndSec(end);
                c.setDurationSec(end - start);
                c.setScore(score);
                String reason = llmReranked && w.llmReason != null && !w.llmReason.isBlank()
                        ? w.llmReason
                        : buildReason(idx, w, score, !danmakuRelSec.isEmpty());
                // 大模型那句理由更好听，但"凭什么选这段"的凭据不能被它盖掉
                if (w.anchorCount > 0 && !reason.contains("击杀语境")) {
                    reason = reason + "（击杀语境 " + w.anchorCount + " 处）";
                }
                c.setAiReason(reason);
                c.setDanmakuHeat((int) Math.min(Integer.MAX_VALUE, w.heat));
                applyDanmakuStats(c, danmakuEntries, anchorName);
                c.setStatus("PENDING");
                clips.add(c);
            }
            log.info("真实分析完成 session={} 时长={}s 响度点={} 场景点={} 弹幕命中={} 击杀锚点={}(用词{}) 选段方式={} 片段数={}",
                    session.getId(), String.format("%.1f", duration),
                    loudness.size(), scenes.size(), danmakuRelSec.size(), anchors.size(), wordAnchors,
                    anchored ? "锚点" : "滑窗", clips.size());
        } catch (Exception e) {
            // 带上堆栈：这里只打 e.toString() 时，一次数组越界只知道"越界了"，定位不到哪一行
            log.warn("真实分析异常，降级返回已产出片段（{} 个）: {}", clips.size(), e.toString(), e);
        }
        return clips;
    }

    // ---------- 画面高光增强通道 ----------

    /**
     * 画面信号在融合评分里的权重：其余三个信号等比缩到 0.75，保持它们之间的相对关系不变
     * （响度/场景/弹幕权重是调过的，不能被一个通道整体挤掉）。
     */
    static final double VISION_WEIGHT = 0.25;

    /**
     * 给已选出的候选窗口做画面判读并融入 {@code w.base}。整通道只在开关打开且模型就位时跑；
     * 拿不到判读的窗口用成功窗口的均值补（否则"模型没答上来"的窗口会用未混合的原始分
     * 跟"被判低分"的窗口比高低，等于惩罚运气）。
     *
     * <p>取帧贴着锚点取：击杀横幅只挂 3~4 秒，而观众打字比击杀晚 1~3 秒，
     * 所以在"第一个锚点前 1.5 秒"这一带最有可能抓到横幅；在窗口里等分抽帧基本必然错过。
     */
    void applyVision(File source, List<Window> picked, String roomName) {
        if (picked.isEmpty() || !vision.usable()) return;
        List<VisionScorer.Shot> shots = new ArrayList<>(picked.size());
        for (Window w : picked) {
            shots.add(new VisionScorer.Shot(w.start, w.end, frameTimes(w)));
        }
        long budget = Math.max(120, Math.min(900, shots.size() * 12L));
        List<VisionScorer.Result> judged = vision.judge(shots, source, roomName, budget);

        List<Double> got = new ArrayList<>();
        for (int i = 0; i < picked.size() && i < judged.size(); i++) {
            VisionScorer.Result r = judged.get(i);
            if (r == null) continue;
            Window w = picked.get(i);
            w.visionNorm = Math.max(0, Math.min(1, r.score() / 100.0));
            w.visionJudged = true;
            w.visionKill = r.kill();
            w.visionNote = r.subject().isBlank() ? null : r.subject();
            got.add(w.visionNorm);
        }
        if (got.isEmpty()) {
            log.info("画面判读：候选 {} 个全部没拿到结果（显存被占或模型未就绪），本次仅用音频/弹幕定段",
                    picked.size());
            return;
        }
        double imputed = got.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        long kills = picked.stream().filter(w -> w.visionKill).count();
        for (Window w : picked) {
            // 判读出的精彩度与"有没有看到击杀证据"各占一半：只给分不给证据，等于让模型替主播审美
            double v = Math.max(0, Math.min(1, 0.55 * (w.visionJudged ? w.visionNorm : imputed)
                    + (w.visionKill ? 0.45 : 0)));
            w.base = (1 - VISION_WEIGHT) * w.base + VISION_WEIGHT * v;
        }
        log.info("画面判读：{} 个候选，判读命中 {} 个（其中看到击杀证据 {} 个），均值 {}，权重 {}，预算 {}s",
                picked.size(), got.size(), kills, String.format("%.2f", imputed), VISION_WEIGHT, budget);
    }

    /** 三个取帧点：第一个锚点前 1.5 秒、锚点当刻、锚点区间中点，全部钳进候选窗口内 */
    private static double[] frameTimes(Window w) {
        double core = w.anchorCount > 0 ? w.anchorFirst : w.start + (w.end - w.start) * 0.4;
        double mid = w.anchorCount > 0 ? (w.anchorFirst + w.anchorLast) / 2 : w.start + (w.end - w.start) * 0.6;
        double hi = Math.max(w.start, w.end - 0.5);
        return new double[]{clamp(core - 1.5, w.start, hi), clamp(core, w.start, hi), clamp(mid + 1.0, w.start, hi)};
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---------- 击杀锚点通道：把"这一刻发生了击杀"当成选段的起点 ----------

    /** 一个锚点：发生在一秒（sec）的一件事，weight 越大越像真击杀 */
    record Anchor(double sec, double weight, Kind kind) {
        enum Kind {
            /** 观众弹幕用词：最可靠，实测权重直接相加 */
            DANMAKU,
            /** 主播口播用词：小模型转写游戏语音错字多，权重压低 */
            SPEECH,
            /** 响度突增：到处都有，只当"这段确实有音效"的补强，见 {@link #AUDIO_BONUS_MAX} */
            AUDIO
        }
    }

    /**
     * 响度锚点的贡献上限（每个事件最多加这么多）。实测一场 DOTA2 里"抬升&gt;3LU"能铺出几百个锚点，
     * 若按个数累加会把弹幕信号彻底淹掉——那正是我量出来 78% 覆盖率的公式里没有的东西。
     */
    static final double AUDIO_BONUS_MAX = 0.5;

    /**
     * 观众在"刚刚发生击杀"那两三秒里会刷的词。弹幕比主播口播可靠得多：
     * whisper small 对游戏黑话的识别是碎的（实测 19 分钟只捞到 4 条，还多半是错字），
     * 弹幕同一时刻却能有十几条"单杀""秒了""死了"。
     */
    static final Pattern KILL_STRONG = Pattern.compile(
            "击杀|杀了|被杀|秒了|带走|死了|灭了|团灭|反杀|一血|双杀|三杀|四杀|五杀|单杀|抓死|偷掉|人头|残血|丝血|买活|高地");
    /** 弱语境（团战/操作秀）：单独不足以立锚点，只给同一时刻加权 */
    static final Pattern KILL_WEAK = Pattern.compile(
            "团战|开团|打团|一波|肉山|翻盘|秀|666|牛逼|卧槽|蹲到|抓");
    /** 同一波战斗观众会连刷，间隔不超过这个秒数的锚点算同一件事 */
    static final double ANCHOR_GAP_SEC = 25;
    /** 锚点前后各留几秒：前面是出手过程，后面是反应与拾取（她要求的"前后若干时间"） */
    static final double ANCHOR_LEAD_SEC = 6;
    static final double ANCHOR_TAIL_SEC = 4;
    /** 锚点少于这个数就不信事件通道，退回全片滑窗（例如弹幕没采到、又不像打斗的录像） */
    static final int MIN_ANCHORS = 3;

    /** 设置里追加的击杀词：别的游戏黑话不一样，让她能补词而不用改代码 */
    private volatile Pattern strongPattern;
    private volatile String strongPatternKey;

    Pattern killPattern() {
        String extra = settings.getStr("kill_words", "").trim();
        if (strongPattern == null || !extra.equals(strongPatternKey)) {
            StringBuilder body = new StringBuilder(KILL_STRONG.pattern());
            // 逗号/顿号/分号/竖线/空白都当分隔符，逐个转义后再拼进正则：
            // 她填的是词，不是正则，不该因为写了个"."就把整条匹配规则搞坏
            for (String tk : extra.split("[，,、;；\\s|]+")) {
                if (!tk.isBlank()) body.append('|').append(Pattern.quote(tk.trim()));
            }
            try {
                strongPattern = Pattern.compile(body.toString());
            } catch (Exception e) {
                log.warn("击杀词设置无法编译，退回内置词表: {}", e.toString());
                strongPattern = KILL_STRONG;
            }
            strongPatternKey = extra;
        }
        return strongPattern;
    }

    /**
     * 收集锚点：弹幕用词（权重最高）→ 主播口播用词 → 响度突增（兜底，任何录像都有）。
     * 三路都只做一遍线性扫描，不额外碰磁盘/模型。
     */
    List<Anchor> collectAnchors(List<DanmakuEntry> danmaku, List<AsrClient.Word> words,
                                List<double[]> loudness) {
        List<Anchor> out = new ArrayList<>();
        Pattern strong = killPattern();
        for (DanmakuEntry d : danmaku) {
            String t = d.text();
            if (t == null || t.isBlank()) continue;
            int s = countHits(strong, t);
            int w = s == 0 ? countHits(KILL_WEAK, t) : 0;
            if (s > 0 || w > 0) out.add(new Anchor(d.relSec(), s * 2 + w * 0.5, Anchor.Kind.DANMAKU));
        }
        // 口播：逐词拼成 ≤5 秒的小句再匹配（"秒了"会被拆成"秒"+"了"，单词匹配不上）
        StringBuilder buf = new StringBuilder();
        double bufStart = 0;
        double lastEnd = -10;
        for (AsrClient.Word wd : words) {
            if (buf.length() > 0 && (wd.start() - lastEnd > 1.5 || wd.end() - bufStart > 5)) {
                addSpeechAnchor(out, strong, bufStart, buf.toString());
                buf.setLength(0);
                bufStart = wd.start();
            }
            if (buf.length() == 0) bufStart = wd.start();
            buf.append(wd.text());
            lastEnd = wd.end();
        }
        if (buf.length() > 0) addSpeechAnchor(out, strong, bufStart, buf.toString());

        out.addAll(loudnessAnchors(loudness));
        out.sort(Comparator.comparingDouble(a -> a.sec));
        return out;
    }

    private void addSpeechAnchor(List<Anchor> out, Pattern strong, double at, String sentence) {
        int s = countHits(strong, sentence);
        int w = s == 0 ? countHits(KILL_WEAK, sentence) : 0;
        if (s > 0 || w > 0) {
            // 权重比弹幕低：小模型转写游戏语音的错字率实测很高，宁可让它当补强而不是主判
            out.add(new Anchor(at, s * 1.2 + w * 0.3, Anchor.Kind.SPEECH));
        }
    }

    /** 响度突增锚点：与前面 30 秒的基线比抬升 >3 LU。弱锚点，只负责"别把有声的打斗整场漏掉" */
    List<Anchor> loudnessAnchors(List<double[]> loudness) {
        List<Anchor> out = new ArrayList<>();
        if (loudness.size() < 40) return out;
        // 先摊成"每秒峰值"，否则每个探测点都要重扫一遍几万条 100ms 采样
        int len = (int) Math.ceil(loudness.get(loudness.size() - 1)[0]) + 1;
        double[] peak = new double[len];
        Arrays.fill(peak, Double.NEGATIVE_INFINITY);
        for (double[] p : loudness) {
            int s = Math.max(0, Math.min(len - 1, (int) p[0]));
            peak[s] = Math.max(peak[s], p[1]);
        }
        for (int t = 40; t + 8 < len; t += 2) {
            List<Double> base = new ArrayList<>();
            double near = Double.NEGATIVE_INFINITY;
            for (int s = t - 40; s < t - 10; s++) {
                if (peak[s] > -100) base.add(peak[s]);
            }
            for (int s = t; s <= t + 8; s++) near = Math.max(near, peak[s]);
            if (base.size() >= 10 && near > -100 && near - median(base) > 3) out.add(new Anchor(t, 0, Anchor.Kind.AUDIO));
        }
        return out;
    }

    /**
     * 锚点聚成事件区间：相邻 ≤{@value #ANCHOR_GAP_SEC} 秒的<b>用词</b>锚点算同一波，然后前后各留
     * {@value #ANCHOR_LEAD_SEC}/{@value #ANCHOR_TAIL_SEC} 秒展开成候选窗口。
     *
     * <p>响度锚点只参与"这波确实有音效"的补强，<b>不参与聚类</b>：一场打斗里"抬升&gt;3LU"能每两秒
     * 出一个点，让它们串门就会把整场录像粘成一个巨型候选（实测 43 分钟只选出 4 段）。
     */
    List<Window> eventWindows(List<Anchor> anchors, double duration) {
        // 弹幕的相对秒数是按墙上时钟算的（ts - 开播时刻），与文件实际长度对不齐，尾部会超出几十秒。
        // 超出的一律丢掉——曾经把它们钳进最后一秒，结果 161 条锚点堆出一个"3 秒、score=98"的假片段。
        List<Anchor> words = new ArrayList<>();
        List<Double> audio = new ArrayList<>();
        int dropped = 0;
        for (Anchor a : anchors) {
            if (a.sec < 0 || a.sec > duration - 1) {
                dropped++;
                continue;
            }
            if (a.kind == Anchor.Kind.AUDIO) audio.add(a.sec);
            else words.add(a);
        }
        if (dropped > 0) log.info("击杀锚点有 {} 个落在文件长度之外（弹幕时间轴与录制时长有偏移），已丢弃", dropped);
        words.sort(Comparator.comparingDouble(a -> a.sec));
        Collections.sort(audio);
        List<Window> out = new ArrayList<>();
        double first = 0;
        double last = 0;
        double weight = 0;
        int n = 0;
        for (Anchor a : words) {
            if (n > 0 && a.sec - last > ANCHOR_GAP_SEC) {
                out.add(eventWindow(first, last, weight, n, audio, duration));
                weight = 0;
                n = 0;
            }
            if (n == 0) first = a.sec;
            last = a.sec;
            weight += a.weight;
            n++;
        }
        if (n > 0) out.add(eventWindow(first, last, weight, n, audio, duration));
        return mergeTouching(out);
    }

    private Window eventWindow(double first, double last, double weight, int count,
                               List<Double> audio, double duration) {
        double from = Math.max(0, first - ANCHOR_LEAD_SEC);
        double to = Math.min(duration, last + ANCHOR_TAIL_SEC);
        if (to - from < 8) to = Math.min(duration, from + 8);   // 太短的锚点也够看清一次击杀
        int i = Collections.binarySearch(audio, from);
        boolean audioSeen = i < 0 ? -(i + 1) < audio.size() && audio.get(-(i + 1)) <= to
                : audio.get(i) <= to;
        Window w = new Window(from, to);
        w.anchorWeight = weight + (audioSeen ? AUDIO_BONUS_MAX : 0);
        w.anchorCount = count;
        w.anchorFirst = first;
        w.anchorLast = last;
        return w;
    }

    /** 一刀切的留白上限：留太多会把上一波的尾巴也圈进来 */
    static final double REFINE_MAX_LEAD = 18;
    static final double REFINE_MAX_TAIL = 12;
    /** 允许跨过这么多个"安静的一秒"再收刀：枪声之间有间歇，一刀切会把动作拦腰截断 */
    static final int REFINE_COLD_TOLERANCE = 1;

    /**
     * 把事件边界从"锚点 ±6/4 秒"改成按现场热度收刀：从锚点核心向两侧逐秒走，
     * 只要这一秒还有响度抬升 / 画面切换 / 新的击杀语境，就继续扩；连续安静就停。
     * 前后各有硬上限（{@value #REFINE_MAX_LEAD}s / {@value #REFINE_MAX_TAIL}s），不会一路吞掉整场。
     * 扩完之后相邻事件可能压上，顺手并段后返回。
     */
    List<Window> refineBounds(List<Window> events, List<double[]> loudness, List<Double> scenes,
                              List<Anchor> anchors, double duration) {
        if (events.isEmpty()) return events;
        int len = (int) Math.ceil(duration) + 2;
        double[] loudPeak = new double[len];
        Arrays.fill(loudPeak, Double.NEGATIVE_INFINITY);
        for (double[] p : loudness) {
            int s = Math.max(0, Math.min(len - 1, (int) p[0]));
            loudPeak[s] = Math.max(loudPeak[s], p[1]);
        }
        int[] sceneAt = new int[len];
        for (Double t : scenes) {
            int s = Math.max(0, Math.min(len - 1, (int) Math.floor(t)));
            sceneAt[s]++;
        }
        double[] anchorAt = new double[len];
        for (Anchor a : anchors) {
            if (a.kind == Anchor.Kind.AUDIO) continue;
            int s = Math.max(0, Math.min(len - 1, (int) a.sec));
            anchorAt[s] += a.weight;
        }
        // 每秒的"响度抬升"要相对它自己的基线算，否则整场都响的时段会一路扩到上限
        double[] rise = new double[len];
        Arrays.fill(rise, Double.NEGATIVE_INFINITY);
        for (int s = 0; s < len; s++) {
            if (loudPeak[s] <= -100) continue;
            List<Double> base = new ArrayList<>();
            for (int b = Math.max(0, s - 40); b < Math.max(0, s - 10); b++) {
                if (loudPeak[b] > -100) base.add(loudPeak[b]);
            }
            rise[s] = base.size() >= 8 ? loudPeak[s] - median(base) : 0;
        }
        for (Window w : events) {
            if (w.anchorCount <= 0) continue;
            int coreFrom = Math.max(0, Math.min(len - 1, (int) Math.floor(w.anchorFirst)));
            int coreTo = Math.max(coreFrom, Math.min(len - 1, (int) Math.ceil(w.anchorLast)));
            int from = coreFrom;
            int cold = 0;
            while (from > coreFrom - REFINE_MAX_LEAD && from > 0) {
                int probe = from - 1;
                if (hot(probe, rise, sceneAt, anchorAt)) {
                    cold = 0;
                } else if (++cold > REFINE_COLD_TOLERANCE) {
                    break;
                }
                from = probe;
            }
            int to = coreTo;
            cold = 0;
            while (to < coreTo + REFINE_MAX_TAIL && to < len - 1) {
                int probe = to + 1;
                if (hot(probe, rise, sceneAt, anchorAt)) {
                    cold = 0;
                } else if (++cold > REFINE_COLD_TOLERANCE) {
                    break;
                }
                to = probe;
            }
            // 只允许向外扩，绝不比"锚点前 6 秒 / 后 4 秒"的留白窗口更窄：
            // 观众打字比击杀晚 1~5 秒，横幅又挂在锚点之前，往里收刀恰好会切掉这两头
            w.start = Math.min(w.start, (double) from);
            w.end = Math.max(w.end, to + 1.0);
            w.end = Math.min(duration, w.end);
            if (w.end - w.start < 8) w.end = Math.min(duration, w.start + 8);
        }
        return mergeTouching(events);
    }

    /** 这一秒还有没有现场热度：响度抬升、画面切换、或又有人刷击杀语境 */
    private static boolean hot(int sec, double[] rise, int[] sceneAt, double[] anchorAt) {
        return rise[sec] > 1.5 || sceneAt[sec] > 0 || anchorAt[sec] > 0;
    }

    /** 展开后互相压上的事件并成一段（同一波击杀不该出现两条候选），权重相加 */
    static List<Window> mergeTouching(List<Window> asc) {
        List<Window> sorted = new ArrayList<>(asc);
        sorted.sort(Comparator.comparingDouble(w -> w.start));
        List<Window> out = new ArrayList<>();
        for (Window w : sorted) {
            Window tail = out.isEmpty() ? null : out.get(out.size() - 1);
            if (tail != null && w.start <= tail.end) {
                tail.end = Math.max(tail.end, w.end);
                tail.anchorWeight += w.anchorWeight;
                tail.anchorCount += w.anchorCount;
                tail.anchorFirst = Math.min(tail.anchorFirst, w.anchorFirst);
                tail.anchorLast = Math.max(tail.anchorLast, w.anchorLast);
            } else {
                out.add(w);
            }
        }
        return out;
    }

    /** 锚点候选之间本就不重叠，按融合分从高到低取到目标段数即可 */
    List<Window> topEvents(List<Window> ws, double duration) {
        List<Window> byScore = new ArrayList<>(ws);
        byScore.sort(Comparator.comparingDouble((Window w) -> w.base).reversed());
        List<Window> picked = new ArrayList<>(byScore.subList(0, Math.min(byScore.size(), targetClipCount(duration))));
        picked.sort(Comparator.comparingDouble(w -> w.start));
        return picked;
    }

    private static int countHits(Pattern p, String text) {
        Matcher m = p.matcher(text);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    private static double median(List<Double> v) {
        List<Double> c = new ArrayList<>(v);
        Collections.sort(c);
        return c.get(c.size() / 2);
    }

    // ---------- 主通道 a：响度曲线（ebur128 瞬时响度 M:） ----------

    List<double[]> extractLoudness(File source, double duration) {
        List<String> cmd = List.of("ffmpeg", "-hide_banner", "-loglevel", "info",
                "-i", source.getAbsolutePath(),
                "-map", "a", "-af", "ebur128", "-f", "null", "-");
        List<double[]> series = new ArrayList<>();
        int code = runStreaming(cmd, timeoutSec(duration), line -> {
            Matcher m = LOUD_LINE.matcher(line);
            if (m.find()) {
                try {
                    double t = Double.parseDouble(m.group(1));
                    double lufs = Double.parseDouble(m.group(2));
                    if (lufs > -100) { // ebur128 静音初值 -120.7，剔除
                        series.add(new double[]{t, lufs});
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        });
        if (series.isEmpty()) {
            log.warn("响度曲线提取为空(exit={}) file={}，将仅用场景通道", code, source);
        }
        return series;
    }

    // ---------- 主通道 b：场景切换点 ----------

    List<Double> extractSceneChanges(File source, double duration) {
        // 先降帧到 3fps 并缩到 480 宽再做场景比对：直播切片只需要知道"哪里发生了切换"，
        // 逐帧全分辨率比对要把整片解码一遍（40 分钟的录制实测要多跑十几分钟）。
        // 采样后 showinfo 的 pts_time 落在 1/3 秒网格上，作为选段定位精度足够。
        String vf = "fps=3,scale=" + SCENE_PROBE_WIDTH + ":-2,select=gt(scene\\," + SCENE_THRESHOLD + "),showinfo";
        List<String> primary = List.of("ffmpeg", "-hide_banner", "-loglevel", "info",
                "-i", source.getAbsolutePath(), "-vf", vf, "-fps_mode", "vfr", "-an", "-f", "null", "-");
        List<Double> times = new ArrayList<>();
        int code = runStreaming(primary, timeoutSec(duration), sceneCollector(times));
        if (code != 0 && times.isEmpty()) {
            // 旧版 ffmpeg 无 -fps_mode：去掉该选项重试一次
            log.info("场景检测主方案失败(exit={})，去掉 -fps_mode 重试", code);
            List<String> fallback = List.of("ffmpeg", "-hide_banner", "-loglevel", "info",
                    "-i", source.getAbsolutePath(), "-vf", vf, "-an", "-f", "null", "-");
            runStreaming(fallback, timeoutSec(duration), sceneCollector(times));
        }
        return times;
    }

    private static Consumer<String> sceneCollector(List<Double> times) {
        return line -> {
            Matcher m = SCENE_LINE.matcher(line);
            if (m.find()) {
                try {
                    double t = Double.parseDouble(m.group(1));
                    if (times.isEmpty() || Math.abs(times.get(times.size() - 1) - t) > 0.01) {
                        times.add(t);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        };
    }

    // ---------- 弹幕增强通道：仅读取录制期间已落盘的 jsonl，缺失即跳过 ----------

    /** 单条弹幕：relSec=ts 相对会话 started_at 的秒偏移 */
    record DanmakuEntry(int relSec, long uid, String text) {
    }

    /**
     * 读取 media/{roomId}_{sessionId}_danmaku.jsonl（DanmakuCollector 落盘，ts 为 unix 秒）。
     * 文件不存在 / 会话无 startedAt / 解析失败：返回空列表，danmaku_heat 保持 0、
     * M5 统计字段留 null，纯音频画面分析照常。
     */
    List<DanmakuEntry> loadDanmakuEntries(RecordingSession session) {
        List<DanmakuEntry> rel = new ArrayList<>();
        try {
            Path dir = Path.of(settings.getStr("media_dir", "./media"));
            if (!Files.isDirectory(dir) || session.getStartedAt() == null) return rel;
            File file = null;
            try (var stream = Files.list(dir)) {
                List<Path> matches = stream
                        .filter(p -> p.getFileName().toString().endsWith("_" + session.getId() + "_danmaku.jsonl"))
                        .toList();
                if (!matches.isEmpty()) file = matches.get(0).toFile();
            }
            if (file == null) return rel;
            long startEpoch = session.getStartedAt().atZone(ZoneId.systemDefault()).toEpochSecond();
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                try {
                    JsonNode node = MAPPER.readTree(line);
                    long t = node.path("ts").asLong(0);
                    if (t > 0) {
                        rel.add(new DanmakuEntry((int) (t - startEpoch),
                                node.path("uid").asLong(0),
                                node.path("text").asText("")));
                    }
                } catch (Exception ignored) {
                }
            }
            log.info("弹幕增强通道：session={} 命中 {} 条（{}）", session.getId(), rel.size(), file);
        } catch (Exception e) {
            log.warn("弹幕 jsonl 读取失败，降级为纯音频/画面分析: {}", e.toString());
        }
        return rel;
    }

    /** 主播名：房间 anchor_name 优先，回退会话 roomName */
    String resolveAnchorName(RecordingSession session) {
        try {
            LiveRoom room = session.getRoomId() == null ? null : liveRoomMapper.selectById(session.getRoomId());
            if (room != null && room.getAnchorName() != null && !room.getAnchorName().isBlank()) {
                return room.getAnchorName();
            }
        } catch (Exception e) {
            log.debug("房间主播名查询失败（忽略）: {}", e.toString());
        }
        return session.getRoomName();
    }

    /**
     * M5 弹幕统计增强（FR-P4-06）：按 clip [startSec,endSec] 过滤弹幕后计算
     * danmaku_count / danmaku_per_min / peak_per_min（60s 滚动窗最大值）/
     * unique_users（uid 去重）/ top_danmaku（词频前 5，JSON 数组字符串）/ anchor_name。
     * 无弹幕数据（jsonl 缺失）时所有字段保持 null。
     */
    void applyDanmakuStats(Clip c, List<DanmakuEntry> danmaku, String anchorName) {
        if (danmaku.isEmpty()) return;
        List<DanmakuEntry> in = new ArrayList<>();
        for (DanmakuEntry d : danmaku) {
            if (d.relSec() >= c.getStartSec() && d.relSec() <= c.getEndSec()) in.add(d);
        }
        c.setAnchorName(anchorName);
        int count = in.size();
        c.setDanmakuCount(count);
        double minutes = Math.max(1, c.getEndSec() - c.getStartSec()) / 60.0;
        c.setDanmakuPerMin((int) Math.round(count / minutes));

        int[] ts = in.stream().mapToInt(DanmakuEntry::relSec).sorted().toArray();
        int peak = 0;
        for (int i = 0; i < ts.length; i++) {  // 以每条弹幕为窗口起点，[ts, ts+60) 内计数
            int j = i;
            while (j < ts.length && ts[j] < ts[i] + 60) j++;
            peak = Math.max(peak, j - i);
        }
        c.setPeakPerMin(peak);
        c.setUniqueUsers((int) in.stream().map(DanmakuEntry::uid).distinct().count());
        c.setTopDanmaku(buildTopDanmaku(in));
    }

    /** 词频前 5：[{"t":"哈哈","c":12},...]；同频按文本升序保证稳定；超 1000 字符从尾部截断条目 */
    String buildTopDanmaku(List<DanmakuEntry> in) {
        Map<String, Long> freq = new LinkedHashMap<>();
        for (DanmakuEntry d : in) {
            if (d.text() != null && !d.text().isBlank()) freq.merge(d.text(), 1L, Long::sum);
        }
        List<Map<String, Object>> top = freq.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(5)
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("t", e.getKey());
                    m.put("c", e.getValue());
                    return m;
                })
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        try {
            String json = MAPPER.writeValueAsString(top);
            while (json.length() > 1000 && top.size() > 1) {
                top.remove(top.size() - 1);
                json = MAPPER.writeValueAsString(top);
            }
            return json.length() <= 1000 ? json : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- 主通道 c：窗口融合评分 ----------

    /** 滑动窗口候选（任务书 ClipCandidate 的窗口形态，最终映射为 Clip） */
    static class Window {
        // 可变：锚点区间展开后要把互相压上的事件并成一段（mergeTouching）
        double start;
        double end;
        double loudMax = Double.NEGATIVE_INFINITY;
        double loudNorm;
        int sceneCount;
        double sceneNorm;
        long heat;
        double heatNorm;
        /** 窗口内"主播在说话"时长占比（语音活动覆盖），无弹幕场景的主选段信号 */
        double speechCov;
        /** 击杀锚点权重之和（弹幕用词×2 + 口播×1.2 + 响度突增×0.6），非锚点候选为 0 */
        double anchorWeight;
        /** 这一事件里有多少个锚点（观众刷了多少条），写进选段理由用 */
        int anchorCount;
        /** 这一事件最早/最晚的用词锚点：边界细化以它为核心，取帧也贴着它取 */
        double anchorFirst;
        double anchorLast;
        /** 画面判读确认"这一帧区间里看到了击杀证据" */
        boolean visionKill;
        /** 本机多模态模型给的画面精彩度（0..1），画面通道未启用时保持 0 */
        double visionNorm;
        /** 该窗口是否真的拿到了画面判读（0 分也是有效判读，不能拿 visionNorm 当标志） */
        boolean visionJudged;
        /** 模型对画面内容的一句话判读，用于把"画面上在放什么"写进 ai_reason */
        String visionNote;
        double base;
        /** 本地大模型给出的自然理由（重排成功时填充，否则 null 回退启发式文案） */
        String llmReason;

        Window(double start, double end) {
            this.start = start;
            this.end = end;
        }
    }

    /**
     * 滑窗打分（锚点通道不可用时的老路径）。步长取 1/4 窗宽：过去用半窗步长，"互不重叠"的候选必然
     * 落回首尾相接的等长切片，看起来像把整片切碎而不是挑出高光；细步长让峰值能被定位到准确位置。
     */
    List<Window> scoreWindows(double duration, List<double[]> loudness, List<Double> scenes,
                              List<Integer> danmakuRelSec, List<double[]> speech) {
        double win = pickWindow(duration);
        double step = Math.max(5, win / 4);
        List<Window> windows = new ArrayList<>();
        for (double s = 0; s + win <= duration + 0.001; s += step) {
            windows.add(new Window(s, Math.min(duration, s + win)));
        }
        fillSignals(windows, loudness, scenes, danmakuRelSec, speech);
        assignBase(windows, !danmakuRelSec.isEmpty(), speech != null && !speech.isEmpty(), false);
        return windows;
    }

    /** 给一组候选窗口算齐四路客观信号（响度峰值 / 场景切换数 / 弹幕数 / 说话覆盖度） */
    void fillSignals(List<Window> ws, List<double[]> loudness, List<Double> scenes,
                     List<Integer> danmakuRelSec, List<double[]> speech) {
        boolean hasSpeech = speech != null && !speech.isEmpty();
        for (Window w : ws) {
            for (double[] p : loudness) {
                if (p[0] >= w.start && p[0] <= w.end && p[1] > w.loudMax) {
                    w.loudMax = p[1];
                }
            }
            if (w.loudMax > Double.NEGATIVE_INFINITY) {
                w.loudNorm = Math.max(0, Math.min(1, (w.loudMax + 70) / 70)); // -70..0 LUFS → 0..1
            }
            for (Double t : scenes) {
                if (t >= w.start && t <= w.end) w.sceneCount++;
            }
            for (Integer d : danmakuRelSec) {
                if (d >= w.start && d <= w.end) w.heat++;
            }
            if (hasSpeech) {
                double cov = 0;
                for (double[] sw : speech) {
                    double lo = Math.max(w.start, sw[0]);
                    double hi = Math.min(w.end, sw[1]);
                    if (hi > lo) cov += hi - lo;
                }
                w.speechCov = Math.max(0, Math.min(1, cov / Math.max(1, w.end - w.start)));
            }
        }
        double maxScene = ws.stream().mapToDouble(x -> x.sceneCount).max().orElse(0);
        long maxHeat = ws.stream().mapToLong(x -> x.heat).max().orElse(0);
        for (Window w : ws) {
            w.sceneNorm = maxScene <= 0 ? 0 : w.sceneCount / maxScene;
            w.heatNorm = maxHeat <= 0 ? 0 : w.heat / (double) maxHeat;
        }
    }

    /**
     * 融合出 {@code base}。锚点候选以"这件事到底是不是击杀"为主（0.7），响度/说话只当修饰；
     * 滑窗候选保持原来调过的三信号权重不变。
     */
    void assignBase(List<Window> ws, boolean hasDanmaku, boolean hasSpeech, boolean anchored) {
        double maxWeight = anchored ? ws.stream().mapToDouble(w -> w.anchorWeight).max().orElse(0) : 0;
        for (Window w : ws) {
            if (anchored) {
                double wNorm = maxWeight <= 0 ? 0 : Math.min(1, w.anchorWeight / maxWeight);
                w.base = 0.7 * wNorm + 0.2 * w.loudNorm + 0.1 * w.speechCov;
                continue;
            }
            if (hasDanmaku) {
                w.base = 0.45 * w.loudNorm + 0.35 * w.sceneNorm + 0.2 * w.heatNorm;
            } else if (hasSpeech) {
                // 无弹幕：说话为主(0.45) + 响度(0.35) + 场景/战斗切换(0.20)
                w.base = 0.45 * w.speechCov + 0.35 * w.loudNorm + 0.20 * w.sceneNorm;
            } else {
                w.base = 0.6 * w.loudNorm + 0.4 * w.sceneNorm;
            }
        }
    }

    /**
     * 窗口宽度：≥90s 的文件取 duration/8 并钳制 25–60s；短样本取 duration/3（≥10s）。
     * 原来钳到 150s，一场长直播切出来的"高光"会是两分半的大块头，不像切片更像章节。
     */
    static double pickWindow(double duration) {
        if (duration >= 90) {
            return Math.max(25, Math.min(60, duration / 8));
        }
        return Math.max(10, duration / 3);
    }

    /**
     * 选段：按分数降序做非重叠贪心，段数随录制时长自适应（够拼出一支高光集锦即可，不铺满整片）。
     *
     * <p>分数下限取 {@code min(中位数, 最高分*0.7)}：分布平坦时卡在最高分之下，陡峭时约在中位。
     * 旧实现按"中位与最高分的中点"卡线，遇到整场分数接近的直播就只剩 1 段，集锦拼不出多个片段；
     * 更早的实现没有门槛还硬性凑数，于是把整片等长切碎、每段都 90+，等于没有筛选。
     *
     * @param speechGate 语音时间轴可用时要求每段都有主播说话（覆盖度 ≥ {@link #SPEECH_MIN_COVERAGE}）
     */
    List<Window> nonOverlapTopK(List<Window> windows, double duration, boolean speechGate) {
        List<Window> sorted = new ArrayList<>(windows);
        sorted.sort(Comparator.comparingDouble((Window w) -> w.base).reversed());
        if (sorted.isEmpty()) return List.of();
        double maxBase = sorted.get(0).base;
        double median = sorted.get(sorted.size() / 2).base;
        double floor = Math.min(median, maxBase * 0.7);
        int target = targetClipCount(duration);

        List<Window> picked = new ArrayList<>();
        for (Window w : sorted) {
            if (picked.size() >= target) break;
            if (speechGate && w.speechCov < SPEECH_MIN_COVERAGE) continue;
            if (!picked.isEmpty() && w.base < floor) continue;
            boolean overlap = picked.stream().anyMatch(o -> w.start < o.end && o.start < w.end);
            if (!overlap) picked.add(w);
        }
        picked.sort(Comparator.comparingDouble((Window w) -> w.start));
        return mergeAdjacent(picked);
    }

    /**
     * 把首尾相接的窗口并成一段。滑窗步长是窗宽的 1/4，一段连续的精彩必然会被切成好几个
     * 等长且紧挨着的窗口（实测 750-810 / 810-870、69-108 / 109-147 各自成条），
     * 片段列表里就是好几条"看起来一模一样"的等长片段。它们描述的是同一段高光，
     * 合并后端数更少、每段更完整，集锦也不会再把同一段连续画面拆成两刀。
     *
     * @param asc 已按 start 升序、互不重叠的窗口
     */
    static List<Window> mergeAdjacent(List<Window> asc) {
        if (asc.size() < 2) return asc;
        List<Window> out = new ArrayList<>();
        Window cur = asc.get(0);
        for (Window nx : asc.subList(1, asc.size())) {
            // 允许的"看起来还是同一段"的最大间隔：窗宽的一成，下限 5 秒
            double maxGap = Math.max(5, (cur.end - cur.start) * 0.1);
            if (nx.start - cur.end > maxGap) {
                out.add(cur);
                cur = nx;
                continue;
            }
            Window m = new Window(cur.start, Math.max(cur.end, nx.end));
            m.loudMax = Math.max(cur.loudMax, nx.loudMax);
            m.loudNorm = Math.max(cur.loudNorm, nx.loudNorm);
            m.sceneCount = cur.sceneCount + nx.sceneCount;
            m.sceneNorm = Math.max(cur.sceneNorm, nx.sceneNorm);
            m.heat = cur.heat + nx.heat;          // 区间互不重叠，弹幕数按真实跨度累加
            m.heatNorm = Math.max(cur.heatNorm, nx.heatNorm);
            m.speechCov = Math.max(cur.speechCov, nx.speechCov);
            m.base = Math.max(cur.base, nx.base); // 分数取峰值：合并不是把精彩摊薄
            m.llmReason = cur.llmReason != null ? cur.llmReason : nx.llmReason;
            cur = m;
        }
        out.add(cur);
        return out;
    }

    /**
     * 目标段数：让选出的片段总时长约等于集锦目标时长（与 PipelineServiceImpl.makeReelWork 同源——
     * 集锦目标 = 录制的三分之一，不设上限；短录制按原片六成保底）。段数上限只是护栏，
     * 真正的上限是这场录像里能找到多少个高光事件。
     */
    static int targetClipCount(double duration) {
        double win = pickWindow(duration);
        double reel = Math.max(duration / 3.0, Math.min(300, duration * 0.6));
        return (int) Math.max(1, Math.min(60, Math.ceil(reel / win)));
    }

    /** 归一化得分映射到 60–98 */
    static int mapScore(double rel) {
        int score = 60 + (int) Math.round(38 * Math.max(0, Math.min(1, rel)));
        return Math.max(60, Math.min(98, score));
    }

    /** 中文分析依据：写清评分组成的客观事实 */
    static String buildReason(int idx, Window w, int score, boolean danmakuEnabled) {
        List<String> parts = new ArrayList<>();
        if (w.anchorCount > 0) {
            parts.add(String.format("击杀语境 %d 处（观众/主播在这一波里刷了击杀用词，"
                    + "前后至少留 %d/%d 秒，按现场热度向外扩）",
                    w.anchorCount, (int) ANCHOR_LEAD_SEC, (int) ANCHOR_TAIL_SEC));
        }
        if (w.speechCov > 0.15) {
            parts.add(String.format("主播解说密集（约 %.0f%% 时间在说话）", w.speechCov * 100));
        }
        if (w.loudNorm > 0.01) {
            parts.add(String.format("音频能量峰值（瞬时响度 %.1f LUFS）", w.loudMax));
        }
        if (w.sceneCount > 0) {
            parts.add(String.format("场景切换密集（窗口内 %d 次）", w.sceneCount));
        }
        if (w.heat > 0) {
            parts.add(String.format("弹幕互动活跃（窗口内 %d 条）", w.heat));
        }
        if (w.visionNote != null || w.visionKill) {
            parts.add((w.visionKill ? "画面确认有击杀证据" : "画面判读")
                    + (w.visionNote == null ? "" : "：" + w.visionNote));
        }
        if (parts.isEmpty()) {
            parts.add(String.format("相对全片综合能量居前（区间 %.0f-%.0f 秒）", w.start, w.end));
        }
        if (!danmakuEnabled && parts.size() == 1) {
            parts.add("弹幕通道未启用（无 Cookie 或未采集），热度按 0 计");
        }
        return "第" + idx + "候选：" + String.join(" + ", parts) + "，综合评分 " + score + "。";
    }

    // ---------- 本地大模型增强：候选高光重排 + 自然理由 ----------

    /** 候选里是否有任何一条带画面判读（决定重排提示词要不要提"画面"这一路信号） */
    private static boolean anyVisionNote(List<Window> picked) {
        return picked.stream().anyMatch(w -> w.visionNote != null);
    }

    /**
     * 把候选窗口的客观信号（响度峰值/场景密度/弹幕热度+高频弹幕）交给本地大模型，
     * 请其按精彩度重排并逐条给 ≤20 字中文理由。成功返回 true（picked 已按模型顺序重排、
     * 每个 Window.llmReason 已填）；解析失败或输出非法返回 false（调用方回退启发式）。
     */
    boolean rerankWithLlm(List<Window> picked, List<DanmakuEntry> dm, String title) {
        if (picked.isEmpty()) return false;
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < picked.size(); i++) {
            Window w = picked.get(i);
            double loud = w.loudMax == Double.NEGATIVE_INFINITY ? -99 : w.loudMax;
            list.append("编号").append(i).append("：")
                    .append(String.format("%.0f-%.0f秒", w.start, w.end))
                    .append("，峰值响度").append(String.format("%.1f", loud)).append("LUFS")
                    .append("，场景切换").append(w.sceneCount).append("次")
                    .append("，弹幕").append(w.heat).append("条");
            String top = topWords(w, dm, 3);
            if (!top.isEmpty()) list.append("，高频弹幕[").append(top).append("]");
            // 画面通道判读出来的"这段在放什么"是文本模型唯一能拿到的视觉信息，给它比给它分数有用
            if (w.visionNote != null) {
                list.append("，画面[").append(w.visionNote).append("]")
                        .append("（画面精彩度").append(String.format("%.0f", w.visionNorm * 100)).append(")");
            }
            list.append('\n');
        }
        String prompt = "你是直播高光剪辑助手。依据音频响度、场景切换密度、弹幕互动热度"
                + (anyVisionNote(picked) ? "和画面判读（画面[...] 与画面精彩度，来自多模态模型看帧后的结论，权重最高）" : "")
                + "，对候选高光片段按精彩程度从高到低排序，"
                + "并为每条写不超过15字的中文精彩理由。只输出 JSON，结构为 "
                + "{\"items\":[{\"index\":编号,\"reason\":\"理由\"}]}，items 按精彩度先后排列，编号为候选编号。\n\n"
                + "直播标题：" + nz(title) + "\n候选片段（每行一个）：\n" + list;
        String out = llm.chatJson(prompt, 60);
        if (out == null) return false;
        try {
            JsonNode arr = findArray(MAPPER.readTree(out));
            if (arr == null || !arr.isArray() || arr.isEmpty()) return false;
            Map<Integer, String> reasonByIndex = new LinkedHashMap<>();
            List<Window> ordered = new ArrayList<>();
            for (JsonNode n : arr) {
                int index = n.path("index").asInt(-1);
                if (index < 0 || index >= picked.size() || reasonByIndex.containsKey(index)) continue;
                String reason = n.path("reason").asText("").replaceAll("[\\r\\n]+", " ").replaceAll("[\"“”「」]+", "").trim();
                if (reason.length() > 40) reason = reason.substring(0, 40);
                Window w = picked.get(index);
                w.llmReason = reason.isEmpty() ? null : reason;
                reasonByIndex.put(index, w.llmReason);
                ordered.add(w);
            }
            if (ordered.isEmpty()) return false;
            for (int i = 0; i < picked.size(); i++) {   // 模型漏掉的编号补到末尾，保证片段不丢
                if (!reasonByIndex.containsKey(i)) ordered.add(picked.get(i));
            }
            picked.clear();
            picked.addAll(ordered);
            log.info("本地大模型高光重排完成：{} 个候选已重排", picked.size());
            return true;
        } catch (Exception e) {
            log.warn("大模型重排解析失败，回退启发式: {} raw={}", e.toString(), truncate(out));
            return false;
        }
    }

    /** 从模型 JSON 输出里取出候选数组：兼容顶层数组，或对象包裹（如 Ollama 的 {"data":[...]} / {"items":[...]}） */
    private static JsonNode findArray(JsonNode root) {
        if (root == null) return null;
        if (root.isArray()) return root;
        if (root.isObject()) {
            java.util.Iterator<JsonNode> it = root.elements();
            while (it.hasNext()) {
                JsonNode v = it.next();
                if (v.isArray()) return v;
            }
        }
        return null;
    }

    /** 窗口 [start,end] 内高频弹幕词前 k 个（按频次降序，逗号连接） */
    private static String topWords(Window w, List<DanmakuEntry> dm, int k) {
        Map<String, Long> freq = new LinkedHashMap<>();
        for (DanmakuEntry d : dm) {
            if (d.relSec() >= w.start && d.relSec() <= w.end && d.text() != null && !d.text().isBlank()) {
                freq.merge(d.text().trim(), 1L, Long::sum);
            }
        }
        return freq.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(k)
                .map(e -> e.getKey().length() > 12 ? e.getKey().substring(0, 12) : e.getKey())
                .reduce((a, b) -> a + "、" + b)
                .orElse("");
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    // ---------- 工具 ----------

    /**
     * 会话可用的分析源：最终文件优先；它还不存在时（录制被强杀、遗留分片没合并成功）退到最后一段分段。
     * 退到分段意味着只分析那一段，日志里写清楚——总比整条素材对分析"隐形"、直接返回空片段好。
     */
    private static File resolveSource(RecordingSession session) {
        File playable = SessionFiles.playable(session.getFilePath());
        if (playable == null) return null;
        if (!playable.getAbsolutePath().equals(new File(session.getFilePath()).getAbsolutePath())) {
            log.warn("真实分析：会话 {} 的最终文件缺失，改用遗留分段 {}", session.getId(), playable);
        }
        return playable;
    }

    /** 分析超时随文件长度伸缩：至少 120s，最多 15 分钟 */
    private static long timeoutSec(double duration) {
        return Math.max(120, Math.min(900, (long) (duration * 2)));
    }

    /** 全量流式消费 ffmpeg 输出（ebur128 每 100ms 一行，长文件可达数十万行，不能只留尾部） */
    private int runStreaming(List<String> cmd, long timeoutSec, Consumer<String> onLine) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = FfmpegSupport.startOwned(pb);
            final Process fp = p;
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(fp.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        onLine.accept(line);
                    }
                } catch (Exception ignored) {
                }
            }, "real-analyze-out");
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("分析命令超时(>{}s): {}", timeoutSec, String.join(" ", cmd));
                return -1;
            }
            reader.join(5000);
            return p.exitValue();
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("分析命令执行异常 {}: {}", String.join(" ", cmd), e.toString());
            return -1;
        } finally {
            FfmpegSupport.finish(p);
        }
    }
}
