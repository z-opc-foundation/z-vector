package com.zifang.z.vector.core;

import com.zifang.z.vector.api.DistanceMetric;
import com.zifang.z.vector.api.Filter;
import com.zifang.z.vector.api.IndexType;
import com.zifang.z.vector.api.QuantizationType;
import com.zifang.z.vector.api.SearchResult;
import com.zifang.z.vector.api.VectorCollection;
import com.zifang.z.vector.api.VectorException;
import com.zifang.z.vector.api.VectorPoint;
import com.zifang.z.vector.api.VectorStore;
import com.zifang.z.vector.core.collection.Collection;
import com.zifang.z.vector.core.distance.Distance;
import com.zifang.z.vector.core.distance.DistanceFactory;
import com.zifang.z.vector.core.fts.FTSIndex;
import com.zifang.z.vector.core.fts.FTSResult;
import com.zifang.z.vector.core.quantizer.Int8Quantizer;
import com.zifang.z.vector.core.quantizer.ProductQuantizer;
import com.zifang.z.vector.core.quantizer.Quantizer;
import com.zifang.z.vector.core.quantizer.QuantizerFactory;
import com.zifang.z.vector.core.search.HybridSearch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 内存版 VectorStore 实现 — 纯内存 + ANN 索引，无持久化。
 * <p>
 * 这是 z-vector 的核心实现之一，对标 zvec 的 in-process Python SDK。
 * <p>
 * <b>适用场景</b>：嵌入式 / 单元测试 / 小规模数据集（&lt; 100 万向量）
 * <br><b>不适用</b>：超大规模、需要持久化的场景（用 PersistentVectorStore）
 *
 * <h2>特性</h2>
 * <ul>
 *   <li>支持 Flat / HNSW / IVF 三种索引</li>
 *   <li>支持 L2 / IP / Cosine / Hamming 四种距离</li>
 *   <li>支持复杂 Filter 表达式（AND/OR/NOT）</li>
 *   <li>线程安全（每个 Collection 内部用 RWLock）</li>
 *   <li>支持批量搜索 + 范围搜索</li>
 * </ul>
 *
 * <h2>使用示例</h2>
 * <pre>{@code
 * try (VectorStore store = new InMemoryVectorStore()) {
 *     store.createCollection("docs", 768, DistanceMetric.COSINE, IndexType.HNSW, null);
 *     store.upsertBatch("docs", docs);
 *     store.buildIndex("docs");
 *     List<SearchResult> hits = store.search("docs", query, 10, Filter.eq("lang", "zh"));
 * }
 * }</pre>
 */
public class InMemoryVectorStore implements VectorStore {

    private static final Logger LOG = LoggerFactory.getLogger(InMemoryVectorStore.class);

    private final ConcurrentHashMap<String, Collection> collections = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** 3 参 createCollection 未显式指定索引时采用；null = 不覆盖，走 FLAT */
    private volatile IndexType defaultIndexType;
    private volatile Map<String, Object> defaultIndexParams = Collections.emptyMap();
    /** 3 参 createCollection 未显式指定时采用的默认量化；null = 不量化 */
    private volatile QuantizationType defaultQuantization;
    /** 全文检索：集合名 → 倒排索引 / 入索引的 payload 字段 */
    private final ConcurrentHashMap<String, FTSIndex> ftsIndexes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> ftsFields = new ConcurrentHashMap<>();
    /** 量化：集合名 → 量化类型 / 对应的 quantizer（6 参 createCollection 不吃默认量化） */
    private final ConcurrentHashMap<String, QuantizationType> quantTypes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Quantizer> quantizers = new ConcurrentHashMap<>();

    public InMemoryVectorStore() {
        LOG.info("InMemoryVectorStore created");
    }

    // ==================== Collection 管理 ====================

    @Override
    public void createCollection(String name, int dimension, DistanceMetric metric) {
        IndexType preset = defaultIndexType;
        if (preset == null) {
            createCollection(name, dimension, metric, IndexType.FLAT, null, null);
        } else {
            createCollection(name, dimension, metric, preset, defaultIndexParams, null);
        }
        QuantizationType quant = defaultQuantization;
        if (quant != null && quant != QuantizationType.NONE) {
            quantTypes.put(name, quant);
            quantizers.put(name, QuantizerFactory.create(quant, dimension));
        }
    }

    @Override
    public void setDefaultIndex(IndexType indexType, Map<String, Object> indexParams) {
        defaultIndexType = indexType;
        defaultIndexParams = indexParams == null ? Collections.<String, Object>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(indexParams));
    }

    @Override
    @Deprecated
    public void createCollection(String name, int dimension, DistanceMetric metric,
                                  IndexType indexType, Map<String, Object> indexParams) {
        createCollection(name, dimension, metric, indexType, indexParams, null);
    }

    @Override
    public void createCollection(String name, int dimension, DistanceMetric metric,
                                  IndexType indexType, Map<String, Object> indexParams,
                                  String description) {
        ensureNotClosed();
        if (collections.containsKey(name)) {
            throw new VectorException("Collection already exists: " + name);
        }
        if (dimension <= 0) {
            throw new VectorException("Dimension must be > 0, got " + dimension);
        }
        VectorCollection schema = new VectorCollection(name, dimension, metric,
                indexType, indexParams, description);
        Collection coll = new Collection(schema);
        collections.put(name, coll);
        LOG.info("Created collection: {} (dim={}, metric={}, index={})",
                name, dimension, metric, indexType);
    }

    @Override
    public VectorCollection getCollection(String name) {
        Collection coll = collections.get(name);
        return coll == null ? null : coll.getSchema();
    }

    @Override
    public boolean deleteCollection(String name) {
        Collection removed = collections.remove(name);
        if (removed != null) {
            ftsIndexes.remove(name);
            ftsFields.remove(name);
            quantTypes.remove(name);
            quantizers.remove(name);
            LOG.info("Deleted collection: {}", name);
            return true;
        }
        return false;
    }

    @Override
    public List<String> listCollections() {
        return new ArrayList<>(collections.keySet());
    }

    @Override
    public boolean hasCollection(String name) {
        return collections.containsKey(name);
    }

    // ==================== 向量 CRUD ====================

    @Override
    public void upsert(String collectionName, VectorPoint point) {
        Collection coll = requireCollection(collectionName);
        coll.upsert(point);
        syncFts(collectionName, point);
    }

    @Override
    public void upsertBatch(String collectionName, List<VectorPoint> points) {
        Collection coll = requireCollection(collectionName);
        coll.upsertBatch(points);
        for (VectorPoint point : points) {
            syncFts(collectionName, point);
        }
    }

    @Override
    public VectorPoint getPoint(String collectionName, String id) {
        return requireCollection(collectionName).getPoint(id);
    }

    @Override
    public boolean deletePoint(String collectionName, String id) {
        boolean removed = requireCollection(collectionName).delete(id);
        if (removed) {
            FTSIndex index = ftsIndexes.get(collectionName);
            if (index != null) {
                index.removeDocument(id);
            }
        }
        return removed;
    }

    @Override
    public void deletePoints(String collectionName, List<String> ids) {
        requireCollection(collectionName).deleteBatch(ids);
        FTSIndex index = ftsIndexes.get(collectionName);
        if (index != null) {
            for (String id : ids) {
                index.removeDocument(id);
            }
        }
    }

    @Override
    public long getPointCount(String collectionName) {
        Collection coll = collections.get(collectionName);
        return coll == null ? 0 : coll.count();
    }

    // ==================== ANN 搜索 ====================

    @Override
    public List<SearchResult> search(String collectionName, float[] queryVector,
                                     int topK, Filter filter) {
        return requireCollection(collectionName).search(queryVector, topK, filter);
    }

    @Override
    public List<SearchResult> searchRange(String collectionName, float[] queryVector,
                                          float distanceThreshold, int topK, Filter filter) {
        return requireCollection(collectionName).searchRange(queryVector, distanceThreshold, topK, filter);
    }

    @Override
    public List<List<SearchResult>> searchBatch(String collectionName, List<float[]> queryVectors,
                                                int topK, Filter filter) {
        return requireCollection(collectionName).searchBatch(queryVectors, topK, filter);
    }

    // ==================== 索引 ====================

    @Override
    public void buildIndex(String collectionName) {
        requireCollection(collectionName).buildIndex();
    }

    @Override
    public boolean isIndexed(String collectionName) {
        Collection coll = collections.get(collectionName);
        return coll != null && coll.isIndexed();
    }

    @Override
    public IndexType getIndexType(String collectionName) {
        Collection coll = collections.get(collectionName);
        return coll == null ? null : coll.getIndexType();
    }

    // ==================== 全文检索 / 混合检索 / 量化 ====================

    @Override
    public void enableFullTextSearch(String collectionName, String payloadField) {
        Collection coll = requireCollection(collectionName);
        if (payloadField == null || payloadField.trim().isEmpty()) {
            throw new VectorException("payloadField must not be empty");
        }
        FTSIndex index = new FTSIndex();
        for (VectorPoint point : allPoints(coll)) {
            indexDocument(index, point, payloadField);
        }
        ftsIndexes.put(collectionName, index);
        ftsFields.put(collectionName, payloadField);
        LOG.info("Full-text search enabled for collection {} on payload field {} ({} points indexed)",
                collectionName, payloadField, coll.count());
    }

    @Override
    public boolean isFullTextSearchEnabled(String collectionName) {
        return ftsIndexes.containsKey(collectionName);
    }

    @Override
    public List<SearchResult> hybridSearch(String collectionName, float[] queryVector, String queryText,
                                           int topK, Filter filter, double vectorWeight, double textWeight) {
        return hybridSearchWith(collectionName, queryVector, queryText, topK, filter,
                vectorWeight, textWeight, false);
    }

    @Override
    public List<SearchResult> hybridSearchWeighted(String collectionName, float[] queryVector, String queryText,
                                                   int topK, Filter filter,
                                                   double vectorWeight, double textWeight) {
        return hybridSearchWith(collectionName, queryVector, queryText, topK, filter,
                vectorWeight, textWeight, true);
    }

    @Override
    public void setDefaultQuantization(QuantizationType type) {
        defaultQuantization = type;
    }

    @Override
    public QuantizationType getQuantization(String collectionName) {
        if (!collections.containsKey(collectionName)) {
            return null;
        }
        QuantizationType type = quantTypes.get(collectionName);
        return type == null ? QuantizationType.NONE : type;
    }

    @Override
    public List<SearchResult> searchQuantized(String collectionName, float[] queryVector,
                                              int topK, Filter filter) {
        Collection coll = requireCollection(collectionName);
        Quantizer quantizer = quantizers.get(collectionName);
        if (quantizer == null) {
            throw new VectorException("Quantization is not enabled for collection: " + collectionName
                    + " (set via setDefaultQuantization before the 3-arg createCollection)");
        }
        int dimension = coll.getSchema().getDimension();
        if (queryVector == null || queryVector.length != dimension) {
            throw new VectorException("Query vector dimension mismatch: expected " + dimension
                    + ", got " + (queryVector == null ? "null" : queryVector.length));
        }
        List<VectorPoint> points = allPoints(coll);
        ensureTrained(quantizer, points);
        Distance distance = DistanceFactory.create(coll.getSchema().getMetric());
        List<SearchResult> all = new ArrayList<>(points.size());
        for (VectorPoint point : points) {
            Map<String, Object> payload = point.getPayload();
            if (filter != null && !filter.evaluate(payload)) {
                continue;
            }
            float[] reconstructed = quantizer.decode(quantizer.encode(point.vectorRef()));
            all.add(new SearchResult(point.getId(), distance.compute(queryVector, reconstructed), payload));
        }
        Collections.sort(all, (a, b) -> Float.compare(a.getScore(), b.getScore()));
        return all.size() <= topK ? all : new ArrayList<>(all.subList(0, topK));
    }

    // ==================== 持久化 ====================

    @Override
    public void flush(String collectionName) {
        Collection coll = requireCollection(collectionName);
        // 内存版 flush 主要是触发索引重建
        if (coll.isIndexDirty()) {
            coll.buildIndex();
        }
        coll.markFlushed();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            LOG.info("InMemoryVectorStore closing ({} collections)", collections.size());
            collections.clear();
        }
    }

    @Override
    public boolean isClosed() {
        return closed.get();
    }

    // ==================== 内部方法 ====================

    private Collection requireCollection(String name) {
        ensureNotClosed();
        Collection coll = collections.get(name);
        if (coll == null) {
            throw new VectorException("Collection not found: " + name);
        }
        return coll;
    }

    private void ensureNotClosed() {
        if (closed.get()) {
            throw new VectorException("VectorStore is closed");
        }
    }

    private void syncFts(String collectionName, VectorPoint point) {
        FTSIndex index = ftsIndexes.get(collectionName);
        if (index == null) {
            return;
        }
        indexDocument(index, point, ftsFields.get(collectionName));
    }

    private void indexDocument(FTSIndex index, VectorPoint point, String field) {
        Map<String, Object> payload = point.getPayload();
        if (payload == null) {
            return;
        }
        Object value = payload.get(field);
        if (value == null) {
            index.removeDocument(point.getId());
        } else {
            index.addDocument(point.getId(), String.valueOf(value));
        }
    }

    private List<SearchResult> hybridSearchWith(String collectionName, float[] queryVector, String queryText,
                                                int topK, Filter filter, double vectorWeight, double textWeight,
                                                boolean weighted) {
        Collection coll = requireCollection(collectionName);
        FTSIndex fts = ftsIndexes.get(collectionName);
        if (fts == null) {
            throw new VectorException("Full-text search is not enabled for collection: " + collectionName
                    + " (call enableFullTextSearch first)");
        }
        if (queryText == null || queryText.trim().isEmpty()) {
            throw new VectorException("queryText must not be empty");
        }
        if (vectorWeight <= 0 && textWeight <= 0) {
            throw new VectorException("vectorWeight and textWeight must not both be <= 0");
        }
        int fetch = Math.max(topK * 3, topK);
        List<HybridSearch.SearchChannel> channels = new ArrayList<>(2);
        if (vectorWeight > 0) {
            channels.add(new HybridSearch.SearchChannel(
                    coll.search(queryVector, fetch, filter), vectorWeight));
        }
        if (textWeight > 0) {
            channels.add(new HybridSearch.SearchChannel(
                    textChannel(coll, fts, queryText, fetch, filter), textWeight));
        }
        return weighted
                ? HybridSearch.weightedFuse(channels, topK)
                : HybridSearch.rrfFuse(channels, topK);
    }

    /** BM25 命中转 SearchResult：按 id 回表、套同一 filter，分数沿用 BM25（融合只看名次） */
    private List<SearchResult> textChannel(Collection coll, FTSIndex fts, String queryText,
                                           int fetch, Filter filter) {
        List<SearchResult> out = new ArrayList<>();
        for (FTSResult hit : fts.search(queryText, fetch)) {
            VectorPoint point = coll.getPoint(hit.getDocId());
            if (point == null) {
                continue;
            }
            if (filter != null && !filter.evaluate(point.getPayload())) {
                continue;
            }
            out.add(new SearchResult(point.getId(), (float) hit.getScore(), point.getPayload()));
        }
        return out;
    }

    /** 游标遍历拿全量点（FTS 回填 / 量化扫描用；内存版点量 ≤ 百万级，分页大小 1000） */
    private List<VectorPoint> allPoints(Collection coll) {
        List<VectorPoint> out = new ArrayList<>();
        String offsetId = null;
        while (true) {
            List<VectorPoint> page = coll.scroll(1000, offsetId, null);
            if (page.isEmpty()) {
                break;
            }
            out.addAll(page);
            offsetId = page.get(page.size() - 1).getId();
            if (page.size() < 1000) {
                break;
            }
        }
        return out;
    }

    /** Int8 / PQ 首次检索时从存量点惰性训练；FP16 等其余类型无需训练（isTrained 只在实现上） */
    private void ensureTrained(Quantizer quantizer, List<VectorPoint> points) {
        if (quantizer instanceof Int8Quantizer) {
            Int8Quantizer q = (Int8Quantizer) quantizer;
            if (!q.isTrained()) {
                q.train(vectorsOf(points));
                LOG.info("Quantizer INT8 trained on {} points", points.size());
            }
        } else if (quantizer instanceof ProductQuantizer) {
            ProductQuantizer q = (ProductQuantizer) quantizer;
            if (!q.isTrained()) {
                q.train(vectorsOf(points), 10);
                LOG.info("Quantizer PQ trained on {} points", points.size());
            }
        }
    }

    private static List<float[]> vectorsOf(List<VectorPoint> points) {
        List<float[]> vectors = new ArrayList<>(points.size());
        for (VectorPoint point : points) {
            vectors.add(point.vectorRef());
        }
        return vectors;
    }
}