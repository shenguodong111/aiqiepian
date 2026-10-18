package com.aiqiepian.controller;

import com.aiqiepian.common.ApiResponse;
import com.aiqiepian.common.BodyUtils;
import com.aiqiepian.common.PageResult;
import com.aiqiepian.entity.Work;
import com.aiqiepian.service.WorkService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

/** §6 #10 作品 */
@RestController
@RequestMapping("/api/works")
@RequiredArgsConstructor
public class WorkController {

    private final WorkService workService;

    @GetMapping
    public ApiResponse<PageResult<Work>> list(@RequestParam(required = false) String status,
                                              @RequestParam(required = false) Integer page,
                                              @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(workService.list(status, page, size));
    }

    /** body {clipId,...}（mock 契约为 camelCase clipId） */
    @PostMapping
    public ApiResponse<Work> create(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(workService.createFromClip(body));
    }

    @PutMapping("/{id}")
    public ApiResponse<Work> update(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(workService.update(id, body));
    }

    @PostMapping("/{id}/export")
    public ApiResponse<Work> export(@PathVariable long id) {
        return ApiResponse.ok(workService.export(id));
    }

    @PostMapping("/{id}/submit-review")
    public ApiResponse<Boolean> submitReview(@PathVariable long id) {
        return ApiResponse.ok(workService.submitReview(id));
    }

    @PostMapping("/{id}/publish")
    public ApiResponse<Work> publish(@PathVariable long id) {
        return ApiResponse.ok(workService.publish(id));
    }

    /** 审片通过：PENDING_REVIEW → APPROVED，自动发布开启时入队发布 */
    @PostMapping("/{id}/approve")
    public ApiResponse<Work> approve(@PathVariable long id) {
        return ApiResponse.ok(workService.approve(id));
    }

    /** FR-P5-05 智能标题建议：{title, kind, summary}，前端填入编辑框后可改名再发布 */
    @PostMapping("/{id}/suggest-title")
    public ApiResponse<Map<String, Object>> suggestTitle(@PathVariable long id) {
        return ApiResponse.ok(workService.suggestTitle(id));
    }

    /** 为单个作品上传封面底图（优先于房间素材），保存后立即重合成「图片 + 标题」封面 */
    @PostMapping("/{id}/cover")
    public ApiResponse<Work> setCover(@PathVariable long id, @RequestParam("file") MultipartFile file) {
        return ApiResponse.ok(workService.setCoverImage(id, file));
    }

    /** 清除该作品的手工封面底图，回到「房间素材 &gt; 成片截帧」自动策略并重合成 */
    @DeleteMapping("/{id}/cover")
    public ApiResponse<Work> clearCover(@PathVariable long id) {
        return ApiResponse.ok(workService.clearCoverImage(id));
    }

    /** 只重合成封面（改了标题后让封面文字跟上），不重编视频 */
    @PostMapping("/{id}/cover/rebuild")
    public ApiResponse<Work> rebuildCover(@PathVariable long id) {
        return ApiResponse.ok(workService.rebuildCover(id));
    }

    /**
     * 读取选段状态（剪辑工作台手动截取）：源录像会话 id（播放器用它）、录像总时长、
     * 当前生效区间、默认区间（「保留全部」对应什么）、能不能改与锁定原因。
     */
    @GetMapping("/{id}/segments")
    public ApiResponse<Map<String, Object>> segments(@PathVariable long id) {
        return ApiResponse.ok(workService.segments(id));
    }

    /**
     * 写入选段 body {@code {mode:"only"|"exclude"|"all", segments:[[s,e],…], render?:bool}}。
     * only=只保留这些片段；exclude=把这些段落剪掉、其余保留（删中间一段）；all=清空回整条。
     * render=true 时保存后立即重剪。点了通过之后写不进去（403 语义由 BizException 承载）。
     */
    @PutMapping("/{id}/segments")
    public ApiResponse<Map<String, Object>> applySegments(@PathVariable long id,
                                                         @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(workService.applySegments(id, body));
    }

    /** 删除作品（连带文件/审核/发布记录）；已发布需 force=true；delete_files=false 仅删记录不删盘 */
    @DeleteMapping("/{id}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable long id,
                                                   @RequestParam(defaultValue = "false") boolean force,
                                                   @RequestParam(name = "delete_files", defaultValue = "true") boolean deleteFiles) {
        return ApiResponse.ok(workService.delete(id, force, deleteFiles));
    }

    /** 批量删除 body {ids:[..], force?:bool, delete_files?:bool=true} */
    @PostMapping("/batch-delete")
    public ApiResponse<Map<String, Object>> batchDelete(@RequestBody Map<String, Object> body) {
        List<Long> ids = BodyUtils.longList(body, "ids");
        boolean force = BodyUtils.boolVal(body, "force", false);
        boolean deleteFiles = BodyUtils.boolVal(body, "delete_files", true);
        return ApiResponse.ok(workService.batchDelete(ids, force, deleteFiles));
    }
}
