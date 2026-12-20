package com.zifang.z.vector.core;

import com.zifang.z.vector.api.DistanceMetric;
import com.zifang.z.vector.api.QuantizationType;
import com.zifang.z.vector.api.SearchResult;
import com.zifang.z.vector.api.VectorException;
import com.zifang.z.vector.api.VectorPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 量化扫描公共路径（{@link InMemoryVectorStore#searchQuantized}）：
 * 默认量化接线（只吃 3 参 createCollection）、FP16 / INT8 重构检索与精确检索的
 * top-1 一致性、INT8 惰性训练、未配置量化的集合拒绝服务。
 */
class QuantizedSearchPathTest {

    private static final int DIM = 8;
    private static final float[] CENTER_A = {1f, 1f, 0, 0, 0, 0, 0, 0};
    private static final float[] CENTER_B = {-1f, -1f, 0, 0, 0, 0, 0, 0};

    private InMemoryVectorStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryVectorStore();
    }

    /** 两个相距很远、各自带固定噪声的簇（Random 用固定种子，测试可复现） */
    private void seedTwoClusters(String collection) {
        store.createCollection(collection, DIM, DistanceMetric.COSINE);
        Random rnd = new Random(42);
        List<VectorPoint> points = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            points.add(new VectorPoint("a" + i, jitter(CENTER_A, rnd, 0.05f)));
            points.add(new VectorPoint("b" + i, jitter(CENTER_B, rnd, 0.05f)));
        }
        store.upsertBatch(collection, points);
    }

    private static float[] jitter(float[] center, Random rnd, float amplitude) {
        float[] v = new float[center.length];
        for (int i = 0; i < v.length; i++) {
            v[i] = center[i] + (rnd.nextFloat() - 0.5f) * 2 * amplitude;
        }
        return v;
    }

    private static boolean isClusterA(String id) {
        return id.startsWith("a");
    }

    @Test
    @DisplayName("FP16 默认量化：3 参建集合吃到默认；量化检索与精确检索 top-1 一致且全落 A 簇")
    void fp16QuantizedScanMatchesExactTop1() {
        seedTwoClusters("docs");
        store.setDefaultQuantization(QuantizationType.FP16);
        store.createCollection("q", DIM, DistanceMetric.COSINE);
        assertEquals(QuantizationType.FP16, store.getQuantization("q"));
        assertEquals(QuantizationType.NONE, store.getQuantization("docs"),
                "没吃默认量化的集合必须报告 NONE");

        seedQuantizedCollection("q");
        List<SearchResult> exact = store.search("q", CENTER_A, 5, null);
        List<SearchResult> quantized = store.searchQuantized("q", CENTER_A, 5, null);

        assertEquals(5, quantized.size());
        assertEquals(exact.get(0).getVectorId(), quantized.get(0).getVectorId(),
                "FP16 重构误差不应翻转簇内 top-1");
        for (SearchResult hit : quantized) {
            assertTrue(isClusterA(hit.getVectorId()), "top-5 必须全落 A 簇: " + hit.getVectorId());
        }
    }

    @Test
    @DisplayName("INT8 惰性训练：首查自动从存量点 train，之后检索可用且 top-1 一致")
    void int8TrainsLazilyOnFirstQuery() {
        store.setDefaultQuantization(QuantizationType.INT8);
        store.createCollection("q", DIM, DistanceMetric.COSINE);
        seedQuantizedCollection("q");

        List<SearchResult> exact = store.search("q", CENTER_A, 1, null);
        List<SearchResult> quantized = store.searchQuantized("q", CENTER_A, 1, null);
        assertEquals(exact.get(0).getVectorId(), quantized.get(0).getVectorId());
        assertTrue(isClusterA(quantized.get(0).getVectorId()));
    }

    @Test
    @DisplayName("未配置量化的集合 searchQuantized 抛 VectorException；setDefaultQuantization(null) 关掉默认")
    void quantizationGatekeeping() {
        seedTwoClusters("docs");
        assertThrows(VectorException.class,
                () -> store.searchQuantized("docs", CENTER_A, 5, null),
                "没配置量化的集合必须拒绝量化检索");
        assertNull(store.getQuantization("ghost"), "集合不存在返回 null");

        store.setDefaultQuantization(QuantizationType.INT8);
        store.setDefaultQuantization(null);
        store.createCollection("off", DIM, DistanceMetric.COSINE);
        assertEquals(QuantizationType.NONE, store.getQuantization("off"));
    }

    @Test
    @DisplayName("6 参 createCollection 不吃默认量化（与 setDefaultIndex 语义对齐）")
    void explicitCreateCollectionIgnoresDefault() {
        store.setDefaultQuantization(QuantizationType.FP16);
        store.createCollection("explicit", DIM, DistanceMetric.COSINE,
                com.zifang.z.vector.api.IndexType.FLAT, null, null);
        assertEquals(QuantizationType.NONE, store.getQuantization("explicit"),
                "显式建集合的调用方自己负责量化，默认值只服务 3 参那支");
    }

    @Test
    @DisplayName("量化检索套 filter；查询维度不符抛 VectorException")
    void filterAndDimensionChecks() {
        store.setDefaultQuantization(QuantizationType.FP16);
        store.createCollection("q", DIM, DistanceMetric.COSINE);
        Random rnd = new Random(7);
        List<VectorPoint> points = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            points.add(new VectorPoint("a" + i, jitter(CENTER_A, rnd, 0.05f), tag("a", i)));
        }
        for (int i = 0; i < 5; i++) {
            points.add(new VectorPoint("b" + i, jitter(CENTER_B, rnd, 0.05f), tag("b", i)));
        }
        store.upsertBatch("q", points);

        com.zifang.z.vector.api.Filter keepA = com.zifang.z.vector.api.Filter.eq("cluster", "a");
        for (SearchResult hit : store.searchQuantized("q", CENTER_B, 10, keepA)) {
            assertTrue(isClusterA(hit.getVectorId()), "filter 必须作用在原始 payload 上");
        }
        assertThrows(VectorException.class,
                () -> store.searchQuantized("q", new float[3], 5, null));
    }

    private static java.util.Map<String, Object> tag(String cluster, int i) {
        java.util.Map<String, Object> m = new java.util.HashMap<>();
        m.put("cluster", cluster);
        m.put("idx", i);
        return m;
    }

    private void seedQuantizedCollection(String collection) {
        Random rnd = new Random(42);
        List<VectorPoint> points = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            points.add(new VectorPoint("a" + i, jitter(CENTER_A, rnd, 0.05f)));
            points.add(new VectorPoint("b" + i, jitter(CENTER_B, rnd, 0.05f)));
        }
        store.upsertBatch(collection, points);
    }
}
