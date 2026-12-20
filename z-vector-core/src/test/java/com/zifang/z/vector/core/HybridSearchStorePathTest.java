package com.zifang.z.vector.core;

import com.zifang.z.vector.api.DistanceMetric;
import com.zifang.z.vector.api.Filter;
import com.zifang.z.vector.api.SearchResult;
import com.zifang.z.vector.api.VectorException;
import com.zifang.z.vector.api.VectorPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 混合检索公共路径（{@link InMemoryVectorStore#hybridSearch} 一族）：
 * FTS 开关、向量/文本两通道融合、RRF 权重方向性、filter 双通道生效、CRUD 索引同步。
 * <p>
 * 融合形状（k=60，向量通道名次 v，文本通道名次 t）：
 * <pre>
 *   向量名次：d1=1, d3=2, d2=3（q=[1,0,0,0] 的 COSINE 距离序）
 *   文本名次：d2=1, d1=2（BM25 短文档占优），d3 零命中不入通道
 *   等权 RRF：d1=1/61+1/62≈0.03252 &gt; d2=1/63+1/61≈0.03227 → d1 第一
 *   文本权重 10：d1=1/61+10/62≈0.1777 &lt; d2=1/63+10/61≈0.1798 → d2 第一
 * </pre>
 */
class HybridSearchStorePathTest {

    private InMemoryVectorStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryVectorStore();
        store.createCollection("docs", 4, DistanceMetric.COSINE);
        store.enableFullTextSearch("docs", "text");

        store.upsert("docs", point("d1", new float[] {0.9f, 0.1f, 0, 0},
                "machine learning deep neural networks", "zh"));
        store.upsert("docs", point("d2", new float[] {-1f, 0, 0, 0},
                "machine learning", "zh"));
        store.upsert("docs", point("d3", new float[] {0.5f, 0.5f, 0, 0},
                "cooking recipes pasta", "zh"));
    }

    private static VectorPoint point(String id, float[] vector, String text, String lang) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("text", text);
        payload.put("lang", lang);
        return new VectorPoint(id, vector, payload);
    }

    private static final float[] QUERY = {1f, 0, 0, 0};

    @Test
    @DisplayName("等权 RRF：向量通道主导，d1 第一，payload 带 _rrf_score")
    void equalWeightsVectorChannelWins() {
        List<SearchResult> hits = store.hybridSearch("docs", QUERY, "machine learning", 3, null, 1, 1);
        assertEquals(3, hits.size(), "三个点都应出现在融合结果里");
        assertEquals("d1", hits.get(0).getVectorId());
        assertNotNull(hits.get(0).getPayload().get("_rrf_score"), "融合分数必须注入 payload");
        assertTrue(hits.get(0).getPayload().containsKey("text"),
                "原 payload 必须保留");
    }

    @Test
    @DisplayName("文本权重 10：BM25 短文档 d2 翻盘到第一 —— 权重方向性成立")
    void highTextWeightFlipsRanking() {
        List<SearchResult> hits = store.hybridSearch("docs", QUERY, "machine learning", 3, null, 1, 10);
        assertEquals("d2", hits.get(0).getVectorId());
        assertEquals("d1", hits.get(1).getVectorId());
    }

    @Test
    @DisplayName("weighted 版走加权融合，注入 _weighted_score")
    void weightedFusionVariant() {
        List<SearchResult> hits = store.hybridSearchWeighted("docs", QUERY, "machine learning",
                3, null, 1, 1);
        assertFalse(hits.isEmpty());
        assertNotNull(hits.get(0).getPayload().get("_weighted_score"));
    }

    @Test
    @DisplayName("filter 同时作用于向量通道与文本通道")
    void filterAppliesToBothChannels() {
        store.upsert("docs", point("d4", new float[] {-1f, 0, 0, 0},
                "machine learning robots", "en"));

        Filter en = Filter.eq("lang", "en");
        List<SearchResult> hits = store.hybridSearch("docs", QUERY, "machine learning", 5, en, 1, 1);
        assertFalse(hits.isEmpty());
        for (SearchResult hit : hits) {
            assertEquals("d4", hit.getVectorId(),
                    "en 过滤后唯一候选是 d4：向量通道里 zh 点必被滤掉，文本通道同理");
        }
    }

    @Test
    @DisplayName("未开启 FTS 的集合 hybridSearch 抛 VectorException；开关状态可查询")
    void ftsNotEnabledThrows() {
        store.createCollection("nofts", 4, DistanceMetric.COSINE);
        assertFalse(store.isFullTextSearchEnabled("nofts"));
        assertTrue(store.isFullTextSearchEnabled("docs"));
        assertThrows(VectorException.class,
                () -> store.hybridSearch("nofts", QUERY, "machine learning", 3, null, 1, 1));
    }

    @Test
    @DisplayName("CRUD 同步：新点即时可搜、删除后消失、text 字段清空的点退索引")
    void ftsIndexStaysInSync() {
        store.upsert("docs", point("d5", new float[] {0.8f, 0.2f, 0, 0}, "quantum computing", "zh"));
        List<SearchResult> before = store.hybridSearch("docs", QUERY, "quantum", 5, null, 0.1, 1);
        assertEquals("d5", before.get(0).getVectorId(), "upsert 的新点必须立即进文本通道");

        store.deletePoint("docs", "d5");
        for (SearchResult hit : store.hybridSearch("docs", QUERY, "quantum", 5, null, 0.1, 1)) {
            assertFalse(hit.getVectorId().equals("d5"), "删除的点必须同时退出文本通道");
        }

        // text 字段置空 → 摘除索引（幂等替换语义）；用纯文本通道（vectorWeight=0）观察
        Map<String, Object> cleared = new HashMap<>();
        cleared.put("lang", "zh");
        store.upsert("docs", new VectorPoint("d2", new float[] {-1f, 0, 0, 0}, cleared));
        List<SearchResult> after = store.hybridSearch("docs", QUERY, "machine learning", 5, null, 0, 1);
        for (SearchResult hit : after) {
            assertFalse(hit.getVectorId().equals("d2"), "text 字段为 null 的点不应再被文本通道命中");
        }
    }

    @Test
    @DisplayName("queryText 为空或双权重 ≤ 0 抛 VectorException")
    void argumentValidation() {
        assertThrows(VectorException.class,
                () -> store.hybridSearch("docs", QUERY, "  ", 3, null, 1, 1));
        assertThrows(VectorException.class,
                () -> store.hybridSearch("docs", QUERY, "machine learning", 3, null, 0, 0));
    }
}
