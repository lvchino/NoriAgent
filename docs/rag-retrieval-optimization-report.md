# NoriAgent RAG 检索质量优化报告

> 一份从"线上问答答非所问"出发，逐层定位到**分片策略 → 检索兜底 → 提示词工程**的完整排障与优化记录。
> 场景：运维知识库问答（DOC_QA），底层为 Milvus 向量检索 + BM25 关键词检索（RRF 融合）+ DashScope 大模型生成。

---

## 0. 背景与链路

用户问题经意图路由判定为 `DOC_QA` 后，进入 RAG 链路：

```
用户问题
  → VectorSearchService.searchSimilarDocuments(query, topK)   // 混合检索：向量 + BM25，RRF 融合取 Top-K
  → RagService.buildContext(results)                          // 把召回分片拼成"参考资料"上下文
  → RagService.buildPrompt(question, context)                 // 组装提示词
  → DashScope 大模型流式生成                                    // 依据上下文作答
  → SSE 回传前端
```

文档入库链路：

```
/api/upload 或 /api/reindex
  → VectorIndexService.indexSingleFile(path)
  → DocumentChunkService.chunkDocument(content)   // Markdown 智能分片
  → 逐片 embedding → 写入 Milvus（向量）+ 关键词索引（BM25）
```

一次典型的失败问答（用户提问"运维手册中，HighCPUUsage 告警有哪些排查步骤？"）暴露出**三层**问题，下面逐层拆解。

---

## 1. 问题一：分片策略缺陷，产生"光杆标题"空分片

### 1.1 现象

模型回答"参考资料中只有 `## 排查步骤` 标题，没有实际步骤内容，无法作答"。
但打开原始文档 `cpu_high_usage.md`，`## 排查步骤` 下明明有完整的**步骤 1~4**（含工具、参数、查询语句）。

### 1.2 根因分析（代码走查）

`DocumentChunkService.splitByHeadings()` 用正则 `^(#{1,6})\s+(.+)$` 匹配标题，**把每一级标题都当作分节边界**：

```java
// 修复前：# / ## / ### / #### ... 每级标题都切一刀
Pattern headingPattern = Pattern.compile("^(#{1,6})\\s+(.+)$", Pattern.MULTILINE);
while (matcher.find()) {
    if (lastEnd < matcher.start()) {
        String sectionContent = content.substring(lastEnd, matcher.start()).trim();
        if (!sectionContent.isEmpty()) {
            sections.add(new Section(currentTitle, sectionContent, lastEnd));
        }
    }
    currentTitle = matcher.group(2).trim();
    lastEnd = matcher.start();
}
```

对照文档结构走一遍：

```
## 排查步骤          ← L15，父标题
                     ← L16，空行
### 步骤1: 获取当前时间  ← L17，子标题（真正正文从这里开始）
### 步骤2: 查询系统日志
### 步骤3: 分析CPU消耗进程
### 步骤4: 查询应用日志
```

当循环处理到 `### 步骤1` 时，`content.substring(排查步骤起点, 步骤1起点).trim()` 的结果 = **`"## 排查步骤"` 这一行光杆标题**（父子标题之间只有空行）。于是：

- 生成了一个 `content = "## 排查步骤"`、几乎没有正文的**空分片**；
- 真正的步骤内容被切进了标题为"步骤1: 获取当前时间""步骤2: 查询系统日志"…的**独立分片**；
- 这些独立分片的标题/正文里**不含"排查步骤"这个词**，与查询词"排查步骤"的字面（BM25）和语义（向量）匹配都弱，**排不进 Top-K**。

最终召回的 3 个分片：告警名称定义（含 HighCPUUsage）+ 两个空的"## 排查步骤"标题块。模型看到的证据里确实没有步骤正文——**它拒绝作答其实是"正确"的**，问题出在上游分片。

### 1.3 修复方案

**核心思路**：让子标题连同正文归属到父章节，从源头杜绝"光杆标题"分片。

```java
// 修复后：只在 # / ## 级别断节，### 及更深子标题不切断父章节
private static final int SECTION_HEADING_LEVEL = 2;

while (matcher.find()) {
    // 更深的子标题（### 及以下）不作为分节边界，连同正文随父章节进入同一分片
    if (matcher.group(1).length() > SECTION_HEADING_LEVEL) {
        continue;
    }
    if (lastEnd < matcher.start()) {
        addSectionIfMeaningful(sections, currentTitle,
                content.substring(lastEnd, matcher.start()), lastEnd);
    }
    currentTitle = matcher.group(2).trim();
    lastEnd = matcher.start();
}
```

配套两个守卫方法，**过滤掉除标题行外没有任何正文的分片**（如文档主标题下方紧跟子标题的情况）：

```java
private void addSectionIfMeaningful(List<Section> sections, String title,
                                    String rawContent, int startIndex) {
    String sectionContent = rawContent.trim();
    if (sectionContent.isEmpty() || !hasBodyBeyondHeading(sectionContent)) {
        return; // 光杆标题，丢弃
    }
    sections.add(new Section(title, sectionContent, startIndex));
}

private boolean hasBodyBeyondHeading(String sectionContent) {
    int newline = sectionContent.indexOf('\n');
    if (newline < 0) {
        return !sectionContent.startsWith("#"); // 只有一行且是标题 → 无正文
    }
    return !sectionContent.substring(newline + 1).trim().isEmpty();
}
```

修复后，`## 排查步骤` 分节 = `## 排查步骤` + 步骤 1~4 全部正文（约 600 字，落在单片 maxSize=800 内），成为一个**标题与正文齐全**的分片，标题即"排查步骤"，查询"排查步骤"时字面 + 语义双路强命中。

### 1.4 关键教训：改分片必须重建索引

分片逻辑改完，**Milvus 里存的仍是旧的坏分片**，不重建索引修复不生效。
项目原本只有"上传单文件时顺带索引"（`/api/upload → indexSingleFile`），没有批量重建入口，而 `indexDirectory()` 早已实现却从未被任何 Controller 暴露。

补一个幂等的重建入口：

```java
@PostMapping("/api/reindex")
public ResponseEntity<?> reindex(@RequestParam(value = "path", required = false) String path) {
    String targetPath = (path != null && !path.trim().isEmpty()) ? path : fileUploadConfig.getPath();
    VectorIndexService.IndexingResult result = vectorIndexService.indexDirectory(targetPath);
    // ... 汇总 totalFiles / successCount / failCount / durationMs 返回
}
```

因为 `indexSingleFile` 会先按 `metadata["_source"]` 删除该文件旧分片再写入，所以 reindex 是**幂等覆盖**。

> ⚠️ 重建必须走**原上传目录**（`./uploads`）。若用 `?path=./aiops-docs` 重建，`_source` 路径与 uploads 版本不同，删不掉旧分片，会产生**重复分片**。

### 1.5 效果

重建索引后复测，`## 排查步骤` 分片已含步骤 1~4 完整正文，模型能正确罗列排查流程。**问题一解决**。

---

## 2. 问题二：检索层缺少"证据充分性"兜底

### 2.1 现象与反思

问题一修复后答案正确了，但进一步反思发现一个**架构层面的隐患**：

> 大模型这次"拒答"其实是**做了它被要求做的兜底**——没看到步骤正文就不编造"手册里的步骤"。这是好事。
> 真正缺的是**检索层的兜底**：当前程序只判断"是否检索到结果"（`results.isEmpty()`），**没有判断检索到的结果是否足以回答问题**（是不是只有标题、正文是否缺失）。三个分片虽然"非空"，但缺少步骤正文，就被直接交给了模型。

换句话说：**"检索到 N 条结果" ≠ "检索到能回答问题的证据"**。前者是数量判断，后者是质量判断，原链路只有前者。

### 2.2 设计原则

- **不能指望大模型凭通用知识补写**：用户问的是"**这份运维手册**有哪些步骤"，通用的 CPU 排查建议 ≠ 手册原文。宁可如实告知"内容不完整"，也不要让模型幻觉出看似合理的答案。
- **兜底应放在检索层**：让所有 RAG 调用方（问答、以及把检索当工具的 ReAct/诊断链路）都受益，而不是在每个上层各写一遍。
- **优雅降级**：兜底逻辑自身失败（如 Milvus 查询异常）不能拖垮主检索，降级为"不扩展"即可。

### 2.3 修复方案

在 `VectorSearchService` 检索层加两级兜底：

#### (1) 薄分片检测 + 相邻正文补取

召回结果里若存在"仅标题 / 正文过薄"的分片，依据其**稳定块 ID** 向后补取同一文档的相邻分片（即标题下的正文）。

关键设计——**复用稳定块 ID 精准补取**：分片入库时 `id = computeChunkId(source, chunkIndex) = UUID.nameUUIDFromBytes(source + "_" + chunkIndex)`，是确定性的。因此可以直接算出 `chunkIndex+1 … +window` 的主键，用 `id in [...]` 精准查回，无需依赖 JSON 字段的范围查询：

```java
public static final int THIN_CHUNK_MIN_CHARS = 40;      // 正文少于此值判为"过薄"
public static final int THIN_EXPAND_FORWARD_WINDOW = 4; // 向后补取的分片数上限

private List<SearchResult> expandThinResults(List<SearchResult> results) {
    // 收集已在结果中的块 ID，避免重复
    Set<String> presentIds = ...;
    List<SearchResult> expanded = new ArrayList<>(results);
    for (SearchResult r : results) {
        if (!isThinContent(r.getContent())) continue;       // 只处理薄分片
        // 从 metadata 解析 _source 与 chunkIndex
        // 计算 chunkIndex+1 .. +window 的稳定 ID，按主键补取
        for (int k = chunkIndex + 1; k <= chunkIndex + THIN_EXPAND_FORWARD_WINDOW; k++) {
            String nid = VectorIndexService.computeChunkId(source, k);
            if (presentIds.add(nid)) neighborIds.add(nid);
        }
        List<SearchResult> neighbors = fetchChunksByIds(neighborIds); // Milvus query, id in [...]
        // 标记 matchedBy="expand" 后追加到结果尾部
    }
    return expanded; // 单层扩展，不对补取到的分片再递归扩展
}
```

薄分片判定（可复用的静态方法）：

```java
public static boolean isThinContent(String content) {
    if (content == null) return true;
    String trimmed = content.trim();
    if (trimmed.isEmpty()) return true;
    if (trimmed.startsWith("#")) {                 // 以 Markdown 标题开头
        int nl = trimmed.indexOf('\n');
        if (nl < 0 || trimmed.substring(nl + 1).trim().isEmpty()) {
            return true;                           // 只有一行标题，或标题外无正文
        }
    }
    return trimmed.length() < THIN_CHUNK_MIN_CHARS; // 正文过短
}
```

> 说明：问题一的分片修复已让"光杆标题"分片不再产生，本级兜底属于**纵深防御**——既覆盖历史遗留的旧索引数据，也覆盖将来其它文档出现的类似结构，让检索层本身具备"证据自愈"能力。

#### (2) 证据充分性守卫：不足则如实告知

补取之后，在 `RagService.queryStream` 增加一道质量闸门。若结果里**没有任何一个非薄分片**，说明证据确实不足，直接如实回复用户，**不进入大模型生成**：

```java
public static boolean hasSufficientEvidence(List<SearchResult> results) {
    if (results == null || results.isEmpty()) return false;
    for (SearchResult r : results) {
        if (!isThinContent(r.getContent())) return true; // 至少有一个实质内容分片
    }
    return false;
}
```

```java
// RagService.queryStream
if (searchResults.isEmpty()) {
    callback.onComplete("抱歉，我在知识库中没有找到相关信息来回答您的问题。", "");
    return;
}
// 检索层证据兜底：补取后仍只有标题、缺少正文，则如实告知，不交给模型凭通用知识补写
if (!VectorSearchService.hasSufficientEvidence(searchResults)) {
    callback.onComplete("我在知识库中检索到了相关条目，但只有标题、缺少正文内容，无法据此准确回答。" +
                        "请确认文档是否已正确索引，或补充该主题的完整内容后重试。", "");
    return;
}
```

> 该"证据不足"消息通过 `onComplete` 下发。链路上 `ChatRouter.runDocQa` 的 `onComplete` 已有兜底：当流式累加器为空而 `fullContent` 非空时补发内容，因此前端能正常收到这句话（与"检索为空"走同一条已验证的路径）。

### 2.4 效果

- 命中历史坏分片时：自动补取其后的正文分片，模型拿到完整证据 → 正常作答；
- 补取后仍无正文时：明确告知用户"内容不完整/请确认索引"，**不产生幻觉答案**。

检索层从"只看有没有结果"升级为"看证据够不够"。**问题二解决**。

---

## 3. 问题三：提示词导致答案回显内部编号 + 冗余补充

### 3.1 现象

答案内容正确后，暴露出**表达层**问题：

- 满篇"【参考资料 2】""参考资料 3 描述的是磁盘告警，不得混用"——把**内部检索编号**回显给了用户；
- 结尾附加大量与问题无关的"补充说明""注意事项""免责声明"。

### 3.2 根因

这**是 LLM 的行为，但由提示词诱导**：

```java
// 修复前
context.append("【参考资料 ").append(i + 1).append("】\n");   // 上下文用"参考资料 N"标注每段
...
"你是一个专业的AI助手。请根据以下参考资料回答用户的问题。\n\n"
+ "参考资料：\n%s\n" + "用户问题：%s\n\n"
+ "请基于上述参考资料给出准确、详细的回答。如果参考资料中没有相关信息，请明确说明。"
```

- 上下文用 `【参考资料 N】` 标注 → 模型顺着把编号回显进答案；
- 指令只说"准确、详细"，**没有约束边界** → 模型自由发挥出元评论和补充说明。

### 3.3 修复方案

**(1) 内部标签去"参考资料"化**（降低回显概率）：

```java
context.append("【文档 ").append(i + 1).append("】\n"); // 中性标记
```

**(2) 重写提示词，加入 4 条明确约束**：

```java
"你是 NoriAgent 智能运维助手。请仅依据下面提供的运维文档内容，直接、准确地回答用户的问题。\n\n"
+ "运维文档内容：\n%s\n" + "用户问题：%s\n\n"
+ "回答要求：\n"
+ "1. 用自然语言直接作答，禁止提及\"参考资料\"\"文档\"\"片段\"及其编号（如资料1、文档2）等内部来源标签，也不要评判哪段内容相关或不相关。\n"
+ "2. 只回答用户问题本身，不要添加与问题无关的补充说明、注意事项、免责声明或额外建议。\n"
+ "3. 若文档中包含可执行步骤、命令或参数，请完整、条理清晰地列出（可使用有序列表或代码块）。\n"
+ "4. 若文档中确实没有能回答该问题的信息，请简洁说明知识库中未找到相关内容，不要编造。"
```

同时把助手身份从"专业的AI助手"改为"NoriAgent 智能运维助手"，与前端品牌统一。

### 3.4 效果与边界说明

答案变为**直接罗列步骤 1~4**（工具/参数/查询语句），不再出现内部编号和无关补充。

> ⚠️ 边界：若某条信息（如"限定 ap-guangzhou 地域"）**本就是文档正文内容**，那它属于答案该有的信息，不算冗余；提示词约束的是模型**自己额外发挥**的元评论。另外 LLM 输出非 100% 确定，个别措辞可能仍有出入——提示词工程是"强约束"而非"硬保证"。

---

## 4. 架构反思与面试要点

### 4.1 三层问题，一层表象

一次"答非所问"的问答，背后是**三个不同层次**的缺陷叠加，且**表象在最上层（模型输出），根因在最下层（分片）**：

| 层次 | 问题 | 修复 | 归属 |
|---|---|---|---|
| 数据/索引层 | 分片按每级标题切，产生光杆标题空分片 | `SECTION_HEADING_LEVEL=2` + 过滤无正文分片 + `/api/reindex` 重建 | DocumentChunkService / FileUploadController |
| 检索层 | 只判断"有没有结果"，不判断"证据够不够" | 薄分片检测 + 稳定 ID 相邻补取 + 证据充分性守卫 | VectorSearchService / RagService |
| 生成层 | 提示词诱导回显内部编号、无边界约束 | 中性标签 + 4 条回答约束 | RagService.buildPrompt |

**排障方法论**：不要被"模型答得不好"的表象带偏去调模型/换模型；顺着 RAG 链路**从下往上**逐层验证证据（分片内容 → 召回结果 → 上下文 → 提示词 → 输出），才能定位到真正的根因层。

### 4.2 值得展开讲的设计点

1. **职责边界**：大模型负责"根据证据组织语言"，不负责"补全缺失的证据"。证据不足时，**检索层/应用层应显式失败或自愈**，而不是把烂证据丢给模型指望它兜底。幻觉的根源往往是"喂了不完整/不相关的上下文还硬要它答"。
2. **纵深防御**：即使分片已从源头修好，检索层仍保留"薄分片补取"兜底，覆盖历史数据与未来其它文档结构。好的系统不依赖"上游永远正确"。
3. **稳定 ID 的价值**：`computeChunkId(source, chunkIndex)` 这个确定性 UUID 让"补取相邻分片"退化为一次简单的主键 `IN` 查询，无需额外的父子关系表或 JSON 范围查询——**入库时的一个设计决定，让检索期的兜底变得极其廉价**。
4. **幂等与可运维**：reindex 借 `deleteExistingData(by _source)` 实现幂等覆盖；并明确了"必须走原上传目录，否则 `_source` 不一致会产生重复分片"的运维红线。
5. **优雅降级**：兜底补取全程 try/catch，Milvus 异常时降级为"不扩展"，绝不拖垮主检索；这与项目既有的"混合检索单路失败降级"风格一致。
6. **提示词工程是约束不是保证**：能显著改善输出风格与边界，但 LLM 有不确定性；对"必须准确"的诉求，靠的是检索层证据质量，而非提示词。

### 4.3 可继续优化方向（体现前瞻性）

- **分片**：引入"标题路径（breadcrumb）"作为分片前缀（如 `CPU告警处理 > 排查步骤 > 步骤2`），进一步提升召回相关性；对超长章节按语义而非纯段落切分。
- **检索**：薄分片补取可扩展为"父章节聚合"（把同一 `##` 下所有子分片聚合为一个证据单元）；引入 rerank 模型对 Top-K 精排。
- **可观测**：把"是否触发补取、证据是否充分、是否走了拒答"打点上报，形成 RAG 质量监控。
- **评测**：建立 DOC_QA 的离线评测集（问题 → 期望命中分片/答案要点），量化每次分片/提示词调整的召回率与答案质量，避免"改一处、坏一处"。

---

## 5. 附：涉及文件与关键改动清单

| 文件 | 改动 |
|---|---|
| `service/DocumentChunkService.java` | 新增 `SECTION_HEADING_LEVEL=2`，`splitByHeadings` 只在 #/## 断节；新增 `addSectionIfMeaningful` / `hasBodyBeyondHeading` 过滤光杆标题分片 |
| `controller/FileUploadController.java` | 新增 `POST /api/reindex`，暴露既有 `indexDirectory()`，幂等重建知识库索引 |
| `service/VectorSearchService.java` | 新增检索层兜底：`expandThinResults`（薄分片相邻补取）、`fetchChunksByIds`（按稳定 ID 主键查询）、`isThinContent`、`hasSufficientEvidence`；`searchSimilarDocuments` 末尾接入兜底 |
| `service/RagService.java` | `queryStream` 增加"证据充分性守卫"，不足则如实告知不进入生成；`buildContext` 标签 `【参考资料 N】→【文档 N】`；`buildPrompt` 重写为含 4 条约束的提示词 |

**生效方式**：以上均为后端改动，需在 IDE 中 Rebuild + 重启；分片改动还需调用 `POST /api/reindex` 重建索引后才对已有文档生效。

---

*报告结束。*
