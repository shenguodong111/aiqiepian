package com.aiqiepian.service;

import com.aiqiepian.common.PageResult;

import java.io.File;
import java.util.List;
import java.util.Map;

public interface MediaService {

    /** category: recordings/clips/subtitles/covers/works */
    PageResult<Map<String, Object>> list(String category, Integer page, Integer size);

    /**
     * 素材库按分类批量删除（ids 为该分类行的 ref.id）。
     * recordings：默认只删原始录制文件并解除会话的文件引用——会话行、片段、作品一律保留
     *              （勾选"强制"才级联删除该会话的片段及其未发布作品，并抹掉会话行）；
     * clips / works：走各自的删除语义（级联产物 + 已发布默认拒删）；
     * subtitles / covers：仅删对应字幕 / 封面文件。
     * @return removed / freed_bytes / skipped_published / removed_clips / removed_works / cascaded
     */
    Map<String, Object> deleteSelected(String category, List<Long> ids, boolean force);

    /** 该分类当前真实可见（磁盘上有文件）的全部行 id，不受分页影响——"一键删除本分类全部"用它取范围 */
    List<Long> visibleIds(String category);

    /** 删除影响预览：勾选这些行实际会连带删除多少会话/片段/作品（含其中已发布的条数）与字节 */
    Map<String, Object> deleteImpact(String category, List<Long> ids);

    Map<String, Object> stats();

    /**
     * 解析可播放/预览的真实文件（路径来自 DB，不做任意路径拼接，天然防目录穿越）。
     * @param type session（录制原始）/ work（成片）/ clip（片段：优先成片，回落原始录制）/ cover（封面）
     * @return 磁盘上存在的文件；不存在返回 null
     */
    File resolveStream(String type, long id);

    /**
     * 清理「已剪辑完的原始录制」：一场录像只要已经产出过成片文件，它的原始 mp4 就可以回收。
     * 删磁盘文件 + 解除会话行的文件引用，会话/片段/成片记录一律保留；全表扫描，与素材库分页无关。
     *
     * @param dryRun true 时只统计并返回清单，不动任何文件（供确认框先亮明影响再执行）
     * @return candidates / removed_sessions / freed_bytes / kept_unclipped / kept_recording / locked_works / items / dry_run
     */
    Map<String, Object> cleanup(boolean dryRun);

    /**
     * 一键清理冗余：每个会话仅保留评分最高的前 keepPerSession 个片段（多余片段连同其作品、审核/发布记录、磁盘文件一并删除），
     * 可选扫描 media 目录删除数据库已不引用的孤儿文件。已发布(PUBLISHED)作品及其文件一律保留、绝不动；房间/会话记录不删。
     * @return removed_clips / removed_works / removed_orphans / freed_bytes / skipped_published
     */
    Map<String, Object> cleanupRedundant(Integer keepPerSession, boolean deleteFiles, boolean purgeOrphans);
}
