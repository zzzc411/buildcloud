package com.buildcloud.ai.service.retrieval.bm25;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * BM25 检索结果与文档结构（W8，plan-sp-rag-optimization E4+）
 *
 * @author buildcloud
 */
public class Bm25Models {

    /**
     * 索引文档
     */
    @Data
    public static class Bm25Doc {
        /** chunk 编号（与 PG 的 bc_ai_chunk.id 对应） */
        private Long chunkId;
        private Long docId;
        private Integer chunkIndex;
        /** 正文（会被分词后建索引） */
        private String content;
        private Long tenantId;

        public static Bm25Doc of(Long chunkId, Long docId, Integer chunkIndex, String content, Long tenantId) {
            Bm25Doc d = new Bm25Doc();
            d.setChunkId(chunkId);
            d.setDocId(docId);
            d.setChunkIndex(chunkIndex);
            d.setContent(content);
            d.setTenantId(tenantId);
            return d;
        }
    }

    /**
     * 单条命中
     */
    @Data
    public static class Bm25Hit {
        private Long chunkId;
        private Long docId;
        private Integer chunkIndex;
        private String content;
        /** BM25 分数（无上界，越大越相关） */
        private Double score;
    }

    /**
     * 分词结果（调试用：看看中文分词到底切出了什么）
     */
    @Data
    public static class TokenizeResult {
        private String text;
        private List<String> tokens = new ArrayList<>();
        /** 分词器名称 */
        private String analyzer;
    }

    private Bm25Models() {
    }
}
