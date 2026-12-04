package com.aiqiepian.service.impl;

import com.aiqiepian.common.PageResult;
import com.aiqiepian.common.SessionFiles;
import com.aiqiepian.entity.Clip;
import com.aiqiepian.entity.CoverAsset;
import com.aiqiepian.entity.PublishTask;
import com.aiqiepian.entity.RecordingSession;
import com.aiqiepian.entity.ReviewRecord;
import com.aiqiepian.entity.Work;
import com.aiqiepian.mapper.ClipMapper;
import com.aiqiepian.mapper.CoverAssetMapper;
import com.aiqiepian.mapper.PublishTaskMapper;
import com.aiqiepian.mapper.RecordingSessionMapper;
import com.aiqiepian.mapper.ReviewRecordMapper;
import com.aiqiepian.mapper.WorkMapper;
import com.aiqiepian.service.ClipService;
import com.aiqiepian.service.MediaService;
import com.aiqiepian.service.SettingsService;
import com.aiqiepian.service.WorkService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class MediaServiceImpl implements MediaService {

    private static final Logger log = LoggerFactory.getLogger(MediaServiceImpl.class);

    /**
     * 已经进入人工流程的作品状态：这些成片是人挑出来等着发（或在 B 站上已发）的，
     * 任何"清理/精简"类批量操作都不许碰——一次清理把待发稿抹掉，损失的是已经花掉的人力。
     */
    private static final Set<String> IN_HUMAN_FLOW = Set.of("PENDING_REVIEW", "APPROVED", "PUBLISHING", "PUBLISHED");

    /**
     * 还回得去渲染台的作品状态：这些成片点「保存并重剪」要重新读原始录像。
     * 清理原始录制时它们是唯一真正的代价——成片本身不受影响，只是不能再改标题重烧、不能重选段落。
     */
    private static final Set<String> RE_EDITABLE = Set.of("PENDING_REVIEW", "APPROVED", "PUBLISHING");

    private final RecordingSessionMapper sessionMapper;
    private final WorkMapper workMapper;
    private final ClipMapper clipMapper;
    private final CoverAssetMapper coverAssetMapper;
    private final ReviewRecordMapper reviewRecordMapper;
    private final PublishTaskMapper publishTaskMapper;
    private final SettingsService settings;
    private final WorkService workService;
    private final ClipService clipService;

    private static final class Ref {
        final String type;
        final long id;
        Ref(String type, long id) { this.type = type; this.id = id; }
    }

    @Override
    public PageResult<Map<String, Object>> list(String category, Integer page, Integer size) {
        return PageResult.of(rows(category), page, size);
    }

    @Override
    public List<Long> visibleIds(String category) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> row : rows(category)) {
            if (row.get("ref") instanceof Map<?, ?> ref && ref.get("id") instanceof Number n) ids.add(n.longValue());
        }
        return ids;
    }

    /** 素材库某分类「磁盘上真实存在」的全部行（未分页）——界面分页只影响显示，不影响清理/删除范围 */
    private List<Map<String, Object>> rows(String category) {
        String dir = settings.getStr("media_dir", "./media");
        List<Map<String, Object>> list = new ArrayList<>();
        String cat = category == null || category.isEmpty() ? "recordings" : category;
        switch (cat) {
            case "recordings" -> {
                for (RecordingSession s : sessionMapper.selectList(
                        Wrappers.<RecordingSession>lambdaQuery().orderByDesc(RecordingSession::getId))) {
                    File f = existing(s.getFilePath());
                    if (f != null) list.add(entry(f, s.getStartedAt(), new Ref("session", s.getId())));
                }
            }
            case "clips" -> {
                Map<Long, Work> byClip = worksByClipId();
                for (Clip c : clipMapper.selectList(
                        Wrappers.<Clip>lambdaQuery().orderByDesc(Clip::getId))) {
                    Work w = c.getId() == null ? null : byClip.get(c.getId());
                    File own = w == null ? null : existing(w.getOutputPath());
                    File f = own != null ? own : clipPlayable(c, byClip);
                    if (f == null) continue;
                    // 片段本身不在磁盘上落独立文件（一条 60s 原画就是一两百 MB，整库要翻出几十 GB），
                    // 播的是它的成片；没有成片时回落到所属会话的原始录制。过去这里把那个原始录制的
                    // 文件名和大小原样抄成一行，于是同一场录制出现 N 行"一模一样的 953 MB 片段"，
                    // 看着就是重复文件。现在按片段自身命名，大小也不冒领整场录制。
                    list.add(clipEntry(c, f, own));
                }
            }
            case "subtitles" -> {
                for (Work w : workMapper.selectList(Wrappers.<Work>lambdaQuery().orderByAsc(Work::getId))) {
                    if (!Boolean.TRUE.equals(w.getSubtitleEnabled())) continue;
                    File f = existing(dir + "/subtitles/work_" + w.getId() + ".srt");
                    if (f != null) list.add(entry(f, w.getCreatedAt(), new Ref("work", w.getId())));
                }
            }
            case "covers" -> {
                for (Work w : workMapper.selectList(Wrappers.<Work>lambdaQuery().orderByAsc(Work::getId))) {
                    File f = existing(w.getCoverPath());
                    if (f != null) list.add(entry(f, w.getCreatedAt(), new Ref("work", w.getId())));
                }
            }
            case "works" -> {
                for (Work w : workMapper.selectList(Wrappers.<Work>lambdaQuery().orderByDesc(Work::getId))) {
                    File f = existing(w.getOutputPath());
                    if (f != null) list.add(entry(f, w.getUpdatedAt(), new Ref("work", w.getId())));
                }
            }
            default -> { }
        }
        return list;
    }

    @Override
    public Map<String, Object> deleteSelected(String category, List<Long> ids, boolean force) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (ids == null || ids.isEmpty()) {
            out.put("removed", 0); out.put("freed_bytes", 0L); out.put("skipped_published", 0);
            return out;
        }
        String cat = category == null ? "" : category;
        switch (cat) {
            case "clips" -> {
                Map<String, Object> r = clipService.batchDelete(ids, force, true);
                out.put("removed", num(r.get("removed_clips")));
                out.put("removed_works", num(r.get("removed_works")));
                out.put("freed_bytes", num(r.get("freed_bytes")));
                out.put("skipped_published", num(r.get("skipped_published")));
            }
            case "works" -> {
                Map<String, Object> r = workService.batchDelete(ids, force, true);
                out.put("removed", num(r.get("removed_works")));
                out.put("freed_bytes", num(r.get("freed_bytes")));
                out.put("skipped_published", num(r.get("skipped_published")));
            }
            case "recordings" -> {
                int removed = 0; long freed = 0; int skippedPub = 0;
                long removedClips = 0, removedWorks = 0;
                for (Long sid : ids) {
                    RecordingSession s = sessionMapper.selectById(sid);
                    if (s == null) continue;
                    if (force) {
                        // 显式强制：才连带删除该会话的片段（及其作品/审核/发布记录）并抹掉会话行
                        List<Long> clipIds = new ArrayList<>();
                        for (Clip c : clipMapper.selectList(Wrappers.<Clip>lambdaQuery().eq(Clip::getSessionId, sid))) {
                            if (c.getId() != null) clipIds.add(c.getId());
                        }
                        if (!clipIds.isEmpty()) {
                            Map<String, Object> cr = clipService.batchDelete(clipIds, true, true);
                            freed += num(cr.get("freed_bytes"));
                            removedClips += num(cr.get("removed_clips"));
                            removedWorks += num(cr.get("removed_works"));
                            skippedPub += (int) num(cr.get("skipped_published"));
                        }
                    }
                    File f = existing(s.getFilePath());
                    if (f != null && deleteNow(f)) freed += f.length();
                    long remaining = clipMapper.selectCount(Wrappers.<Clip>lambdaQuery().eq(Clip::getSessionId, sid));
                    if (force && remaining == 0) {
                        sessionMapper.deleteById(sid);   // 会话及其全部下游记录彻底消失
                        // 弹幕采集文件与分析同生命周期：会话行没了还留着，就是永远没人读的磁盘残留
                        for (File dm : SessionFiles.danmakuFilesOf(
                                new File(settings.getStr("media_dir", "./media")), sid)) {
                            if (deleteNow(dm)) freed += dm.length();
                        }
                    } else {
                        // 默认路径（含 force 但仍有片段留存）：保留会话行与片段，仅解除原始文件引用
                        sessionMapper.update(null, Wrappers.<RecordingSession>lambdaUpdate()
                                .set(RecordingSession::getFilePath, null)
                                .set(RecordingSession::getFileSizeBytes, 0L)
                                .eq(RecordingSession::getId, sid));
                    }
                    removed++;
                }
                out.put("removed", removed); out.put("freed_bytes", freed); out.put("skipped_published", skippedPub);
                out.put("removed_clips", removedClips); out.put("removed_works", removedWorks);
                out.put("cascaded", force);
            }
            case "subtitles" -> {
                String dir = settings.getStr("media_dir", "./media");
                int removed = 0; long freed = 0;
                for (Long wid : ids) {
                    File f = existing(dir + "/subtitles/work_" + wid + ".srt");
                    if (f != null) { freed += f.length(); if (f.delete()) removed++; }
                }
                out.put("removed", removed); out.put("freed_bytes", freed); out.put("skipped_published", 0);
            }
            case "covers" -> {
                int removed = 0; long freed = 0;
                for (Long wid : ids) {
                    Work w = workMapper.selectById(wid);
                    if (w == null) continue;
                    File f = existing(w.getCoverPath());
                    if (f != null) {
                        freed += f.length();
                        if (f.delete()) {
                            removed++;
                            workMapper.update(null, Wrappers.<Work>lambdaUpdate()
                                    .set(Work::getCoverPath, null).eq(Work::getId, wid));
                        }
                    }
                }
                out.put("removed", removed); out.put("freed_bytes", freed); out.put("skipped_published", 0);
            }
            default -> {
                out.put("removed", 0); out.put("freed_bytes", 0L); out.put("skipped_published", 0);
            }
        }
        // 审计：素材库的批量删除是本项目影响面最大的操作（一次勾选可以连带抹掉整场录像的
        // 片段与成片），过去删完什么都不留，出问题时完全无法归因。这里把类别、条数、ID 范围、
        // 是否强制、回收字节全部落 INFO 日志。
        log.info("审计删除[素材库] 类别={} 勾选={} 项 force={} 影响ID范围={}..{} -> 删除={} 连带片段={} 连带作品={} 跳过已发布={} 回收={}",
                cat, ids.size(), force, ids.stream().mapToLong(Long::longValue).min().orElse(0),
                ids.stream().mapToLong(Long::longValue).max().orElse(0),
                num(out.get("removed")), num(out.get("removed_clips")), num(out.get("removed_works")),
                num(out.get("skipped_published")), humanBytes(num(out.get("freed_bytes"))));
        return out;
    }

    /**
     * 删除影响预览：把"勾 N 项"实际会连带删除多少片段/作品/会话先算出来给界面看。
     * 素材库各分类的行看起来都只是"一个文件"，但 recordings 行在 force 下会级联整场下游数据，
     * 界面不预告就会出现"我只是想清磁盘，结果作品全没了"。
     */
    @Override
    public Map<String, Object> deleteImpact(String category, List<Long> ids) {
        Map<String, Object> out = new LinkedHashMap<>();
        int sessions = 0, clips = 0, works = 0, published = 0;
        long bytes = 0;
        String cat = category == null ? "" : category;
        if (ids != null) {
            switch (cat) {
                case "recordings" -> {
                    for (Long sid : ids) {
                        RecordingSession s = sessionMapper.selectById(sid);
                        if (s == null) continue;
                        sessions++;
                        File f = existing(s.getFilePath());
                        if (f != null) bytes += f.length();
                        for (Clip c : clipMapper.selectList(Wrappers.<Clip>lambdaQuery().eq(Clip::getSessionId, sid))) {
                            clips++;
                            for (Work w : workMapper.selectList(Wrappers.<Work>lambdaQuery().eq(Work::getClipId, c.getId()))) {
                                works++;
                                if ("PUBLISHED".equals(w.getStatus())) published++;
                            }
                        }
                    }
                }
                case "clips" -> {
                    for (Long cid : ids) {
                        Clip c = clipMapper.selectById(cid);
                        if (c == null) continue;
                        clips++;
                        for (Work w : workMapper.selectList(Wrappers.<Work>lambdaQuery().eq(Work::getClipId, cid))) {
                            works++;
                            if ("PUBLISHED".equals(w.getStatus())) published++;
                        }
                    }
                }
                case "works" -> {
                    for (Long wid : ids) {
                        Work w = workMapper.selectById(wid);
                        if (w == null) continue;
                        works++;
                        File f = existing(w.getOutputPath());
                        if (f != null) bytes += f.length();
                        if ("PUBLISHED".equals(w.getStatus())) published++;
                    }
                }
                default -> { }
            }
        }
        out.put("category", cat);
        out.put("sessions", sessions);
        out.put("clips", clips);
        out.put("works", works);
        out.put("published_works", published);
        out.put("bytes", bytes);
        return out;
    }

    private static long num(Object v) {
        return v instanceof Number n ? n.longValue() : 0;
    }

    /** 日志里的字节数：按量级自适应单位，删 4KB 却显示"回收=0 MB"会让人以为什么都没删 */
    private static String humanBytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1048576) return String.format("%.1f KB", b / 1024.0);
        if (b < 1073741824L) return String.format("%.1f MB", b / 1048576.0);
        return String.format("%.2f GB", b / 1073741824.0);
    }

    @Override
    public Map<String, Object> stats() {
        long rec = 0, works = 0, covers = 0, subs = 0;
        for (RecordingSession s : sessionMapper.selectList(null)) {
            File f = existing(s.getFilePath());
            if (f != null) rec += f.length();
        }
        String dir = settings.getStr("media_dir", "./media");
        for (Work w : workMapper.selectList(null)) {
            File o = existing(w.getOutputPath());
            if (o != null) works += o.length();
            File c = existing(w.getCoverPath());
            if (c != null) covers += c.length();
            File srt = existing(dir + "/subtitles/work_" + w.getId() + ".srt");
            if (srt != null) subs += srt.length();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("recordings_bytes", rec);
        m.put("works_bytes", works);
        m.put("subtitles_bytes", subs);
        m.put("covers_bytes", covers);
        m.put("total_bytes", rec + works + covers + subs);
        return m;
    }

    @Override
    public File resolveStream(String type, long id) {
        if (type == null) return null;
        switch (type) {
            case "session" -> {
                RecordingSession s = sessionMapper.selectById(id);
                // 录制中的会话最终文件还没生成（只有 .segNNN.mp4），回退到最新分段才能边录边看
                return s == null ? null : SessionFiles.playable(s.getFilePath());
            }
            case "work" -> {
                Work w = workMapper.selectById(id);
                return w == null ? null : existing(w.getOutputPath());
            }
            case "cover" -> {
                Work w = workMapper.selectById(id);
                return w == null ? null : existing(w.getCoverPath());
            }
            case "asset" -> {
                CoverAsset a = coverAssetMapper.selectById(id);
                return a == null ? null : existing(a.getFilePath());
            }
            case "clip" -> {
                Clip c = clipMapper.selectById(id);
                if (c == null) return null;
                return clipPlayable(c, worksByClipId());
            }
            default -> {
                return null;
            }
        }
    }

    /** 片段可播文件：优先其成片（work.output），无成片则回落所属会话的原始录制 */
    private File clipPlayable(Clip c, Map<Long, Work> byClip) {
        Work w = c.getId() == null ? null : byClip.get(c.getId());
        if (w != null) {
            File out = existing(w.getOutputPath());
            if (out != null) return out;
        }
        if (c.getSessionId() != null) {
            RecordingSession s = sessionMapper.selectById(c.getSessionId());
            if (s != null) return existing(s.getFilePath());
        }
        return null;
    }

    private Map<Long, Work> worksByClipId() {
        Map<Long, Work> m = new HashMap<>();
        for (Work w : workMapper.selectList(Wrappers.<Work>lambdaQuery().isNotNull(Work::getClipId))) {
            if (w.getClipId() != null) m.putIfAbsent(w.getClipId(), w);
        }
        return m;
    }

    /**
     * 清理「已剪辑完的原始录制」（取代需求文档 P8-03 的"仅已发布"口径）。
     *
     * <p>判定：这场录像派生出的作品里，至少有一支的成片文件已经在磁盘上产出 → 原始 mp4 就没用了。
     * 过去只认 PUBLISHED，而绝大多数作品停在待审片，于是素材库 36 个文件点一次按钮一个都没回收。
     * 这里全表扫描，与界面分页无关；删的是磁盘文件并解除会话行的文件引用，
     * 会话、片段、成片、审核与发布记录全部保留（录像列表还在，只是没有源文件）。
     */
    @Override
    public Map<String, Object> cleanup(boolean dryRun) {
        Map<Long, Long> sessionOfClip = new HashMap<>();
        for (Clip c : clipMapper.selectList(null)) {
            if (c.getId() != null && c.getSessionId() != null) sessionOfClip.put(c.getId(), c.getSessionId());
        }
        // 会话 → 已产出的成片数 / 还能重剪的作品数（待审片、待发布、上传中：点「保存并重剪」要用原始录像）
        Set<Long> clippedSessions = new HashSet<>();
        Map<Long, Integer> reEditable = new HashMap<>();
        for (Work w : workMapper.selectList(null)) {
            if (existing(w.getOutputPath()) == null) continue;
            Long sid = w.getClipId() == null ? null : sessionOfClip.get(w.getClipId());
            if (sid == null) continue;
            clippedSessions.add(sid);
            if (RE_EDITABLE.contains(w.getStatus())) reEditable.merge(sid, 1, Integer::sum);
        }

        int hits = 0, removed = 0, keptUnclipped = 0, keptRecording = 0, lockedWorks = 0;
        long freed = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        for (RecordingSession s : sessionMapper.selectList(
                Wrappers.<RecordingSession>lambdaQuery().orderByDesc(RecordingSession::getId))) {
            File f = existing(s.getFilePath());
            if (f == null) continue;
            if (!"FINISHED".equals(s.getStatus())) { keptRecording++; continue; }   // 还在录/未收尾的不碰
            if (!clippedSessions.contains(s.getId())) { keptUnclipped++; continue; } // 还没剪出成片 → 留着
            long len = f.length();
            hits++;
            freed += len;
            lockedWorks += reEditable.getOrDefault(s.getId(), 0);
            if (items.size() < 8) items.add(entry(f, s.getStartedAt(), new Ref("session", s.getId()))); // 删完就读不到体积了，先留档
            if (dryRun) continue;
            if (!deleteNow(f)) continue;   // 被占用没删掉：留着引用，下次还能看见它
            sessionMapper.update(null, Wrappers.<RecordingSession>lambdaUpdate()
                    .set(RecordingSession::getFilePath, null)
                    .set(RecordingSession::getFileSizeBytes, 0L)
                    .eq(RecordingSession::getId, s.getId()));
            // 弹幕 jsonl 故意保留：会话行与片段还在，它是「弹幕统计」列和重新分析的唯一依据，且整库才 1MB
            removed++;
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("scope", "clipped_recordings");
        m.put("dry_run", dryRun);
        m.put("candidates", hits);
        m.put("removed_sessions", removed);
        m.put("freed_bytes", freed);
        m.put("kept_unclipped", keptUnclipped);
        m.put("kept_recording", keptRecording);
        m.put("locked_works", lockedWorks);
        m.put("items", items);
        log.info("审计清理[已剪辑完的原始录制] {} 场命中，回收={}（待审可重剪作品 {} 支）；保留：未出片 {} 场、录制中 {} 场；执行={} 实清={} 场",
                hits, humanBytes(freed), lockedWorks, keptUnclipped, keptRecording, !dryRun, removed);
        return m;
    }

    /**
     * 一键清理冗余：每会话仅保留评分最高的前 keepPerSession 个片段，多余片段连同其作品/审核/发布记录/磁盘文件删除；
     * 可选 purge 扫描 media 目录删除数据库不再引用的孤儿文件。已发布(PUBLISHED)作品与其文件一律保留；房间/会话记录不删。
     */
    @Override
    public Map<String, Object> cleanupRedundant(Integer keepPerSession, boolean deleteFiles, boolean purgeOrphans) {
        int keep = keepPerSession == null || keepPerSession < 1 ? 3 : keepPerSession;
        int removedClips = 0, removedWorks = 0, skippedPub = 0, orphans = 0, protectedWorks = 0;
        long freed = 0;

        for (RecordingSession s : sessionMapper.selectList(null)) {
            List<Clip> clips = clipMapper.selectList(Wrappers.<Clip>lambdaQuery()
                    .eq(Clip::getSessionId, s.getId())
                    .orderByDesc(Clip::getScore).orderByAsc(Clip::getId));
            for (int i = keep; i < clips.size(); i++) {
                Clip c = clips.get(i);
                boolean protectClip = false;
                for (Work w : workMapper.selectList(Wrappers.<Work>lambdaQuery().eq(Work::getClipId, c.getId()))) {
                    if ("PUBLISHED".equals(w.getStatus())) { skippedPub++; protectClip = true; continue; } // 已发布不动
                    // 进入过人工流程（待审片/已批准/上传中/上传失败待重试）的作品都是用户还在用的东西，
                    // 清理冗余只该动"还没人看过"的草稿，否则一次清理就把人挑好待发的成片抹掉了
                    if (IN_HUMAN_FLOW.contains(w.getStatus())) { protectedWorks++; protectClip = true; continue; }
                    if (deleteFiles) freed += deleteIfPresent(w.getOutputPath()) + deleteIfPresent(w.getCoverPath());
                    reviewRecordMapper.delete(Wrappers.<ReviewRecord>lambdaQuery().eq(ReviewRecord::getWorkId, w.getId()));
                    publishTaskMapper.delete(Wrappers.<PublishTask>lambdaQuery().eq(PublishTask::getWorkId, w.getId()));
                    workMapper.deleteById(w.getId());
                    removedWorks++;
                }
                if (protectClip) continue;   // 有作品被保护 → 片段也留着，别让稿件失去本地来源
                if (deleteFiles) freed += deleteIfPresent(c.getFilePath());
                clipMapper.deleteById(c.getId());
                removedClips++;
            }
        }

        if (purgeOrphans) {
            Set<String> ref = new HashSet<>();
            for (RecordingSession s : sessionMapper.selectList(null)) addRef(ref, s.getFilePath());
            for (Work w : workMapper.selectList(null)) {
                addRef(ref, w.getOutputPath());
                addRef(ref, w.getCoverPath());
                addRef(ref, w.getCoverImage());
            }
            String dir = settings.getStr("media_dir", "./media");
            for (String sub : new String[]{"recordings", "works", "covers", "clips", "subtitles"}) {
                File[] fs = new File(dir, sub).listFiles();
                if (fs == null) continue;
                for (File f : fs) {
                    // covers/assets、covers/manual 是封面素材子目录，由 cover_asset 表自己管生命周期
                    if (!f.isFile()) continue;
                    if (ref.contains(canonical(f.getAbsolutePath()))) continue;
                    long len = f.length();
                    if (!deleteFiles) { orphans++; continue; }
                    if (f.delete()) { orphans++; freed += len; }
                }
            }
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("keep_per_session", keep);
        m.put("removed_clips", removedClips);
        m.put("removed_works", removedWorks);
        m.put("removed_orphans", orphans);
        m.put("skipped_published", skippedPub);
        m.put("protected_works", protectedWorks);
        m.put("freed_bytes", freed);
        m.put("delete_files", deleteFiles);
        m.put("purge_orphans", purgeOrphans);
        log.info("审计删除[一键清理冗余] 每会话保留={} 删片段={} 删作品={} 保护人工流程中的作品={} 跳过已发布={} " +
                        "清孤儿文件={} 连文件删除={} 回收={}",
                keep, removedClips, removedWorks, protectedWorks, skippedPub, orphans, deleteFiles, humanBytes(freed));
        return m;
    }

    /** 路径存在且为普通文件则返回，否则 null */
    private static File existing(String path) {
        if (path == null || path.isBlank()) return null;
        File f = new File(path);
        return f.isFile() ? f : null;
    }

    /**
     * 立刻删文件；删不掉（还被在跑的 ffmpeg / 浏览器占着）就挂 deleteOnExit 并记一条 WARN。
     *
     * <p>光靠 deleteOnExit 不够：一键停止走的是 halt()，不会执行这些登记，文件就悄悄留在盘上，
     * 而引用它的那一行数据库记录已经没了——界面上再也看不见它（实测漏掉一个 254MB 的录制文件）。
     * 所以这里把"没删掉"说出来，并指一条能扫孤儿文件的现成路径。
     */
    private static boolean deleteNow(File f) {
        if (f.delete()) return true;
        f.deleteOnExit();
        log.warn("文件正被占用，本次没删掉：{}（{} MB）。它已不被任何记录引用，"
                + "可到「设置 → 一键清理冗余」勾选清理孤儿文件，或停掉占用它的播放页后重试",
                f.getAbsolutePath(), f.length() / 1048576);
        return false;
    }

    private static long deleteIfPresent(String path) {
        File f = existing(path);
        if (f == null) return 0;
        long len = f.length();
        return deleteNow(f) ? len : 0;
    }

    private static void addRef(Set<String> set, String path) {
        if (path != null && !path.isBlank()) set.add(canonical(path));
    }

    /** 规范化路径（消除 Windows 的 `.\`、相对段），用于集合比对，避免误删仍被引用的文件 */
    private static String canonical(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (Exception e) {
            return new File(path).getAbsolutePath();
        }
    }
    /** 文件行结构：name/path/size_bytes/created_at/ref{type,id}（path 为绝对路径，本地可直接打开） */
    private static Map<String, Object> entry(File f, Object createdAt, Ref ref) {
        String p = f.getAbsolutePath().replace("\\.\\", "\\");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", basename(p));
        m.put("path", p);
        m.put("size_bytes", f.length());
        m.put("created_at", createdAt);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("type", ref.type);
        r.put("id", ref.id);
        m.put("ref", r);
        return m;
    }

    /**
     * 片段行：名字带自己的编号与时间区间（不再冒用整场录制的文件名），
     * 没有自己的成片时大小记 0 并注明是原录制上的一段引用——否则 N 条片段会被看成 N 个重复的大文件。
     */
    private static Map<String, Object> clipEntry(Clip c, File playable, File ownOutput) {
        String p = playable.getAbsolutePath().replace("\\.\\", "\\");
        Map<String, Object> m = new LinkedHashMap<>();
        boolean hasOwn = ownOutput != null;
        m.put("name", "片段#" + c.getId() + " · " + (c.getRoomName() == null ? "" : c.getRoomName() + " ")
                + clock(c.getStartSec()) + "–" + clock(c.getEndSec()) + (hasOwn ? "" : "（引用原录制）"));
        m.put("path", p);
        m.put("size_bytes", hasOwn ? playable.length() : 0L);
        m.put("created_at", c.getCreatedAt());
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("type", "clip");
        r.put("id", c.getId());
        m.put("ref", r);
        return m;
    }

    private static String clock(Integer sec) {
        int s = sec == null ? 0 : sec;
        return String.format("%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }

    private static String basename(String p) {
        int i = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
        return i < 0 ? p : p.substring(i + 1);
    }
}
