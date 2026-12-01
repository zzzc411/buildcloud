package com.buildcloud.ai.service.retrieval.bm25;

import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.cn.smart.SmartChineseAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * BM25 关键词检索（Lucene 内存索引 + 中文分词）
 *
 * <h3>为什么需要这个：pg_trgm 不是 BM25</h3>
 * <p>W8 实测（E4/E5）发现混合检索不如纯向量，我一度以为是"关键词通道没用"。但更可能是
 * <b>关键词通道实现得太弱</b>：</p>
 * <table>
 *   <tr><th>维度</th><th>pg_trgm</th><th>BM25</th></tr>
 *   <tr><td>匹配单元</td><td>字符三元组（"材料进"、"料进场"…）</td>
 *       <td><b>词</b>（"材料"、"进场"、"验收"）</td></tr>
 *   <tr><td>是否理解词边界</td><td>❌ 不知道词在哪结束</td><td>✅ 有分词器</td></tr>
 *   <tr><td>IDF（罕见词权重）</td><td>❌ 没有</td><td>✅ 核心机制</td></tr>
 *   <tr><td>文档长度归一化</td><td>❌ 没有</td><td>✅ 核心机制</td></tr>
 *   <tr><td>分数分布</td><td>短查询对长文天然低（0.01~0.09）</td>
 *       <td>相对可比（0~20+）</td></tr>
 * </table>
 * <p><b>所以之前的结论"混合检索无收益"是不严谨的</b>——它只证明了"pg_trgm 这个弱通道无收益"。
 * 本类用真正的 BM25 重新验证。</p>
 *
 * <h3>BM25 公式（面试会问）</h3>
 * <pre>
 *   score(D,Q) = Σ IDF(qi) · [ f(qi,D)·(k1+1) ] / [ f(qi,D) + k1·(1-b+b·|D|/avgdl) ]
 *
 *   f(qi,D) = 词 qi 在文档 D 中的词频
 *   |D|     = 文档长度；avgdl = 平均文档长度
 *   k1      = 1.2（词频饱和参数：词频再高，收益也存在上限）
 *   b       = 0.75（长度归一化强度：长文档天然匹配更多词，需要惩罚）
 *   IDF(qi) = ln(1 + (N - n(qi) + 0.5) / (n(qi) + 0.5))
 *             N = 文档总数，n(qi) = 含该词的文档数（越罕见，权重越高）
 * </pre>
 * <p>Lucene 的 {@link BM25Similarity} 已实现这些，无需手写。</p>
 *
 * <h3>为什么用内存索引（ByteBuffersDirectory）</h3>
 * <ul>
 *   <li>知识库规模小（几百~几千 chunk），内存索引完全够；</li>
 *   <li>免磁盘 IO，构建快（几千文档毫秒级）；</li>
 *   <li>不需要额外的搜索引擎组件（避免引入 Elasticsearch）。</li>
 * </ul>
 * <p>代价：进程重启要重建索引（本项目知识库小，重建 <1 秒）。
 * 若将来知识库上万 chunk，应改为持久化索引或引入 ES。</p>
 *
 * <h3>为什么按租户/文档分索引</h3>
 * <p>本类为每个 (tenantId, docId) 组合维护一个独立索引（{@link #indexCache}）。
 * 这样查询时天然隔离，不需要在查询里加过滤条件（Lucene 的 filter 会降低性能）。</p>
 *
 * @author buildcloud
 */
@Slf4j
@Component
public class Bm25SearchService {

    /** 字段名 */
    private static final String F_CHUNK_ID = "chunkId";
    private static final String F_DOC_ID = "docId";
    private static final String F_CHUNK_INDEX = "chunkIndex";
    private static final String F_CONTENT = "content";

    /** analyzer 全局单例（线程安全；每次 new 开销大） */
    private final Analyzer analyzer = new SmartChineseAnalyzer();

    /** 按 tenantId:docId 维护的索引（value = 可搜索的 reader） */
    private final Map<String, IndexHolder> indexCache = new ConcurrentHashMap<>();

    /**
     * 重建（或首次构建）某文档的索引
     *
     * @param tenantId 租户
     * @param docId    文档
     * @param docs     该文档的全部 chunk
     */
    public void rebuildIndex(Long tenantId, Long docId, List<Bm25Models.Bm25Doc> docs) throws IOException {
        String key = indexKey(tenantId, docId);
        Directory directory = new ByteBuffersDirectory();
        IndexWriterConfig config = new IndexWriterConfig(analyzer);
        // BM25 相似度（k1=1.2, b=0.75 是 Lucene 默认，也是文献常用值）
        config.setSimilarity(new BM25Similarity(1.2f, 0.75f));
        try (IndexWriter writer = new IndexWriter(directory, config)) {
            for (Bm25Models.Bm25Doc d : docs) {
                Document doc = new Document();
                doc.add(new StringField(F_CHUNK_ID, String.valueOf(d.getChunkId()), Field.Store.YES));
                doc.add(new StringField(F_DOC_ID, String.valueOf(d.getDocId()), Field.Store.YES));
                doc.add(new StoredField(F_CHUNK_INDEX, d.getChunkIndex() == null ? 0 : d.getChunkIndex()));
                // TextField = 分词 + 建索引 + 存储
                doc.add(new TextField(F_CONTENT, d.getContent() == null ? "" : d.getContent(), Field.Store.YES));
                writer.addDocument(doc);
            }
            writer.commit();
        }
        // 替换旧索引（旧 reader 关闭）
        IndexHolder old = indexCache.put(key, new IndexHolder(directory, DirectoryReader.open(directory)));
        if (old != null) {
            old.closeQuietly();
        }
        log.info("[rebuildIndex][BM25 索引已构建] tenantId={} docId={} docs={}", tenantId, docId, docs.size());
    }

    /**
     * BM25 检索
     *
     * @param tenantId 租户
     * @param docId    文档
     * @param query    查询文本
     * @param topK     返回条数
     * @return 命中列表（按 BM25 分数降序）
     */
    public List<Bm25Models.Bm25Hit> search(Long tenantId, Long docId, String query, int topK)
            throws IOException {
        IndexHolder holder = indexCache.get(indexKey(tenantId, docId));
        if (holder == null) {
            log.warn("[search][索引不存在，返回空] tenantId={} docId={}", tenantId, docId);
            return List.of();
        }
        List<String> terms = tokenize(query);
        if (terms.isEmpty()) {
            return List.of();
        }
        // 用 OR 语义（任一词命中即可参与打分）；BM25 会给罕见词更高权重
        BooleanQuery.Builder builder = new BooleanQuery.Builder();
        for (String term : terms) {
            builder.add(new TermQuery(new Term(F_CONTENT, term)), BooleanClause.Occur.SHOULD);
        }
        BooleanQuery bq = builder.build();

        IndexSearcher searcher = new IndexSearcher(holder.reader);
        searcher.setSimilarity(new BM25Similarity(1.2f, 0.75f));
        TopDocs topDocs = searcher.search(bq, topK);

        List<Bm25Models.Bm25Hit> hits = new ArrayList<>(topDocs.scoreDocs.length);
        for (ScoreDoc sd : topDocs.scoreDocs) {
            Document doc = searcher.storedFields().document(sd.doc);
            Bm25Models.Bm25Hit hit = new Bm25Models.Bm25Hit();
            hit.setChunkId(Long.parseLong(doc.get(F_CHUNK_ID)));
            hit.setDocId(Long.parseLong(doc.get(F_DOC_ID)));
            hit.setChunkIndex(Integer.parseInt(doc.get(F_CHUNK_INDEX)));
            hit.setContent(doc.get(F_CONTENT));
            hit.setScore((double) sd.score);
            hits.add(hit);
        }
        log.debug("[search][BM25] query={} terms={} hits={}", query, terms.size(), hits.size());
        return hits;
    }

    /**
     * 分词（暴露出来便于调试与对比实验：看看中英文混合的查询被切成了什么）
     *
     * @param text 文本
     * @return 词列表
     */
    public List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }
        try (TokenStream ts = analyzer.tokenStream(F_CONTENT, new StringReader(text))) {
            CharTermAttribute attr = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) {
                tokens.add(attr.toString());
            }
            ts.end();
        } catch (IOException e) {
            log.warn("[tokenize][分词失败] text={}", text, e);
        }
        return tokens;
    }

    /**
     * 分词调试信息（用于文档与实验报告）
     */
    public Bm25Models.TokenizeResult explainTokenize(String text) {
        Bm25Models.TokenizeResult r = new Bm25Models.TokenizeResult();
        r.setText(text);
        r.setTokens(tokenize(text));
        r.setAnalyzer(analyzer.getClass().getSimpleName());
        return r;
    }

    /** 删除某文档的索引（删文档时调用） */
    public void removeIndex(Long tenantId, Long docId) {
        IndexHolder old = indexCache.remove(indexKey(tenantId, docId));
        if (old != null) {
            old.closeQuietly();
        }
    }

    /** 当前已建索引数（健康检查/调试用） */
    public int indexCount() {
        return indexCache.size();
    }

    private String indexKey(Long tenantId, Long docId) {
        return (tenantId == null ? 0 : tenantId) + ":" + (docId == null ? 0 : docId);
    }

    /**
     * 索引持有者（Directory + Reader 需要成对关闭）
     */
    private static final class IndexHolder {
        private final Directory directory;
        private final DirectoryReader reader;

        IndexHolder(Directory directory, DirectoryReader reader) {
            this.directory = directory;
            this.reader = reader;
        }

        void closeQuietly() {
            try {
                reader.close();
            } catch (IOException ignored) {
                // 关闭失败不影响新索引使用
            }
            try {
                directory.close();
            } catch (IOException ignored) {
                // 同上
            }
        }
    }
}
