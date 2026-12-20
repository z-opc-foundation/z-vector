package com.zifang.z.vector.api;

import java.util.List;
import java.util.Map;

/**
 * 向量存储接口 — 向量数据库的核心抽象。
 * <p>
 * 本接口对标 Milvus SDK、Qdrant REST API、zvec Python SDK 的核心功能:
 * <ul>
 *   <li>Collection 生命周期管理（create/get/delete/list/has）</li>
 *   <li>向量点 CRUD（upsert/get/delete/count）</li>
 *   <li>ANN 搜索（topK + 范围搜索 + payload 过滤）</li>
 *   <li>索引管理（构建/切换/查询）</li>
 *   <li>混合检索（向量 + BM25 全文，RRF / 加权融合）与量化扫描（可选接入）</li>
 *   <li>持久化（flush/snapshot）</li>
 * </ul>
 * <p>
 * 默认实现见 {@code z-vector-core} 模块；具体存储后端见 {@code z-vector-storage}。
 *
 * <h2>使用示例</h2>
 * <pre>{@code
 * VectorStore store = VectorStoreFactory.inMemory();
 * store.createCollection("docs", 768, DistanceMetric.COSINE);
 * Map<String, Object> meta = new HashMap<String, Object>();   // 本库 target 是 Java 8
 * meta.put("lang", "zh");
 * store.upsert("docs", new VectorPoint("doc-1", new float[768], meta));
 * List<SearchResult> hits = store.search("docs", query, 10, Filter.eq("lang", "zh"));
 * }</pre>
 */
public interface VectorStore extends AutoCloseable {

    // ==================== Collection 管理 ====================

    /**
     * 创建集合（使用默认索引类型 Flat，适合小数据集精确查询）
     */
    void createCollection(String name, int dimension, DistanceMetric metric);

    /**
     * 创建集合（指定索引类型与参数）。
     *
     * @deprecated 改用 {@link #createCollection(String, int, DistanceMetric, IndexType, Map, String)}
     *             并把 description 显式传 null；本方法仅为兼容老调用方保留。
     */
    @Deprecated
    default void createCollection(String name, int dimension, DistanceMetric metric,
                                   IndexType indexType, Map<String, Object> indexParams) {
        createCollection(name, dimension, metric, indexType, indexParams, null);
    }

    /**
     * 创建集合（指定索引类型与参数 + 描述）
     *
     * @param name         集合名（同一 store 内唯一）
     * @param dimension    向量维度（> 0）
     * @param metric       距离度量
     * @param indexType    索引类型（HNSW/IVF/FLAT）
     * @param indexParams  索引参数（null 则使用默认值）
     * @param description  集合描述（可为 null）
     */
    void createCollection(String name, int dimension, DistanceMetric metric,
                          IndexType indexType, Map<String, Object> indexParams,
                          String description);

    /**
     * 设定 {@link #createCollection(String, int, DistanceMetric)} 那一支在未显式指定索引时
     * 采用的默认索引。传 {@code null} 表示不覆盖，沿用 store 内置的 {@link IndexType#FLAT}。
     * <p>
     * 只影响 3 参那一支：显式给了 {@code indexType} 的调用一律照本宣科。调用面实测（不是推测）：
     * starter 里的 {@code QdrantRestServer} 与 gRPC 侧建集合走<b>显式</b>那一支，不受本方法影响；
     * 而独立 server {@code VectorServerApplication} 的 {@code POST /collections} 走的是<b>3 参</b>那一支，
     * 因此它会吃默认索引 —— 目前 server 自己从不调本方法，默认始终是 null（即 FLAT）。
     * <p>
     * 存在意义：装配层此前把 {@code zvector.default-index} 收下后无人读取（探针实测无论配什么，
     * 建出来的集合都是 FLAT），等于对外广告了一个不生效的开关。
     */
    void setDefaultIndex(IndexType indexType, Map<String, Object> indexParams);

    /** 获取集合信息（不存在返回 null） */
    VectorCollection getCollection(String name);

    /** 删除集合（包括所有向量、索引、payload） */
    boolean deleteCollection(String name);

    /** 列出所有集合名 */
    List<String> listCollections();

    /** 集合是否存在 */
    boolean hasCollection(String name);

    // ==================== 向量 CRUD ====================

    /**
     * 插入/更新单个向量点（id 已存在则覆盖）
     */
    void upsert(String collectionName, VectorPoint point);

    /** 批量插入/更新（事务性：要么全成功要么全失败） */
    void upsertBatch(String collectionName, List<VectorPoint> points);

    /** 按 ID 获取向量点（含 payload），不存在返回 null */
    VectorPoint getPoint(String collectionName, String id);

    /** 按 ID 删除 */
    boolean deletePoint(String collectionName, String id);

    /** 批量删除 */
    void deletePoints(String collectionName, List<String> ids);

    /**
     * 按 id 游标遍历一页点（Qdrant {@code /points/scroll} 的语义）。
     *
     * <p>实现方须保证遍历顺序稳定 —— {@code offsetId} 取上一页最后一个点 id，
     * 顺序若不稳定，客户端翻页会漏点或重复。{@code filter} 为 null 表示不过滤。
     *
     * <p>默认不支持：纯内存实现没有稳定的持久化遍历序，接入方需显式覆写。
     */
    default List<VectorPoint> scroll(String collectionName, int limit, String offsetId,
                                     Filter filter) {
        throw new UnsupportedOperationException("scroll is not supported by " + getClass().getSimpleName());
    }

    /**
     * 按过滤条件删除并返回实际删除数（Qdrant {@code /points/delete} 的语义）。
     * {@code filter} 为 null 表示清空整个集合。
     */
    default int deleteByFilter(String collectionName, Filter filter) {
        throw new UnsupportedOperationException("deleteByFilter is not supported by " + getClass().getSimpleName());
    }

    /** 获取集合内的点数量 */
    long getPointCount(String collectionName);

    // ==================== ANN 搜索 ====================

    /**
     * 最近邻搜索 — 返回最相似的 topK 个向量
     *
     * @param collectionName 集合名
     * @param queryVector    查询向量（维度须与集合一致）
     * @param topK           返回数量
     * @param filter         可选 payload 过滤条件（null 表示不过滤）
     * @return 按相似度排序的结果列表
     */
    List<SearchResult> search(String collectionName, float[] queryVector, int topK, Filter filter);

    /**
     * 范围搜索 — 返回距离阈值内的所有向量
     *
     * @param distanceThreshold 最大距离阈值（L2 / COSINE）
     * @param topK              最大返回数量
     */
    List<SearchResult> searchRange(String collectionName, float[] queryVector,
                                   float distanceThreshold, int topK, Filter filter);

    /**
     * 批量搜索 — 一次查询多个向量
     *
     * @param queryVectors 查询向量数组（每个维度须一致）
     * @param topK         每个返回数量
     */
    List<List<SearchResult>> searchBatch(String collectionName, List<float[]> queryVectors,
                                         int topK, Filter filter);

    // ==================== 索引 ====================

    /** 构建索引（HNSW / IVF 由实现决定何时构建；FLAT 无需构建） */
    void buildIndex(String collectionName);

    /** 索引是否已构建 */
    boolean isIndexed(String collectionName);

    /** 获取当前索引类型 */
    IndexType getIndexType(String collectionName);

    // ==================== 全文检索 / 混合检索 / 量化 ====================

    /**
     * 为集合开启全文检索（BM25）：把每个点 payload 中 {@code payloadField} 字段的文本
     * 建成倒排索引。开启时存量点立即回填；之后的 upsert / delete 由实现负责同步索引。
     * <p>
     * 集合必须已存在；重复开启 = 重建索引。字段值为 null 的点不入索引
     * （若该点此前已入索引则摘除）。
     */
    default void enableFullTextSearch(String collectionName, String payloadField) {
        throw new UnsupportedOperationException(
                "enableFullTextSearch is not supported by " + getClass().getSimpleName());
    }

    /**
     * 集合的全文检索是否已开启（实现不支持全文检索时恒为 false）
     */
    default boolean isFullTextSearchEnabled(String collectionName) {
        return false;
    }

    /**
     * 混合检索 — 向量通道 + 全文（BM25）通道按 RRF（Reciprocal Rank Fusion）融合。
     * <p>
     * 融合只看各通道内的<b>名次</b>，不看绝对分数；两个权重决定通道之间的相对重要性
     * （权重 ≤ 0 的通道不参与）。融合分数注入返回 payload 的 {@code _rrf_score}，
     * 原始分数取两通道中较小者。
     *
     * @param queryVector  向量通道查询向量（维度须与集合一致）
     * @param queryText    全文通道查询文本（非空）
     * @param topK         融合后返回数量
     * @param filter       可选 payload 过滤（<b>两个通道</b>都会套用）
     */
    default List<SearchResult> hybridSearch(String collectionName, float[] queryVector, String queryText,
                                            int topK, Filter filter,
                                            double vectorWeight, double textWeight) {
        throw new UnsupportedOperationException(
                "hybridSearch is not supported by " + getClass().getSimpleName());
    }

    /**
     * 混合检索 — 加权融合（Convex Combination）版本，参数语义同
     * {@link #hybridSearch}；融合分数注入 payload 的 {@code _weighted_score}。
     */
    default List<SearchResult> hybridSearchWeighted(String collectionName, float[] queryVector, String queryText,
                                                    int topK, Filter filter,
                                                    double vectorWeight, double textWeight) {
        throw new UnsupportedOperationException(
                "hybridSearchWeighted is not supported by " + getClass().getSimpleName());
    }

    /**
     * 设定 {@link #createCollection(String, int, DistanceMetric)} 那一支在未显式指定时
     * 采用的默认量化方式；{@code null} = 不量化。只影响 3 参那一支，语义与
     * {@link #setDefaultIndex} 对齐。
     */
    default void setDefaultQuantization(QuantizationType type) {
        throw new UnsupportedOperationException(
                "setDefaultQuantization is not supported by " + getClass().getSimpleName());
    }

    /**
     * 集合当前的量化方式。集合不存在返回 {@code null}；存在但未配置量化返回
     * {@link QuantizationType#NONE}（实现不支持量化时也返回 {@code null}）。
     */
    default QuantizationType getQuantization(String collectionName) {
        return null;
    }

    /**
     * 量化扫描 — 查询向量保持 FP32，对每个存储向量做「量化 → 反量化」得到重构向量后
     * 按集合的度量算精确距离、排序、截 topK。这是量化检索的保守形态（存储省、精度小损、
     * 无 ANN 索引加速）；filter 作用在原始 payload 上。
     */
    default List<SearchResult> searchQuantized(String collectionName, float[] queryVector,
                                               int topK, Filter filter) {
        throw new UnsupportedOperationException(
                "searchQuantized is not supported by " + getClass().getSimpleName());
    }

    // ==================== 持久化 ====================

    /** 刷盘（将 WAL 中未持久化的数据写入磁盘） */
    void flush(String collectionName);

    /**
     * 关闭 store（释放所有资源，包括 WAL、mmap、线程池）。
     * <p>
     * 本接口因此 {@code extends AutoCloseable}：两个实现（内存 / 持久化）早就各自有
     * {@code public void close()} 且不抛受检异常，而接口自己不声明 close 之外的一切 ——
     * 结果 {@code store instanceof AutoCloseable} 对<b>两个实现都是 false</b>，
     * 独立 server 的 shutdown hook 就是那样写的（注释说"不关就丢 WAL 尾部"，实际一次都没关过）。
     * 另外 {@code PersistentVectorStore} 的 javadoc 用法示例写的就是
     * {@code try (VectorStore store = new PersistentVectorStore(dir))} —— 那句话在改前根本编不过。
     */
    @Override
    void close();

    /** store 是否已关闭 */
    boolean isClosed();
}