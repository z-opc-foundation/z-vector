package com.zifang.z.vector.api.namespace;

import com.zifang.z.vector.api.DistanceMetric;
import com.zifang.z.vector.api.Filter;
import com.zifang.z.vector.api.IndexType;
import com.zifang.z.vector.api.QuantizationType;
import com.zifang.z.vector.api.SearchResult;
import com.zifang.z.vector.api.VectorCollection;
import com.zifang.z.vector.api.VectorException;
import com.zifang.z.vector.api.VectorPoint;
import com.zifang.z.vector.api.VectorStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 多租户 VectorStore 门面 — 把一个底层 store 按 namespace 切成互不可见的租户视图。
 * <p>
 * 每个实例绑定一个 {@code (namespace, userId)}；所有操作先过
 * {@link NamespaceManager} 的权限校验（无权限抛 {@link SecurityException}），
 * 集合级操作再过<b>成员可见性</b>校验 —— 不属于本 namespace 的集合按「不存在」处理，
 * 且与底仓语义对齐：{@code getCollection} 返 null、{@code deleteCollection} 返 false、
 * 其余操作抛 {@link VectorException}，从而实现租户隔离。
 * <p>
 * <b>权限模型</b>（{@link Namespace.Permission} 位掩码；持有 ADMIN 即隐含 READ 与 WRITE）：
 * <ul>
 *   <li>{@code ADMIN}：createCollection / deleteCollection / setDefaultIndex /
 *       setDefaultQuantization / enableFullTextSearch / close</li>
 *   <li>{@code WRITE}：upsert / delete / deleteByFilter / buildIndex / flush</li>
 *   <li>{@code READ}：一切查询（search / get / count / scroll / hybrid / quantized）</li>
 * </ul>
 * <p>
 * createCollection 成功后自动挂到本 namespace（受 {@link Namespace#getMaxCollections()}
 * 配额约束，超限抛 {@link IllegalStateException} 并回滚已建集合）；deleteCollection
 * 成功后自动从 namespace 摘除。其余方法纯委托。
 * <p>
 * 注意：{@link NamespaceManager#getNamespace(String)} 对未知 namespace 会回落 default，
 * 本类用 {@link NamespaceManager#namespaceExists(String)} 挡在前面 —— 绑定了不存在的
 * namespace 的实例所有操作直接抛 {@link VectorException}。
 */
public class NamespacedVectorStore implements VectorStore {

    private final VectorStore delegate;
    private final NamespaceManager manager;
    private final String namespace;
    private final String userId;

    public NamespacedVectorStore(VectorStore delegate, NamespaceManager manager,
                                 String namespace, String userId) {
        if (delegate == null || manager == null) {
            throw new VectorException("delegate and namespaceManager must not be null");
        }
        this.delegate = delegate;
        this.manager = manager;
        this.namespace = namespace;
        this.userId = userId;
    }

    public String getNamespace() {
        return namespace;
    }

    public String getUserId() {
        return userId;
    }

    // ==================== 权限与可见性 ====================

    private void requirePermission(Namespace.Permission permission) {
        if (!manager.namespaceExists(namespace)) {
            throw new VectorException("Namespace not found: " + namespace);
        }
        // Namespace.Permission 是朴素位掩码（ADMIN=4 不含 READ=1/WRITE=2），
        // 但「管理员」必须能读写自己的租户 —— ADMIN 隐含一切在本门面内裁定
        if (manager.checkPermission(namespace, userId, Namespace.Permission.ADMIN)) {
            return;
        }
        manager.requirePermission(namespace, userId, permission);
    }

    /** 成员可见性：不属于本 namespace 的集合按「不存在」处理（租户隔离） */
    private boolean visible(String collectionName) {
        if (!manager.namespaceExists(namespace)) {
            throw new VectorException("Namespace not found: " + namespace);
        }
        return manager.getNamespaceCollections(namespace).contains(collectionName);
    }

    private void requireMembership(String collectionName) {
        if (!visible(collectionName)) {
            throw new VectorException("Collection not found: " + collectionName);
        }
    }

    /** 查询类：先 ADMIN/权限无关的成员校验，再 READ 权限 */
    private void requireReadable(String collectionName) {
        requireMembership(collectionName);
        requirePermission(Namespace.Permission.READ);
    }

    private void requireWritable(String collectionName) {
        requireMembership(collectionName);
        requirePermission(Namespace.Permission.WRITE);
    }

    // ==================== Collection 管理 ====================

    @Override
    public void createCollection(String name, int dimension, DistanceMetric metric) {
        requirePermission(Namespace.Permission.ADMIN);
        delegate.createCollection(name, dimension, metric);
        attachToNamespace(name);
    }

    @Override
    public void createCollection(String name, int dimension, DistanceMetric metric,
                                 IndexType indexType, Map<String, Object> indexParams,
                                 String description) {
        requirePermission(Namespace.Permission.ADMIN);
        delegate.createCollection(name, dimension, metric, indexType, indexParams, description);
        attachToNamespace(name);
    }

    /** 配额超限（IllegalStateException）时回滚已建集合，避免「store 有、namespace 无」的孤儿 */
    private void attachToNamespace(String name) {
        try {
            manager.addCollectionToNamespace(namespace, name);
        } catch (RuntimeException e) {
            delegate.deleteCollection(name);
            throw e;
        }
    }

    @Override
    public void setDefaultIndex(IndexType indexType, Map<String, Object> indexParams) {
        requirePermission(Namespace.Permission.ADMIN);
        delegate.setDefaultIndex(indexType, indexParams);
    }

    @Override
    public VectorCollection getCollection(String name) {
        // 「不存在返 null」与底仓一致 —— 他方集合同不可见，静默返回
        if (!visible(name)) {
            return null;
        }
        requirePermission(Namespace.Permission.READ);
        return delegate.getCollection(name);
    }

    @Override
    public boolean deleteCollection(String name) {
        requirePermission(Namespace.Permission.ADMIN);
        // 「不存在返 false」与底仓一致 —— 含重复删除已摘除登记的集合
        if (!visible(name)) {
            return false;
        }
        boolean removed = delegate.deleteCollection(name);
        if (removed) {
            manager.removeCollectionFromNamespace(namespace, name);
        }
        return removed;
    }

    @Override
    public List<String> listCollections() {
        requirePermission(Namespace.Permission.READ);
        List<String> visible = new ArrayList<>(manager.getNamespaceCollections(namespace));
        visible.retainAll(delegate.listCollections());
        return visible;
    }

    @Override
    public boolean hasCollection(String name) {
        requirePermission(Namespace.Permission.READ);
        return manager.namespaceExists(namespace)
                && manager.getNamespaceCollections(namespace).contains(name)
                && delegate.hasCollection(name);
    }

    // ==================== 向量 CRUD ====================

    @Override
    public void upsert(String collectionName, VectorPoint point) {
        requireWritable(collectionName);
        delegate.upsert(collectionName, point);
    }

    @Override
    public void upsertBatch(String collectionName, List<VectorPoint> points) {
        requireWritable(collectionName);
        delegate.upsertBatch(collectionName, points);
    }

    @Override
    public VectorPoint getPoint(String collectionName, String id) {
        requireReadable(collectionName);
        return delegate.getPoint(collectionName, id);
    }

    @Override
    public boolean deletePoint(String collectionName, String id) {
        requireWritable(collectionName);
        return delegate.deletePoint(collectionName, id);
    }

    @Override
    public void deletePoints(String collectionName, List<String> ids) {
        requireWritable(collectionName);
        delegate.deletePoints(collectionName, ids);
    }

    @Override
    public List<VectorPoint> scroll(String collectionName, int limit, String offsetId, Filter filter) {
        requireReadable(collectionName);
        return delegate.scroll(collectionName, limit, offsetId, filter);
    }

    @Override
    public int deleteByFilter(String collectionName, Filter filter) {
        requireWritable(collectionName);
        return delegate.deleteByFilter(collectionName, filter);
    }

    @Override
    public long getPointCount(String collectionName) {
        requireReadable(collectionName);
        return delegate.getPointCount(collectionName);
    }

    // ==================== ANN 搜索 ====================

    @Override
    public List<SearchResult> search(String collectionName, float[] queryVector, int topK, Filter filter) {
        requireReadable(collectionName);
        return delegate.search(collectionName, queryVector, topK, filter);
    }

    @Override
    public List<SearchResult> searchRange(String collectionName, float[] queryVector,
                                          float distanceThreshold, int topK, Filter filter) {
        requireReadable(collectionName);
        return delegate.searchRange(collectionName, queryVector, distanceThreshold, topK, filter);
    }

    @Override
    public List<List<SearchResult>> searchBatch(String collectionName, List<float[]> queryVectors,
                                                int topK, Filter filter) {
        requireReadable(collectionName);
        return delegate.searchBatch(collectionName, queryVectors, topK, filter);
    }

    // ==================== 索引 ====================

    @Override
    public void buildIndex(String collectionName) {
        requireWritable(collectionName);
        delegate.buildIndex(collectionName);
    }

    @Override
    public boolean isIndexed(String collectionName) {
        requireReadable(collectionName);
        return delegate.isIndexed(collectionName);
    }

    @Override
    public IndexType getIndexType(String collectionName) {
        requireReadable(collectionName);
        return delegate.getIndexType(collectionName);
    }

    // ==================== 全文检索 / 混合检索 / 量化 ====================

    @Override
    public void enableFullTextSearch(String collectionName, String payloadField) {
        requireMembership(collectionName);
        requirePermission(Namespace.Permission.ADMIN);
        delegate.enableFullTextSearch(collectionName, payloadField);
    }

    @Override
    public boolean isFullTextSearchEnabled(String collectionName) {
        requireReadable(collectionName);
        return delegate.isFullTextSearchEnabled(collectionName);
    }

    @Override
    public List<SearchResult> hybridSearch(String collectionName, float[] queryVector, String queryText,
                                           int topK, Filter filter, double vectorWeight, double textWeight) {
        requireReadable(collectionName);
        return delegate.hybridSearch(collectionName, queryVector, queryText, topK, filter,
                vectorWeight, textWeight);
    }

    @Override
    public List<SearchResult> hybridSearchWeighted(String collectionName, float[] queryVector, String queryText,
                                                   int topK, Filter filter,
                                                   double vectorWeight, double textWeight) {
        requireReadable(collectionName);
        return delegate.hybridSearchWeighted(collectionName, queryVector, queryText, topK, filter,
                vectorWeight, textWeight);
    }

    @Override
    public void setDefaultQuantization(QuantizationType type) {
        requirePermission(Namespace.Permission.ADMIN);
        delegate.setDefaultQuantization(type);
    }

    @Override
    public QuantizationType getQuantization(String collectionName) {
        requireReadable(collectionName);
        return delegate.getQuantization(collectionName);
    }

    @Override
    public List<SearchResult> searchQuantized(String collectionName, float[] queryVector,
                                              int topK, Filter filter) {
        requireReadable(collectionName);
        return delegate.searchQuantized(collectionName, queryVector, topK, filter);
    }

    // ==================== 持久化 ====================

    @Override
    public void flush(String collectionName) {
        requireWritable(collectionName);
        delegate.flush(collectionName);
    }

    /** 关掉整个底层 store 影响所有租户，须 ADMIN */
    @Override
    public void close() {
        requirePermission(Namespace.Permission.ADMIN);
        delegate.close();
    }

    @Override
    public boolean isClosed() {
        return delegate.isClosed();
    }
}
