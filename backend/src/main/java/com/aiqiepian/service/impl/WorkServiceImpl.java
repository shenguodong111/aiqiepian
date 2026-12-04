package com.aiqiepian.service.impl;

import com.aiqiepian.common.BizException;
import com.aiqiepian.common.BodyUtils;
import com.aiqiepian.common.PageResult;
import com.aiqiepian.common.SegmentSpec;
import com.aiqiepian.common.SessionFiles;
import com.aiqiepian.engine.Renderer;
import com.aiqiepian.engine.model.PublishAccount;
import com.aiqiepian.engine.real.FfmpegSupport;
import com.aiqiepian.entity.Clip;
import com.aiqiepian.entity.RecordingSession;
import com.aiqiepian.entity.PublishTask;
import com.aiqiepian.entity.ReviewRecord;
import com.aiqiepian.entity.Work;
import com.aiqiepian.mapper.ClipMapper;
import com.aiqiepian.mapper.PublishTaskMapper;
import com.aiqiepian.mapper.RecordingSessionMapper;
import com.aiqiepian.mapper.ReviewRecordMapper;
import com.aiqiepian.mapper.WorkMapper;
import com.aiqiepian.service.CoverAssetService;
import com.aiqiepian.service.PipelineService;
import com.aiqiepian.service.PublishService;
import com.aiqiepian.service.SettingsService;
import com.aiqiepian.service.TitleGenerator;
import com.aiqiepian.service.WorkService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class WorkServiceImpl implements WorkService {

    private static final Logger log = LoggerFactory.getLogger(WorkServiceImpl.class);

    private final WorkMapper workMapper;
    private final ClipMapper clipMapper;
    private final RecordingSessionMapper sessionMapper;
    private final ReviewRecordMapper reviewRecordMapper;
    private final PublishTaskMapper publishTaskMapper;
    private final SettingsService settings;
    private final PipelineService pipeline;
    private final PublishService publishService;
    private final TitleGenerator titleGenerator;
    private final Renderer renderer;
    private final CoverAssetService coverAssetService;

    @Override
    public PageResult<Work> list(String status, Integer page, Integer size) {
        var q = Wrappers.<Work>lambdaQuery().orderByDesc(Work::getId);
        if (status != null && !status.isEmpty()) q.eq(Work::getStatus, status);
        List<Work> list = workMapper.selectList(q);
        return PageResult.of(list, page, size);
    }

    @Override
    public Work createFromClip(Map<String, Object> body) {
        Long clipId = BodyUtils.longVal(body, "clipId");
        if (clipId == null) clipId = BodyUtils.longVal(body, "clip_id");
        Clip c = clipId == null ? null : clipMapper.selectById(clipId);
        if (c == null) throw new BizException("片段不存在");
        c.setStatus("RENDERED");
        clipMapper.updateById(c);
        return pipeline.makeWork(c);
    }

    @Override
    public Work update(long id, Map<String, Object> body) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        boolean titleChanged = false;
        if (body.containsKey("title")) {
            String t = BodyUtils.str(body, "title", w.getTitle());
            titleChanged = t != null && !t.equals(w.getTitle());
            w.setTitle(t);
            // 人工定过的标题要钉住：渲染前的大模型精修不能再把它换掉
            if (titleChanged) w.setTitleEdited(true);
        }
        if (body.containsKey("description")) w.setDescription(BodyUtils.str(body, "description", w.getDescription()));
        if (body.containsKey("tags")) w.setTags(BodyUtils.str(body, "tags", w.getTags()));
        if (body.containsKey("cover_path")) w.setCoverPath(BodyUtils.str(body, "cover_path", w.getCoverPath()));
        if (body.containsKey("subtitle_enabled")) w.setSubtitleEnabled(BodyUtils.boolVal(body, "subtitle_enabled", w.getSubtitleEnabled()));
        if (body.containsKey("subtitle_style")) w.setSubtitleStyle(BodyUtils.str(body, "subtitle_style", w.getSubtitleStyle()));
        if (body.containsKey("aspect_ratio")) w.setAspectRatio(BodyUtils.str(body, "aspect_ratio", w.getAspectRatio()));
        w.setUpdatedAt(LocalDateTime.now());
        workMapper.updateById(w);
        // 封面文字取自标题：审片时改了名要立刻跟上，否则发出去标题和封面各说一套
        if (titleChanged) renderer.buildCover(w);
        return w;
    }

    @Override
    public Work export(long id) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        ensureSourceAvailable(w);
        w.setStatus("RENDERING");
        w.setUpdatedAt(LocalDateTime.now());
        workMapper.updateById(w);
        pipeline.addJob("RENDER", "work", w.getId());
        return w;
    }

    /**
     * 渲染要读原始录制：源文件不在盘上就不许把状态改成 RENDERING——
     * 否则 job 失败后作品永远停在"渲染中"（work 1112/1113 实测如此）。
     */
    private void ensureSourceAvailable(Work w) {
        File src = null;
        if (w.getSourcePath() != null && !w.getSourcePath().isBlank()) {
            src = new File(w.getSourcePath());
        } else if (w.getClipId() != null) {
            Clip c = clipMapper.selectById(w.getClipId());
            RecordingSession s = (c == null || c.getSessionId() == null) ? null
                    : sessionMapper.selectById(c.getSessionId());
            if (s != null && s.getFilePath() != null && !s.getFilePath().isBlank()) {
                src = new File(s.getFilePath());
            }
        }
        if (src == null || !src.isFile() || src.length() == 0) {
            throw new BizException("原始录像已不在磁盘上，无法渲染；这条作品可以直接删除");
        }
    }

    @Override
    public boolean submitReview(long id) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        if (!"READY".equals(w.getStatus())) throw new BizException("仅已完成导出的作品可送审");
        pipeline.addJob("REVIEW", "work", w.getId());
        return true;
    }

    @Override
    public Work publish(long id) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        PublishAccount account = publishService.getAccount();
        if (account == null) throw new BizException("请先绑定发布账号");
        if (!"READY".equals(w.getStatus()) && !"APPROVED".equals(w.getStatus()) && !"PENDING_REVIEW".equals(w.getStatus())) {
            throw new BizException("当前状态不可发布");
        }
        // 人工点「发布」：不受全局/房间自动发布开关限制（respectRoomAutoPublish=false）
        pipeline.queuePublish(w, false);
        return w;
    }

    @Override
    public Work approve(long id) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        if (!"PENDING_REVIEW".equals(w.getStatus()) && !"READY".equals(w.getStatus())) {
            throw new BizException("仅待审/待送审状态可审批通过");
        }
        w.setStatus("APPROVED");
        w.setUpdatedAt(java.time.LocalDateTime.now());
        workMapper.updateById(w);
        // 审批通过后，若全局自动发布开启且房间也开启，自动入队发布
        if (pipeline.autoPublishAllowed(w)) {
            pipeline.queuePublish(w);
        }
        return w;
    }

    @Override
    public Map<String, Object> suggestTitle(long id) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        Clip c = w.getClipId() == null ? null : clipMapper.selectById(w.getClipId());
        if (c == null) throw new BizException("作品无关联片段，无法生成标题");
        TitleGenerator.Result r = titleGenerator.suggest(c);
        return Map.of("title", r.title(), "kind", r.kind(), "summary", r.summary());
    }

    @Override
    public Work setCoverImage(long id, MultipartFile file) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        String path = coverAssetService.saveImage(file, "covers/manual", "work_" + id);
        deleteIfPresent(w.getCoverImage());
        w.setCoverImage(path);
        w.setUpdatedAt(LocalDateTime.now());
        workMapper.updateById(w);
        renderer.buildCover(w);
        return w;
    }

    @Override
    public Work clearCoverImage(long id) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        deleteIfPresent(w.getCoverImage());
        LocalDateTime now = LocalDateTime.now();
        // updateById 会跳过 null 字段，清空底图必须走显式 SET
        workMapper.update(null, Wrappers.<Work>lambdaUpdate()
                .set(Work::getCoverImage, null)
                .set(Work::getUpdatedAt, now)
                .eq(Work::getId, id));
        w.setCoverImage(null);
        w.setUpdatedAt(now);
        renderer.buildCover(w);
        return w;
    }

    @Override
    public Work rebuildCover(long id) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        renderer.buildCover(w);
        return w;
    }

    // ==================== 剪辑工作台：手动截取选段 ====================

    /** 点了「通过」之后选段就锁死（她的要求：通过之前可以一直改，通过之后不许再动） */
    private static final java.util.Set<String> SEGMENT_LOCKED =
            java.util.Set.of("APPROVED", "PUBLISHING", "PUBLISHED");

    @Override
    public Map<String, Object> segments(long id) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        return segmentsView(w);
    }

    @Override
    public Map<String, Object> applySegments(long id, Map<String, Object> body) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        Map<String, Object> view = segmentsView(w);
        if (!Boolean.TRUE.equals(view.get("editable"))) {
            throw new BizException(String.valueOf(view.get("lock_reason")));
        }
        int duration = (Integer) view.get("duration_sec");
        String mode = BodyUtils.str(body, "mode", "only").trim().toLowerCase();
        List<int[]> keep;
        switch (mode) {
            case "all" -> keep = List.of();                       // 保留全部：清空选段，整条即成片
            case "exclude" -> {
                // 删中间一段：从「默认完整范围」里挖掉她标出的段落
                int[] base = defaultRange(view, duration);
                keep = SegmentSpec.complement(
                        SegmentSpec.fromBody(firstNonNull(body.get("cut"), body.get("segments"))),
                        base[0], base[1]);
            }
            default -> keep = SegmentSpec.normalize(SegmentSpec.fromBody(body.get("segments")), duration);
        }
        if (!"all".equals(mode) && keep.isEmpty()) {
            throw new BizException("没有留下有效片段：每段至少 " + SegmentSpec.MIN_SEC + " 秒，且要落在录像时长内");
        }
        if (keep.size() > SegmentSpec.MAX_SEGMENTS) {
            throw new BizException("片段数量超过 " + SegmentSpec.MAX_SEGMENTS + " 段，请合并后再剪");
        }

        LocalDateTime now = LocalDateTime.now();
        var upd = Wrappers.<Work>lambdaUpdate().eq(Work::getId, id).set(Work::getUpdatedAt, now)
                .set(Work::getReelSegments, SegmentSpec.toSpec(keep));
        // 区间语义统一成「原始录像的绝对秒」：单片段作品平时靠 clip 区间定位，一旦有了手动选段，
        // 必须让 source_path 指向录制文件，否则渲染端会拿录制秒数去切已经剪好的 clip 文件。
        Object srcPath = view.get("source_path");
        if (srcPath != null) upd.set(Work::getSourcePath, String.valueOf(srcPath));
        workMapper.update(null, upd);
        log.info("审计修改[选段] work={} 模式={} 段数={} 选中={}s 源时长={}s 状态={}",
                id, mode, keep.size(), SegmentSpec.totalSec(keep), duration, w.getStatus());

        if (Boolean.TRUE.equals(BodyUtils.boolVal(body, "render", false))) {
            export(id);   // RENDERING → READY → 自动重排 REVIEW，状态自己回到待审片
        }
        return segmentsView(workMapper.selectById(id));
    }

    /** 选段视图：播放器要用的会话 id、源文件、总时长、当前区间、默认区间、能不能改 */
    private Map<String, Object> segmentsView(Work w) {
        RecordingSession s = sessionOf(w);
        File src = s != null ? SessionFiles.playable(s.getFilePath()) : existingFile(w.getSourcePath());
        int duration = s != null && s.getRecordedSec() != null && s.getRecordedSec() > 0
                ? s.getRecordedSec()
                : (src != null ? (int) Math.max(0, Math.round(FfmpegSupport.probeDuration(src))) : 0);

        List<int[]> saved = SegmentSpec.parse(w.getReelSegments());
        // 「保留全部」= 这一支稿件天然的完整范围：单片段作品是它那条片段，整场/集锦是整条录像
        List<int[]> fallback = List.of(new int[]{0, Math.max(0, duration)});
        if (w.getClipId() != null) {
            Clip c = clipMapper.selectById(w.getClipId());
            if (c != null && c.getStartSec() != null && c.getEndSec() != null && c.getEndSec() > c.getStartSec()) {
                fallback = List.of(new int[]{c.getStartSec(), c.getEndSec()});
            }
        }

        String status = w.getStatus() == null ? "" : w.getStatus();
        boolean editable = duration > 0 && !"RENDERING".equals(status) && !SEGMENT_LOCKED.contains(status);
        String lockReason = "";
        if (duration <= 0) lockReason = "找不到原始录像文件，无法截取（素材库可能已清理）";
        else if ("RENDERING".equals(status)) lockReason = "正在出片，等这一轮渲染完成后再改选段";
        else if (SEGMENT_LOCKED.contains(status)) lockReason = "已点击通过，选段不再可改";

        List<int[]> effective = saved.isEmpty() ? fallback : saved;
        int selected = SegmentSpec.totalSec(effective);
        int rendered = w.getDurationSec() == null ? 0 : w.getDurationSec();
        boolean hasOutput = w.getOutputPath() != null && !w.getOutputPath().isBlank();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("work_id", w.getId());
        m.put("status", status);
        m.put("session_id", s == null ? null : s.getId());
        m.put("source_path", src == null ? null : src.getAbsolutePath());
        m.put("duration_sec", duration);
        m.put("segments", SegmentSpec.toList(effective));
        m.put("default_segments", SegmentSpec.toList(fallback));
        m.put("mode", saved.isEmpty() ? "all" : "only");
        m.put("editable", editable);
        m.put("lock_reason", lockReason);
        m.put("multi_segment", effective.size() > 1);
        m.put("subtitle_enabled", Boolean.TRUE.equals(w.getSubtitleEnabled()));
        // 改过选段但还没重剪：成片实测时长与选中总长差 2 秒以上就认定产物是旧的
        m.put("needs_rerender", hasOutput && Math.abs(rendered - selected) > 2);
        m.put("output_duration_sec", rendered);
        return m;
    }

    /** 作品 → 录制会话：片段作品顺着 clip 找，整场/集锦按源文件路径找回会话 */
    private RecordingSession sessionOf(Work w) {
        if (w.getClipId() != null) {
            Clip c = clipMapper.selectById(w.getClipId());
            if (c != null && c.getSessionId() != null) {
                RecordingSession s = sessionMapper.selectById(c.getSessionId());
                if (s != null) return s;
            }
        }
        String path = w.getSourcePath();
        if (path == null || path.isBlank()) return null;
        String abs = new File(path).getAbsolutePath();
        List<RecordingSession> rows = sessionMapper.selectList(Wrappers.<RecordingSession>lambdaQuery()
                .isNotNull(RecordingSession::getFilePath)
                .orderByDesc(RecordingSession::getId)
                .last("limit 400"));
        for (RecordingSession s : rows) {
            if (s.getFilePath() != null && new File(s.getFilePath()).getAbsolutePath().equals(abs)) return s;
        }
        return null;
    }

    private static File existingFile(String path) {
        if (path == null || path.isBlank()) return null;
        File f = new File(path);
        return f.isFile() && f.length() > 0 ? f : null;
    }

    /** 视图里的「默认完整范围」：单片段作品是它那条片段，整场/集锦是整条录像 */
    private static int[] defaultRange(Map<String, Object> view, int duration) {
        if (view.get("default_segments") instanceof List<?> rows && !rows.isEmpty()
                && rows.get(0) instanceof List<?> pair && pair.size() == 2
                && pair.get(0) instanceof Number a && pair.get(1) instanceof Number b) {
            return new int[]{a.intValue(), b.intValue()};
        }
        return new int[]{0, duration};
    }

    private static Object firstNonNull(Object a, Object b) {
        return a != null ? a : b;
    }

    @Override
    public Map<String, Object> delete(long id, boolean force, boolean deleteFiles) {
        Work w = workMapper.selectById(id);
        if (w == null) throw new BizException(404, "不存在");
        long freed = deleteWorkInternal(w, force, deleteFiles);
        if (freed < 0) throw new BizException("已发布作品默认不删除（远端稿件仍在 B 站，此处仅删本地记录）；如确需移除请强制删除");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("removed_works", 1);
        m.put("freed_bytes", freed);
        return m;
    }

    @Override
    public Map<String, Object> batchDelete(List<Long> ids, boolean force, boolean deleteFiles) {
        int removed = 0, skipped = 0;
        long freed = 0;
        if (ids != null) {
            for (Long id : ids) {
                Work w = id == null ? null : workMapper.selectById(id);
                if (w == null) continue;
                long f = deleteWorkInternal(w, force, deleteFiles);
                if (f < 0) skipped++;
                else { removed++; freed += f; }
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("removed_works", removed);
        m.put("skipped_published", skipped);
        m.put("freed_bytes", freed);
        return m;
    }

    /**
     * 删除单个作品的文件与关联记录。已发布且未 force → 返回 -1（跳过，不删）。
     * 删除范围：成片 output、封面 cover、手工封面底图、字幕 subtitles/work_{id}.srt + 审核记录 + 发布任务 + 作品行。
     */
    long deleteWorkInternal(Work w, boolean force, boolean deleteFiles) {
        if ("PUBLISHED".equals(w.getStatus()) && !force) return -1;
        long freed = 0;
        if (deleteFiles) {
            freed += deleteIfPresent(w.getOutputPath());
            freed += deleteIfPresent(w.getCoverPath());
            freed += deleteIfPresent(w.getCoverImage());
            String dir = settings.getStr("media_dir", "./media");
            freed += deleteIfPresent(dir + "/subtitles/work_" + w.getId() + ".srt");
        }
        reviewRecordMapper.delete(Wrappers.<ReviewRecord>lambdaQuery().eq(ReviewRecord::getWorkId, w.getId()));
        publishTaskMapper.delete(Wrappers.<PublishTask>lambdaQuery().eq(PublishTask::getWorkId, w.getId()));
        workMapper.deleteById(w.getId());
        // 审计：作品删除不可恢复，必须留下"谁在什么时候删了哪一支、是否连文件一起删"的痕迹
        log.info("审计删除[作品] #{}《{}》状态={} 来源片段={} 连带删除文件={} 回收={} KB",
                w.getId(), w.getTitle(), w.getStatus(), w.getClipId(), deleteFiles, freed / 1024);
        return freed;
    }

    private static long deleteIfPresent(String path) {
        if (path == null || path.isBlank()) return 0;
        File f = new File(path);
        if (!f.isFile()) return 0;
        long len = f.length();
        return f.delete() ? len : 0;
    }
}
