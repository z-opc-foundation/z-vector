package com.zifang.z.vector.api.namespace;

import com.zifang.z.vector.api.DistanceMetric;
import com.zifang.z.vector.api.Filter;
import com.zifang.z.vector.api.IndexType;
import com.zifang.z.vector.api.SearchResult;
import com.zifang.z.vector.api.VectorCollection;
import com.zifang.z.vector.api.VectorException;
import com.zifang.z.vector.api.VectorPoint;
import com.zifang.z.vector.api.VectorStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link NamespacedVectorStore} 的权限 / 租户隔离 / 配额行为。
 * <p>
 * 底层 store 用测试内最小桩（只登记集合名），重点压门面自身的
 * 权限位、可见性过滤与配额回滚，不依赖 core 实现。
 */
class NamespacedVectorStoreTest {

    /** 最小桩：登记集合名，其余走接口默认（scroll/deleteByFilter 不被本测试触到） */
    static class StubStore implements VectorStore {
        final Set<String> collections = new LinkedHashSet<>();
        boolean closed;

        @Override public void createCollection(String name, int dimension, DistanceMetric metric) {
            collections.add(name);
        }

        @Override public void createCollection(String name, int dimension, DistanceMetric metric,
                                               IndexType indexType, Map<String, Object> indexParams,
                                               String description) {
            collections.add(name);
        }

        @Override public void setDefaultIndex(IndexType indexType, Map<String, Object> indexParams) { }
        @Override public VectorCollection getCollection(String name) { return null; }
        @Override public boolean deleteCollection(String name) { return collections.remove(name); }
        @Override public List<String> listCollections() { return new ArrayList<>(collections); }
        @Override public boolean hasCollection(String name) { return collections.contains(name); }
        @Override public void upsert(String collectionName, VectorPoint point) { }
        @Override public void upsertBatch(String collectionName, List<VectorPoint> points) { }
        @Override public VectorPoint getPoint(String collectionName, String id) { return null; }
        @Override public boolean deletePoint(String collectionName, String id) { return false; }
        @Override public void deletePoints(String collectionName, List<String> ids) { }
        @Override public long getPointCount(String collectionName) { return 0; }
        @Override public List<SearchResult> search(String collectionName, float[] queryVector,
                                                   int topK, Filter filter) { return new ArrayList<>(); }
        @Override public List<SearchResult> searchRange(String collectionName, float[] queryVector,
                                                        float distanceThreshold, int topK,
                                                        Filter filter) { return new ArrayList<>(); }
        @Override public List<List<SearchResult>> searchBatch(String collectionName,
                                                              List<float[]> queryVectors, int topK,
                                                              Filter filter) { return new ArrayList<>(); }
        @Override public void buildIndex(String collectionName) { }
        @Override public boolean isIndexed(String collectionName) { return false; }
        @Override public IndexType getIndexType(String collectionName) { return null; }
        @Override public void flush(String collectionName) { }
        @Override public void close() { closed = true; }
        @Override public boolean isClosed() { return closed; }
    }

    private final StubStore store = new StubStore();
    private final NamespaceManager manager = new NamespaceManager();

    private NamespacedVectorStore view(String namespace, String userId) {
        return new NamespacedVectorStore(store, manager, namespace, userId);
    }

    private void tenant(String name, String admin, String... moreUsers) {
        Namespace.Builder b = Namespace.builder(name).grant(admin, Namespace.Permission.ADMIN);
        for (String u : moreUsers) {
            b.grant(u, Namespace.Permission.READ, Namespace.Permission.WRITE);
        }
        manager.createNamespace(b.build());
    }

    @Test
    @DisplayName("ADMIN 建集合后自动挂到 namespace；WRITE-only 不能建；READ-only 不能写但能查")
    void permissionModel() {
        tenant("tenant-a", "alice", "bob-writer", "carol-reader");
        manager.getNamespace("tenant-a").revokePermission("bob-writer", Namespace.Permission.READ);
        manager.getNamespace("tenant-a").revokePermission("carol-reader", Namespace.Permission.WRITE);

        view("tenant-a", "alice").createCollection("docs", 4, DistanceMetric.COSINE);
        assertTrue(store.collections.contains("docs"));
        assertTrue(manager.getNamespaceCollections("tenant-a").contains("docs"),
                "建好的集合必须登记进 namespace，否则成员可见性会把它当成不存在");

        assertThrows(SecurityException.class,
                () -> view("tenant-a", "bob-writer").createCollection("x", 4, DistanceMetric.COSINE),
                "WRITE-only 用户不能建集合");
        assertThrows(SecurityException.class,
                () -> view("tenant-a", "carol-reader").upsert("docs",
                        new VectorPoint("p1", new float[4])),
                "READ-only 用户不能写");
        // READ-only 查询应当成功：空集合返回空列表，不抛异常
        assertTrue(view("tenant-a", "carol-reader").search("docs", new float[4], 5, null).isEmpty());
    }

    @Test
    @DisplayName("租户隔离：他方集合按不存在处理（getCollection null / 操作抛 VectorException / 列表过滤）")
    void tenantIsolation() {
        tenant("tenant-a", "alice");
        tenant("tenant-b", "bob");
        view("tenant-a", "alice").createCollection("a-docs", 4, DistanceMetric.COSINE);
        view("tenant-b", "bob").createCollection("b-docs", 4, DistanceMetric.COSINE);

        NamespacedVectorStore bobView = view("tenant-b", "bob");
        assertNull(bobView.getCollection("a-docs"), "他方集合必须不可见");
        assertFalse(bobView.hasCollection("a-docs"));
        assertThrows(VectorException.class, () -> bobView.search("a-docs", new float[4], 5, null));
        assertThrows(VectorException.class, () -> bobView.upsert("a-docs",
                new VectorPoint("p1", new float[4])));

        assertEquals(Arrays.asList("b-docs"), bobView.listCollections(),
                "列表必须只含本 namespace 的集合");
        assertEquals(Arrays.asList("a-docs"), view("tenant-a", "alice").listCollections());
    }

    @Test
    @DisplayName("配额超限抛 IllegalStateException 且回滚已建集合（store 不留孤儿）")
    void quotaRollback() {
        Namespace tiny = Namespace.builder("tiny")
                .maxCollections(1)
                .grant("alice", Namespace.Permission.ADMIN)
                .build();
        manager.createNamespace(tiny);
        NamespacedVectorStore v = view("tiny", "alice");

        v.createCollection("first", 4, DistanceMetric.COSINE);
        assertThrows(IllegalStateException.class,
                () -> v.createCollection("second", 4, DistanceMetric.COSINE));
        assertFalse(store.collections.contains("second"),
                "配额拒绝后底层 store 必须回滚，不能出现「store 有、namespace 无」的孤儿集合");
        assertEquals(new LinkedHashSet<>(Arrays.asList("first")), store.collections);
    }

    @Test
    @DisplayName("default namespace 无授权用户一律拒绝；不存在的 namespace 报 VectorException")
    void unknownUserAndNamespace() {
        // manager() 自带 default namespace（零授权）
        assertThrows(SecurityException.class,
                () -> view("default", "nobody").listCollections());

        assertThrows(VectorException.class,
                () -> view("ghost", "nobody").listCollections(),
                "namespace 不存在时不能靠 getNamespace 的 default 回落蒙混过关");
    }

    @Test
    @DisplayName("deleteCollection 解除登记；close 只留给 ADMIN")
    void deleteDetachesAndCloseIsAdminOnly() {
        tenant("tenant-a", "alice", "carol-reader");
        NamespacedVectorStore alice = view("tenant-a", "alice");
        alice.createCollection("docs", 4, DistanceMetric.COSINE);

        assertTrue(alice.deleteCollection("docs"));
        assertFalse(store.collections.contains("docs"));
        assertFalse(manager.getNamespaceCollections("tenant-a").contains("docs"),
                "删掉的集合必须从 namespace 登记表摘除");
        assertFalse(alice.deleteCollection("docs"));

        assertThrows(SecurityException.class, () -> view("tenant-a", "carol-reader").close(),
                "close 影响所有租户，必须 ADMIN");
        assertFalse(store.closed);
        view("tenant-a", "alice").close();
        assertTrue(store.closed);
    }
}
