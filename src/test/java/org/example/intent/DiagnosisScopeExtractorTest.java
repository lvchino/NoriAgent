package org.example.intent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 诊断范围抽取器测试。
 *
 * <p>Jev 只负责意图分类，服务名与范围必须由本组件单独抽取并校验。覆盖：</p>
 * <ul>
 *   <li>显式全量关键词 → ALL_ACTIVE_ALERTS；</li>
 *   <li>已知服务名精确匹配 → SPECIFIC_SERVICE（source=service-list-match）；</li>
 *   <li>常见服务命名模式（xxx-service）→ SPECIFIC_SERVICE，未验证时标记 regex-unverified；</li>
 *   <li>无法可靠判断 → null（调用方降级为 CLARIFY，不猜测范围）；</li>
 *   <li>从告警文本构建已知服务列表，排除「server/service」等非服务词。</li>
 * </ul>
 */
class DiagnosisScopeExtractorTest {

    private DiagnosisScopeExtractor extractor;

    @BeforeEach
    void setUp() {
        extractor = new DiagnosisScopeExtractor();
    }

    @Test
    void shouldExtractAllActiveAlertsOnExplicitKeyword() {
        DiagnosisScope scope = extractor.extract("分析当前所有活动告警，逐条排查并生成报告。", Set.of());
        assertNotNull(scope);
        assertTrue(scope.isAllActiveAlerts());
        assertEquals("keyword:all", scope.getExtractionSource());
    }

    @Test
    void shouldExtractAllActiveAlertsOnEnglishKeyword() {
        DiagnosisScope scope = extractor.extract("analyze all active alerts and produce a report", Set.of());
        assertNotNull(scope);
        assertTrue(scope.isAllActiveAlerts());
    }

    @Test
    void shouldMatchKnownServiceExactly() {
        DiagnosisScope scope = extractor.extract("检查一下 payment-service 的 CPU 告警原因。",
                Set.of("payment-service", "order-service"));
        assertNotNull(scope);
        assertTrue(scope.isSpecificService());
        assertEquals("payment-service", scope.getServiceName());
        assertEquals("service-list-match", scope.getExtractionSource());
    }

    @Test
    void shouldExtractServiceSuffixPatternAsUnverifiedWhenNotInKnownList() {
        DiagnosisScope scope = extractor.extract("排查一下 inventory-service 的告警", Set.of("payment-service"));
        assertNotNull(scope);
        assertTrue(scope.isSpecificService());
        assertEquals("inventory-service", scope.getServiceName());
        assertEquals("regex-unverified", scope.getExtractionSource(),
                "未在已知列表命中时应标记未验证，由下游明确反馈无匹配告警，而不是扩散到全量");
    }

    @Test
    void shouldReturnNullWhenScopeCannotBeDetermined() {
        assertNull(extractor.extract("帮我处理一下那个问题。", Set.of("payment-service")));
        assertNull(extractor.extract("看看是不是有异常", Set.of()));
        assertNull(extractor.extract("", Set.of()));
        assertNull(extractor.extract(null, Set.of()));
    }

    @Test
    void shouldNotTreatServerOrServiceAsServiceName() {
        // 「服务器」「service」等词不应被误抽取为服务名
        DiagnosisScope scope = extractor.extract("服务器负载高怎么办", Set.of());
        assertNull(scope, "泛化词不应被当作具体服务名");
    }

    @Test
    void shouldBuildKnownServicesFromAlertTexts() {
        Set<String> services = extractor.extractKnownServicesFromAlerts(List.of(
                "{\"alerts\":[{\"description\":\"payment-service CPU high\"},{\"description\":\"order-api down\"}]}",
                "gateway-server 无响应"
        ));
        assertTrue(services.contains("payment-service"));
        assertTrue(services.contains("order-api"));
        assertTrue(services.contains("gateway-server"));
        // 排除泛化词
        assertTrue(services.stream().noneMatch(s -> s.equals("server") || s.equals("service")));
    }

    @Test
    void multipleServiceCandidatesShouldStillReturnSingleScope() {
        // 出现多个候选时取第一个，范围本身不明确的情况由下游 CLARIFY 兜底
        DiagnosisScope scope = extractor.extract("对比 payment-service 和 order-service 的告警",
                Set.of("payment-service", "order-service"));
        assertNotNull(scope);
        assertTrue(scope.isSpecificService());
    }
}
