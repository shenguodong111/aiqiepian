package com.aiqiepian.service.impl;

import com.aiqiepian.entity.AppSetting;
import com.aiqiepian.mapper.AppSettingMapper;
import com.aiqiepian.mapper.ClipMapper;
import com.aiqiepian.mapper.LiveRoomMapper;
import com.aiqiepian.mapper.PipelineJobMapper;
import com.aiqiepian.mapper.PublishTaskMapper;
import com.aiqiepian.mapper.RecordingSessionMapper;
import com.aiqiepian.mapper.ReviewRecordMapper;
import com.aiqiepian.mapper.WorkMapper;
import com.aiqiepian.service.SettingsService;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * app_setting KV 存储：value 列存 JSON 标量字符串（与文档 §5 "JSON 值" 一致）。
 * 默认值与 mock-server db.settings 完全一致；启动时若表为空则播种。
 */
@Service
@RequiredArgsConstructor
public class SettingsServiceImpl implements SettingsService, ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SettingsServiceImpl.class);

    /** 非设置项的内部 KV 键（不出现在 GET /settings 响应中） */
    public static final String KEY_PUBLISH_ACCOUNT = "publish_account";

    /** M3 敏感设置（Cookie 三件套 + 续期令牌）：GET 返回时掩码，PUT 收到掩码值不覆盖真实值；配置导出时整体剔除 */
    public static final Set<String> SENSITIVE_KEYS = Set.of("bili_sessdata", "bili_jct", "bili_uid",
            "bili_browser_cookie", "bili_refresh_token");

    /** 有序默认设置，键与 server.mjs db.settings 一一对应 */
    private static final Map<String, Object> DEFAULTS = buildDefaults();

    private final AppSettingMapper appSettingMapper;
    private final ObjectMapper objectMapper;
    private final LiveRoomMapper liveRoomMapper;
    private final RecordingSessionMapper recordingSessionMapper;
    private final ClipMapper clipMapper;
    private final WorkMapper workMapper;
    private final ReviewRecordMapper reviewRecordMapper;
    private final PublishTaskMapper publishTaskMapper;
    private final PipelineJobMapper pipelineJobMapper;

    /** 轻量缓存，写设置时失效 */
    private final Map<String, String> cache = new ConcurrentHashMap<>();
    private volatile boolean cacheLoaded = false;

    /** 引擎模式以 application.yml / 启动参数为准（优先于 app_setting 中的展示键 engine_mode） */
    @Value("${engine.mode:mock}")
    private String engineMode;

    private static Map<String, Object> buildDefaults() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("auto_run", true);
        m.put("monitor_interval_sec", 10);
        m.put("max_concurrent_record", 3);
        m.put("max_concurrent_analyze", 2);
        m.put("max_concurrent_render", 2);
        m.put("max_concurrent_heavy", 2);
        m.put("max_retry", 3);
        m.put("auto_pass_score", 85);
        m.put("auto_reject_score", 70);
        m.put("auto_work_min_score", 70);
        // ---- 高光集锦自动成片（engine.mode=real 生效）：整录分析后自动选段拼成一支 ≤10-20min 成片 ----
        m.put("reel_enabled", true);
        // ---- 轮播/重复内容去重（engine.mode=real 生效）：片段内容指纹比对，循环重播的同一段只剪一次 ----
        m.put("clip_dedup_enabled", true);
        // ---- 击杀锚点选段（engine.mode=real 生效）：先找"这一刻发生了击杀"（弹幕用词/口播用词/响度突增），
        //      再在锚点前后各留几秒开剪；关掉则退回"全片滑窗挑最吵最话痨的段落"（实测会漏掉大部分击杀）----
        m.put("anchor_select", true);
        // 内置击杀词表之外补充的词（逗号或竖线分隔），换个游戏黑话不一样时用
        m.put("kill_words", "");
        m.put("sensitive_words", "");
        m.put("manual_on_uncertain", true);
        m.put("auto_publish", true);
        // ---- 发布前是否必须人工审片：true=每支作品都要人点「通过并发布」（默认，稳妥）；
        //      false=机审 AUTO_PASS 的作品直接入队发布，整条链路无人值守跑到底 ----
        m.put("review_before_publish", true);
        m.put("media_dir", "./media");
        m.put("keep_days", 30);
        m.put("ai_mode", "mock");
        m.put("ai_local_url", "http://localhost:11434");
        m.put("ai_local_model", "qwen2.5:3b");
        // ---- 画面高光增强（本机多模态模型抽帧判读，engine.mode=real 生效）----
        // 默认关：一个候选窗口要问模型 8–15 秒，开与不开选段结果差别要拿真实录制量过一次才敢默认打开
        m.put("analyze_vision", true);
        m.put("ai_vision_model", "qwen3-vl:4b");
        // ---- 本地语音 ASR 字幕（faster-whisper，engine.mode=real 生效）----
        m.put("asr_enabled", true);
        // 留空 = AsrClient 逐个探测 PATH 上的 python/py；换机器不需要改这里
        m.put("asr_python", "");
        m.put("asr_model", "small");
        m.put("asr_language", "zh");
        m.put("asr_device", "cpu");
        m.put("asr_compute", "int8");
        // 额外热词（主播名/英雄名/黑话），逗号分隔；房间名与主播名会自动带上，这里只填补充词
        m.put("asr_hotwords", "");
        // ---- 斗鱼弹幕采集旁路（scripts/douyu-danmu.py，engine.mode=real 生效）----
        // 留空 = 依次探测 danmu_python → asr_python → PATH 上的 python/py；判定标准是能 import websocket
        m.put("danmu_python", "");
        m.put("publish_default_tags", "直播切片,AI剪辑");
        m.put("publish_desc_template", "{房间} {日期} 的精彩瞬间，由 AI 切片自动生成。");
        m.put("engine_mode", "mock");
        m.put("max_record_minutes", 240);
        // ---- M3 真实发布引擎（engine.mode=real，Cookie 方案）----
        m.put("bili_sessdata", "");
        m.put("bili_jct", "");
        m.put("bili_uid", "");
        m.put("bili_browser_cookie", "");
        m.put("publish_tid", 234);
        // 稿件可见范围：private=仅自己可见（默认，M3 起的安全策略）/ public=公开（发出去全站可见）
        m.put("publish_visibility", "private");
        m.put("publish_cover_url", "");
        return m;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (appSettingMapper.selectCount(null) == 0) {
            DEFAULTS.forEach(this::setValue);
            log.info("app_setting 为空，已播种 {} 项默认设置", DEFAULTS.size());
        }
    }

    @Override
    public Map<String, Object> getAll() {
        Map<String, String> raw = loadRaw();
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : DEFAULTS.keySet()) {
            result.put(key, parse(raw.getOrDefault(key, null), DEFAULTS.get(key)));
        }
        for (Map.Entry<String, String> e : raw.entrySet()) {
            if (DEFAULTS.containsKey(e.getKey()) || KEY_PUBLISH_ACCOUNT.equals(e.getKey())) continue;
            result.put(e.getKey(), parse(e.getValue(), null));
        }
        // engine_mode 展示值以 application.yml / 启动参数中的 engine.mode 为准（优先于 DB）
        result.put("engine_mode", engineMode);
        // 敏感键（Cookie）对外只回掩码值
        for (String key : SENSITIVE_KEYS) {
            if (result.containsKey(key)) result.put(key, mask(String.valueOf(result.get(key))));
        }
        return result;
    }

    @Override
    public Map<String, Object> updateAll(Map<String, Object> patch) {
        if (patch != null) patch.forEach((k, v) -> {
            if (SENSITIVE_KEYS.contains(k) && isMaskedValue(v)) {
                // 前端回填的掩码值（含 '*'）：保持原值，不覆盖真实 Cookie
                return;
            }
            setValue(k, v);
        });
        return getAll();
    }

    /** 判断是否为掩码值（GET 回显后被前端原样 PUT 回来） */
    private static boolean isMaskedValue(Object v) {
        return v instanceof String s && s.contains("*");
    }

    /** 掩码：只留前后 4 位 */
    public static String mask(String v) {
        if (v == null || v.isEmpty() || "null".equals(v)) return "";
        if (v.length() <= 8) return "********";
        return v.substring(0, 4) + "****" + v.substring(v.length() - 4);
    }

    @Override
    public boolean getBool(String key, boolean def) {
        Object v = rawValue(key);
        return v instanceof Boolean b ? b : (v == null ? def : Boolean.parseBoolean(String.valueOf(v)));
    }

    @Override
    public int getInt(String key, int def) {
        Object v = rawValue(key);
        return v instanceof Number n ? n.intValue() : def;
    }

    @Override
    public String getStr(String key, String def) {
        Object v = rawValue(key);
        return v == null ? def : String.valueOf(v);
    }

    /** 内部读取：取未掩码的原始值（getAll 会脱敏，内部消费方必须走这里） */
    private Object rawValue(String key) {
        return parse(loadRaw().get(key), DEFAULTS.get(key));
    }

    @Override
    public void setValue(String key, Object value) {
        try {
            putRaw(key, objectMapper.writeValueAsString(value));
        } catch (Exception e) {
            throw new IllegalArgumentException("设置值序列化失败: " + key, e);
        }
    }

    @Override
    public void setJson(String key, Object value) {
        setValue(key, value);
    }

    @Override
    public <T> T getJson(String key, Class<T> type) {
        String raw = loadRaw().get(key);
        if (raw == null) return null;
        try {
            return objectMapper.readValue(raw, type);
        } catch (Exception e) {
            log.warn("设置值反序列化失败 key={}", key, e);
            return null;
        }
    }

    @Override
    public void remove(String key) {
        cacheLoaded = false;
        cache.remove(key);
        appSettingMapper.deleteById(key);
    }

    @Override
    public void resetDemoData() {
        List<BaseMapper<?>> mappers = new ArrayList<>();
        mappers.add(pipelineJobMapper);
        mappers.add(publishTaskMapper);
        mappers.add(reviewRecordMapper);
        mappers.add(workMapper);
        mappers.add(clipMapper);
        mappers.add(recordingSessionMapper);
        mappers.add(liveRoomMapper);
        for (BaseMapper<?> m : mappers) {
            m.delete(null);
        }
        remove(KEY_PUBLISH_ACCOUNT);
        log.info("演示数据已重置（保留设置）");
    }

    // ---------- 内部 ----------

    private void putRaw(String key, String jsonValue) {
        cacheLoaded = false;
        cache.remove(key);
        AppSetting existing = appSettingMapper.selectById(key);
        AppSetting s = new AppSetting();
        s.setKey(key);
        s.setValue(jsonValue);
        if (existing == null) {
            appSettingMapper.insert(s);
        } else {
            appSettingMapper.updateById(s);
        }
    }

    private Map<String, String> loadRaw() {
        if (!cacheLoaded) {
            Map<String, String> fresh = new ConcurrentHashMap<>();
            for (AppSetting s : appSettingMapper.selectList(null)) {
                fresh.put(s.getKey(), s.getValue());
            }
            cache.keySet().retainAll(fresh.keySet());
            cache.putAll(fresh);
            cacheLoaded = true;
        }
        return cache;
    }

    private Object parse(String raw, Object fallback) {
        if (raw == null) return fallback;
        try {
            return objectMapper.readValue(raw, Object.class);
        } catch (Exception e) {
            return raw;
        }
    }
}
