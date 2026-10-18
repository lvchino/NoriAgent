package org.example.controller;

import lombok.Getter;
import lombok.Setter;
import org.example.dto.OpsExperience;
import org.example.service.OpsExperienceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 运维经验管理接口
 * 提供经验的人工录入、确认、修订、失效、驳回、删除与检索能力。
 * 确认（confirm）是把候选经验升级为有效经验的唯一入口，供人工审核调用。
 */
@RestController
@RequestMapping("/api/experience")
public class OpsExperienceController {

    private static final Logger logger = LoggerFactory.getLogger(OpsExperienceController.class);

    @Autowired
    private OpsExperienceService opsExperienceService;

    /**
     * 录入候选经验（人工录入同样先是 CANDIDATE，需显式 confirm 后生效）
     */
    @PostMapping
    public ResponseEntity<ApiResponse<OpsExperienceService.SaveResult>> create(@RequestBody OpsExperience draft) {
        try {
            OpsExperienceService.SaveResult result = opsExperienceService.saveCandidate(draft);
            return ResponseEntity.ok(ApiResponse.success(result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            logger.error("录入候选经验失败", e);
            return ResponseEntity.ok(ApiResponse.error("录入失败: " + e.getMessage()));
        }
    }

    /**
     * 一键保存并确认（前端诊断沉淀入口）。
     * 用户在前端核对/编辑诊断草稿后点击「沉淀为经验」，视为人工确认，
     * 因此一步落为 CONFIRMED（可立即被 queryOpsExperience 召回用于重复故障）。
     * 内部仍遵循「saveCandidate → confirm」两步，保留 confirm 为唯一状态升级入口的不变式。
     */
    @PostMapping("/confirm-save")
    public ResponseEntity<ApiResponse<ConfirmSaveResult>> confirmSave(@RequestBody OpsExperience draft) {
        try {
            OpsExperienceService.SaveResult saved = opsExperienceService.saveCandidate(draft);
            OpsExperience confirmed = opsExperienceService.confirm(
                    saved.getExperience().getId(), "前端诊断沉淀确认");
            return ResponseEntity.ok(ApiResponse.success(
                    new ConfirmSaveResult(confirmed, saved.isDeduplicated(), confirmed.getId())));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            logger.error("保存并确认经验失败", e);
            return ResponseEntity.ok(ApiResponse.error("沉淀失败: " + e.getMessage()));
        }
    }

    /**
     * 列出经验（可按状态过滤：CANDIDATE / CONFIRMED / REJECTED / EXPIRED）
     */
    @GetMapping
    public ResponseEntity<ApiResponse<List<OpsExperience>>> list(@RequestParam(required = false) String status) {
        try {
            OpsExperience.Status statusFilter = (status == null || status.isBlank())
                    ? null : OpsExperience.Status.valueOf(status.trim().toUpperCase());
            return ResponseEntity.ok(ApiResponse.success(opsExperienceService.list(statusFilter)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error("非法状态值: " + status));
        } catch (Exception e) {
            logger.error("列出经验失败", e);
            return ResponseEntity.ok(ApiResponse.error("查询失败: " + e.getMessage()));
        }
    }

    /**
     * 获取单条经验
     */
    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<OpsExperience>> get(@PathVariable String id) {
        return opsExperienceService.get(id)
                .map(exp -> ResponseEntity.ok(ApiResponse.success(exp)))
                .orElseGet(() -> ResponseEntity.ok(ApiResponse.error("经验不存在: " + id)));
    }

    /**
     * 修订经验（仅更新提交的非空字段，不改变状态）
     */
    @PutMapping("/{id}")
    public ResponseEntity<ApiResponse<OpsExperience>> revise(@PathVariable String id, @RequestBody OpsExperience patch) {
        try {
            return ResponseEntity.ok(ApiResponse.success(opsExperienceService.revise(id, patch)));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            logger.error("修订经验失败: id={}", id, e);
            return ResponseEntity.ok(ApiResponse.error("修订失败: " + e.getMessage()));
        }
    }

    /**
     * 确认候选经验为有效经验（人工审核入口）
     */
    @PostMapping("/{id}/confirm")
    public ResponseEntity<ApiResponse<OpsExperience>> confirm(@PathVariable String id,
                                                              @RequestParam(required = false) String note) {
        try {
            return ResponseEntity.ok(ApiResponse.success(opsExperienceService.confirm(id, note)));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            logger.error("确认经验失败: id={}", id, e);
            return ResponseEntity.ok(ApiResponse.error("确认失败: " + e.getMessage()));
        }
    }

    /**
     * 失效经验（隔离过期/环境已变更的经验）
     */
    @PostMapping("/{id}/expire")
    public ResponseEntity<ApiResponse<OpsExperience>> expire(@PathVariable String id,
                                                             @RequestParam(required = false) String note) {
        try {
            return ResponseEntity.ok(ApiResponse.success(opsExperienceService.expire(id, note)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            logger.error("失效经验失败: id={}", id, e);
            return ResponseEntity.ok(ApiResponse.error("失效失败: " + e.getMessage()));
        }
    }

    /**
     * 驳回候选经验
     */
    @PostMapping("/{id}/reject")
    public ResponseEntity<ApiResponse<OpsExperience>> reject(@PathVariable String id,
                                                             @RequestParam(required = false) String note) {
        try {
            return ResponseEntity.ok(ApiResponse.success(opsExperienceService.reject(id, note)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            logger.error("驳回经验失败: id={}", id, e);
            return ResponseEntity.ok(ApiResponse.error("驳回失败: " + e.getMessage()));
        }
    }

    /**
     * 删除经验记录
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<String>> delete(@PathVariable String id) {
        boolean deleted = opsExperienceService.delete(id);
        return deleted
                ? ResponseEntity.ok(ApiResponse.success("已删除: " + id))
                : ResponseEntity.ok(ApiResponse.error("经验不存在: " + id));
    }

    /**
     * 按告警类型/服务/症状检索经验
     */
    @PostMapping("/search")
    public ResponseEntity<ApiResponse<List<OpsExperienceService.ExperienceMatch>>> search(@RequestBody ExperienceSearchRequest request) {
        try {
            int topK = (request.getTopK() == null || request.getTopK() <= 0) ? 0 : request.getTopK();
            boolean includeCandidates = Boolean.TRUE.equals(request.getIncludeCandidates());
            List<OpsExperienceService.ExperienceMatch> matches = opsExperienceService.search(
                    request.getAlertType(), request.getService(), request.getSymptom(), topK, includeCandidates);
            return ResponseEntity.ok(ApiResponse.success(matches));
        } catch (Exception e) {
            logger.error("检索经验失败", e);
            return ResponseEntity.ok(ApiResponse.error("检索失败: " + e.getMessage()));
        }
    }

    /**
     * 经验检索请求
     */
    @Setter
    @Getter
    public static class ExperienceSearchRequest {
        private String alertType;
        private String service;
        private String symptom;
        private Integer topK;
        /** 是否包含未确认的候选经验（默认 false，只返回已确认经验） */
        private Boolean includeCandidates;
    }

    /**
     * confirm-save 结果：区分「新增候选后确认」与「合并更新到已有经验」，
     * 供前端给出不同的保存状态反馈。
     */
    @Getter
    public static class ConfirmSaveResult {
        private final OpsExperience experience;
        /** true=命中相似案例、合并更新到已有经验；false=新增候选后确认 */
        private final boolean merged;
        private final String id;

        public ConfirmSaveResult(OpsExperience experience, boolean merged, String id) {
            this.experience = experience;
            this.merged = merged;
            this.id = id;
        }
    }

    /**
     * 统一 API 响应格式（与 FileUploadController 保持同构）
     */
    @Getter
    @Setter
    public static class ApiResponse<T> {
        private int code;
        private String message;
        private T data;

        public static <T> ApiResponse<T> success(T data) {
            ApiResponse<T> response = new ApiResponse<>();
            response.setCode(200);
            response.setMessage("success");
            response.setData(data);
            return response;
        }

        public static <T> ApiResponse<T> error(String message) {
            ApiResponse<T> response = new ApiResponse<>();
            response.setCode(500);
            response.setMessage(message);
            return response;
        }
    }
}

