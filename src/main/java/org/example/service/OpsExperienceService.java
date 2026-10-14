package org.example.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import org.example.config.OpsExperienceProperties;
import org.example.dto.OpsExperience;
import org.example.search.Bm25Index;
import org.example.search.TextTokenizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运维经验记忆服务
 * 独立于普通知识库文档的经验存储（本地 JSON 文件持久化，重启后可继续检索），
 * 提供候选沉淀、人工确认/修订/失效、相似去重与按告警类型/服务/症状的检索能力。
 *
 * 数据边界：本服务只操作运维经验记录，与 KeywordIndexService（内部文档块）使用
 * 各自独立的存储文件与 BM25 索引实例，普通文档块永远不会被当作已验证经验返回。
 */
@Service
public class OpsExperienceService {

    private static final Logger logger = LoggerFactory.getLogger(OpsExperienceService.class);

    /** alertType 精确匹配加权 */
    private static final double ALERT_TYPE_BOOST = 2.0;
    /** service 精确匹配加权 */
    private static final double SERVICE_BOOST = 1.5;

    private final OpsExperienceProperties properties;
    private final Map<String, OpsExperience> store = new ConcurrentHashMap<>();
    private final Bm25Index<OpsExperience> index = new Bm25Index<>();
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OpsExperienceService(OpsExperienceProperties properties) {
        this.properties = properties;
    }

    /**
     * 应用启动后从持久化文件恢复经验（跨会话、跨重启复用）
     */
    @PostConstruct
    public void init() {
        load();
    }

    // ==================== 写入路径 ====================

    /**
     * 沉淀一条候选经验（Agent 自动生成或未确认的人工录入都只能是 CANDIDATE）。
     * 自动处理重复案例：同告警类型 + 同服务且症状高度相似时，合并更新既有记录而不新增。
     *
     * @param draft 经验草稿（status 字段会被强制置为 CANDIDATE）
     * @return 保存结果（含是否命中去重）
     */
    public synchronized SaveResult saveCandidate(OpsExperience draft) {
        if (draft == null) {
            throw new IllegalArgumentException("经验草稿不能为空");
        }
        if (isBlank(draft.getAlertType()) && isBlank(draft.getSymptom())) {
            throw new IllegalArgumentException("alertType 与 symptom 至少填写一项");
        }

        maskSensitive(draft);
        draft.setStatus(OpsExperience.Status.CANDIDATE);

        // 重复案例检测：活跃记录中同 alertType + 同 service 且症状 Jaccard 相似度达到阈值
        Optional<OpsExperience> duplicate = findDuplicate(draft);
        if (duplicate.isPresent()) {
            OpsExperience existing = duplicate.get();
            mergeNonNull(existing, draft);
            existing.setUpdatedAt(now());
            reindex(existing);
            persist();
            logger.info("候选经验命中重复案例, 已合并更新: id={}, alertType={}, service={}",
                    existing.getId(), existing.getAlertType(), existing.getService());
            return new SaveResult(existing, true);
        }

        draft.setId(UUID.randomUUID().toString());
        draft.setCreatedAt(now());
        draft.setUpdatedAt(draft.getCreatedAt());
        draft.setConfirmedAt(null);
        store.put(draft.getId(), draft);
        reindex(draft);
        persist();
        logger.info("候选经验已保存: id={}, alertType={}, service={}, source={}",
                draft.getId(), draft.getAlertType(), draft.getService(), draft.getSource());
        return new SaveResult(draft, false);
    }

    /**
     * 人工确认候选经验为有效经验（唯一能把状态升级为 CONFIRMED 的入口）
     */
    public synchronized OpsExperience confirm(String id, String note) {
        OpsExperience exp = requireActive(id);
        if (exp.getStatus() == OpsExperience.Status.CANDIDATE || exp.getStatus() == OpsExperience.Status.CONFIRMED) {
            exp.setStatus(OpsExperience.Status.CONFIRMED);
            exp.setConfirmedAt(now());
            exp.setUpdatedAt(now());
            if (!isBlank(note)) {
                exp.setNote(note);
            }
            persist();
            logger.info("经验已确认: id={}, alertType={}, service={}", id, exp.getAlertType(), exp.getService());
            return exp;
        }
        throw new IllegalStateException("状态为 " + exp.getStatus() + " 的经验不能确认");
    }

    /**
     * 修订经验内容（不改变状态；已确认经验被修订后仍保持 CONFIRMED，修订时间可追溯）
     */
    public synchronized OpsExperience revise(String id, OpsExperience patch) {
        OpsExperience exp = requireExisting(id);
        maskSensitive(patch);
        mergeNonNull(exp, patch);
        exp.setUpdatedAt(now());
        reindex(exp);
        persist();
        logger.info("经验已修订: id={}", id);
        return exp;
    }

    /**
     * 失效经验（主动隔离：环境变更/方案过期后不再参与检索，但保留记录可追溯）
     */
    public synchronized OpsExperience expire(String id, String note) {
        return transition(id, OpsExperience.Status.EXPIRED, note);
    }

    /**
     * 驳回候选经验（确认流程中判定为无效诊断）
     */
    public synchronized OpsExperience reject(String id, String note) {
        return transition(id, OpsExperience.Status.REJECTED, note);
    }

    /**
     * 删除经验记录
     */
    public synchronized boolean delete(String id) {
        OpsExperience removed = store.remove(id);
        if (removed == null) {
            return false;
        }
        index.delete(id);
        persist();
        logger.info("经验已删除: id={}", id);
        return true;
    }

    // ==================== 读取路径 ====================

    public Optional<OpsExperience> get(String id) {
        return Optional.ofNullable(store.get(id));
    }

    /**
     * 列出经验（可按状态过滤）
     */
    public List<OpsExperience> list(OpsExperience.Status statusFilter) {
        List<OpsExperience> result = new ArrayList<>();
        for (OpsExperience exp : store.values()) {
            if (statusFilter == null || exp.getStatus() == statusFilter) {
                result.add(exp);
            }
        }
        result.sort(Comparator.comparing(OpsExperience::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder())));
        return result;
    }

    /**
     * 按当前告警类型、服务与症状检索相关经验。
     * 默认只返回已确认（CONFIRMED）的有效经验；includeCandidates=true 时附加候选经验
     * （调用方必须将其标注为"未经确认"）。REJECTED / EXPIRED 永远不参与检索。
     *
     * @return 按相关度降序的匹配列表
     */
    public List<ExperienceMatch> search(String alertType, String service, String symptom,
                                        int topK, boolean includeCandidates) {
        String queryText = String.join(" ", nullToEmpty(alertType), nullToEmpty(service), nullToEmpty(symptom)).trim();
        Map<String, Double> bm25Scores = index.scoresFor(queryText);

        List<ExperienceMatch> matches = new ArrayList<>();
        for (OpsExperience exp : store.values()) {
            if (!isEligible(exp.getStatus(), includeCandidates)) {
                continue;
            }
            double score = bm25Scores.getOrDefault(exp.getId(), 0.0);
            boolean alertTypeMatched = !isBlank(alertType)
                    && alertType.trim().equalsIgnoreCase(nullToEmpty(exp.getAlertType()).trim());
            boolean serviceMatched = !isBlank(service)
                    && service.trim().equalsIgnoreCase(nullToEmpty(exp.getService()).trim());
            if (alertTypeMatched) {
                score += ALERT_TYPE_BOOST;
            }
            if (serviceMatched) {
                score += SERVICE_BOOST;
            }
            // 结构化条件命中但症状文本无重叠时也应召回；两者都未命中则跳过
            if (score <= 0 && !alertTypeMatched && !serviceMatched) {
                continue;
            }
            matches.add(new ExperienceMatch(exp, score, alertTypeMatched, serviceMatched));
        }

        matches.sort(Comparator.comparingDouble(ExperienceMatch::getScore).reversed()
                .thenComparing(m -> m.getExperience().getId()));
        int limit = topK > 0 ? topK : properties.getSearchTopK();
        return matches.size() > limit ? new ArrayList<>(matches.subList(0, limit)) : matches;
    }

    public int count() {
        return store.size();
    }

    // ==================== 内部实现 ====================

    private OpsExperience transition(String id, OpsExperience.Status target, String note) {
        OpsExperience exp = requireExisting(id);
        exp.setStatus(target);
        exp.setUpdatedAt(now());
        if (!isBlank(note)) {
            exp.setNote(note);
        }
        persist();
        logger.info("经验状态变更: id={}, status={}", id, target);
        return exp;
    }

    private OpsExperience requireExisting(String id) {
        OpsExperience exp = store.get(id);
        if (exp == null) {
            throw new IllegalArgumentException("经验不存在: " + id);
        }
        return exp;
    }

    private OpsExperience requireActive(String id) {
        OpsExperience exp = requireExisting(id);
        if (exp.getStatus() == OpsExperience.Status.EXPIRED) {
            throw new IllegalStateException("经验已失效, 不能执行该操作: " + id);
        }
        return exp;
    }

    private boolean isEligible(OpsExperience.Status status, boolean includeCandidates) {
        if (status == OpsExperience.Status.CONFIRMED) {
            return true;
        }
        return includeCandidates && status == OpsExperience.Status.CANDIDATE;
    }

    /**
     * 重复案例检测：仅在活跃（CANDIDATE/CONFIRMED）记录中比对，
     * 要求 alertType 与 service 均一致（忽略大小写；两边都为空视为一致），且症状词元 Jaccard 相似度达到阈值
     */
    private Optional<OpsExperience> findDuplicate(OpsExperience draft) {
        Set<String> draftTokens = new HashSet<>(TextTokenizer.tokenize(nullToEmpty(draft.getSymptom())));
        for (OpsExperience existing : store.values()) {
            if (existing.getStatus() != OpsExperience.Status.CANDIDATE
                    && existing.getStatus() != OpsExperience.Status.CONFIRMED) {
                continue;
            }
            if (!equalsIgnoreCaseTrim(draft.getAlertType(), existing.getAlertType())) {
                continue;
            }
            if (!equalsIgnoreCaseTrim(draft.getService(), existing.getService())) {
                continue;
            }
            Set<String> existingTokens = new HashSet<>(TextTokenizer.tokenize(nullToEmpty(existing.getSymptom())));
            if (jaccard(draftTokens, existingTokens) >= properties.getDuplicateSimilarityThreshold()) {
                return Optional.of(existing);
            }
        }
        return Optional.empty();
    }

    private double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) {
            return 1.0;
        }
        Set<String> intersection = new HashSet<>(a);
        intersection.retainAll(b);
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return union.isEmpty() ? 0.0 : (double) intersection.size() / union.size();
    }

    /**
     * 将 patch 中非空字段合并到目标记录（不覆盖 id/status/时间戳）
     */
    private void mergeNonNull(OpsExperience target, OpsExperience patch) {
        if (!isBlank(patch.getAlertType())) target.setAlertType(patch.getAlertType());
        if (!isBlank(patch.getService())) target.setService(patch.getService());
        if (!isBlank(patch.getSymptom())) target.setSymptom(patch.getSymptom());
        if (!isBlank(patch.getMetricsEvidence())) target.setMetricsEvidence(patch.getMetricsEvidence());
        if (!isBlank(patch.getLogEvidence())) target.setLogEvidence(patch.getLogEvidence());
        if (!isBlank(patch.getRootCause())) target.setRootCause(patch.getRootCause());
        if (!isBlank(patch.getAction())) target.setAction(patch.getAction());
        if (!isBlank(patch.getOutcome())) target.setOutcome(patch.getOutcome());
        if (!isBlank(patch.getApplicableCondition())) target.setApplicableCondition(patch.getApplicableCondition());
        if (!isBlank(patch.getSource())) target.setSource(patch.getSource());
        if (!isBlank(patch.getNote())) target.setNote(patch.getNote());
    }

    private void maskSensitive(OpsExperience exp) {
        if (!properties.isSensitiveMaskEnabled()) {
            return;
        }
        exp.setSymptom(SensitiveDataMasker.mask(exp.getSymptom()));
        exp.setMetricsEvidence(SensitiveDataMasker.mask(exp.getMetricsEvidence()));
        exp.setLogEvidence(SensitiveDataMasker.mask(exp.getLogEvidence()));
        exp.setRootCause(SensitiveDataMasker.mask(exp.getRootCause()));
        exp.setAction(SensitiveDataMasker.mask(exp.getAction()));
        exp.setOutcome(SensitiveDataMasker.mask(exp.getOutcome()));
    }

    private void reindex(OpsExperience exp) {
        index.upsert(exp.getId(), searchableText(exp), exp);
    }

    private void rebuildIndex() {
        index.clear();
        for (OpsExperience exp : store.values()) {
            index.upsert(exp.getId(), searchableText(exp), exp);
        }
    }

    private String searchableText(OpsExperience exp) {
        return String.join(" ",
                nullToEmpty(exp.getAlertType()),
                nullToEmpty(exp.getService()),
                nullToEmpty(exp.getSymptom()),
                nullToEmpty(exp.getRootCause()),
                nullToEmpty(exp.getAction()),
                nullToEmpty(exp.getOutcome()),
                nullToEmpty(exp.getApplicableCondition()));
    }

    /**
     * 持久化（临时文件 + 原子替换）
     */
    private synchronized void persist() {
        Path path = Paths.get(properties.getStorePath()).toAbsolutePath().normalize();
        try {
            Files.createDirectories(path.getParent());
            Path tempFile = path.resolveSibling(path.getFileName() + ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValue(tempFile.toFile(), new ArrayList<>(store.values()));
            Files.move(tempFile, path, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // 持久化失败时内存数据仍可用，但重启会丢失，必须显著告警
            logger.error("运维经验持久化失败, 重启后将丢失最新变更: {}", e.getMessage(), e);
        }
    }

    /**
     * 从持久化文件恢复（文件不存在时保持空存储）
     */
    public synchronized void load() {
        Path path = Paths.get(properties.getStorePath()).toAbsolutePath().normalize();
        if (!Files.exists(path)) {
            logger.info("运维经验存储文件不存在, 从空存储开始: {}", path);
            return;
        }
        try {
            OpsExperience[] records = objectMapper.readValue(path.toFile(), OpsExperience[].class);
            store.clear();
            for (OpsExperience exp : records) {
                if (exp.getId() != null) {
                    store.put(exp.getId(), exp);
                }
            }
            rebuildIndex();
            logger.info("运维经验已从 {} 恢复, 共 {} 条", path, store.size());
        } catch (IOException e) {
            logger.error("运维经验存储文件加载失败: {}", e.getMessage(), e);
        }
    }

    private static String now() {
        return Instant.now().toString();
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static boolean equalsIgnoreCaseTrim(String a, String b) {
        return nullToEmpty(a).trim().equalsIgnoreCase(nullToEmpty(b).trim());
    }

    /** 保存结果（含去重标记） */
    @Getter
    public static class SaveResult {
        private final OpsExperience experience;
        private final boolean deduplicated;

        public SaveResult(OpsExperience experience, boolean deduplicated) {
            this.experience = experience;
            this.deduplicated = deduplicated;
        }
    }

    /** 检索匹配结果 */
    @Getter
    public static class ExperienceMatch {
        private final OpsExperience experience;
        private final double score;
        private final boolean alertTypeMatched;
        private final boolean serviceMatched;

        public ExperienceMatch(OpsExperience experience, double score, boolean alertTypeMatched, boolean serviceMatched) {
            this.experience = experience;
            this.score = score;
            this.alertTypeMatched = alertTypeMatched;
            this.serviceMatched = serviceMatched;
        }

        /** 是否已确认的有效经验 */
        public boolean isConfirmed() {
            return experience.getStatus() == OpsExperience.Status.CONFIRMED;
        }
    }

    /** 供测试使用的语言环境无关小写工具（保留扩展点） */
    static String lower(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }
}

