package com.buildcloud.ai.service.doc.chunk;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 文本分块器（滑动窗口 + 重叠）
 *
 * <h3>为什么分块策略是 RAG 里最影响效果的一环</h3>
 * <p>分块决定了「检索的基本单位」。块太大：一个块里混着多个主题，向量被平均掉，
 * 检索精度下降，而且喂给 LLM 的上下文被无关内容挤占；块太小：语义不完整，
 * 「这个要求」里的「这个」指代不明，检索到了也答不对。所以 chunk size / overlap
 * 必须作为**可配置的实验变量**（Phase 5 要对比）。</p>
 *
 * <h3>本实现的分块算法</h3>
 * <ol>
 *   <li><b>优先按结构切</b>：先按段落（双换行）切，段内再按句子（。！？；\n）切，
 *       避免把一句话从中间劈开——这是中文场景最影响答案质量的地方；</li>
 *   <li><b>再按窗口合并</b>：把相邻句子累积到接近 size 时输出一块；</li>
 *   <li><b>重叠</b>：下一块回退 overlap 个字符，保证跨块的语义连续（尤其跨块指代）；</li>
 *   <li><b>过短丢弃</b>：小于 minLength 的尾块丢弃（通常是页眉页脚、目录残留），
 *       避免噪声块污染检索。</li>
 * </ol>
 *
 * <h3>为什么「字符数」近似「token 数」</h3>
 * <p>精确 token 化需要与目标模型相同的 tokenizer（qwen 用的是自己的 BPE），
 * 本地实现一套不现实也不必要。中文场景下 1 汉字 ≈ 1~1.5 token，
 * 所以 size=512 字符 ≈ 512~768 token，远小于模型单行上限（128k），安全。
 * 真实的 token 消耗由 API 响应的 usage 字段回填（见 chat/embedding 调用），
 * 用于成本核算——**估算值只用于分块决策，不用于计费**。</p>
 *
 * @author buildcloud
 */
public class TextChunker {

    private final int size;
    private final int overlap;
    private final int minLength;

    /**
     * @param size      目标块大小（字符数）
     * @param overlap   相邻块的重叠字符数（必须小于 size）
     * @param minLength 最小块长度，丢弃更短的块
     */
    public TextChunker(int size, int overlap, int minLength) {
        if (size <= 0) {
            throw new IllegalArgumentException("chunk size 必须大于 0，实际 " + size);
        }
        if (overlap < 0 || overlap >= size) {
            throw new IllegalArgumentException("chunk overlap 必须在 [0, size) 内，实际 overlap="
                    + overlap + " size=" + size);
        }
        if (minLength < 0) {
            throw new IllegalArgumentException("chunk minLength 不能为负");
        }
        this.size = size;
        this.overlap = overlap;
        this.minLength = minLength;
    }

    /**
     * 切分文本
     *
     * @param text 原文
     * @return 分块列表（保持原文顺序；空文本返回空列表）
     */
    public List<Chunk> split(String text) {
        List<Chunk> result = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return result;
        }
        String normalized = normalize(text);
        List<String> sentences = splitIntoSentences(normalized);

        StringBuilder buffer = new StringBuilder();
        int bufferStart = 0;
        int cursor = 0;
        for (String sentence : sentences) {
            // 单句超长（比如没有标点的长表格）：硬切成 size 以内的片段
            if (sentence.length() > size) {
                // 先输出已积累的内容
                if (buffer.length() >= minLength) {
                    result.add(new Chunk(result.size(), buffer.toString().trim(), bufferStart));
                }
                buffer.setLength(0);
                for (int i = 0; i < sentence.length(); i += size) {
                    String piece = sentence.substring(i, Math.min(i + size, sentence.length()));
                    if (piece.length() >= minLength) {
                        result.add(new Chunk(result.size(), piece.trim(), cursor + i));
                    }
                }
                cursor += sentence.length();
                bufferStart = cursor;
                continue;
            }

            // 加上这句会超长 → 先输出当前块，然后用 overlap 回退重新开始
            if (buffer.length() > 0 && buffer.length() + sentence.length() > size) {
                String chunkText = buffer.toString();
                if (chunkText.trim().length() >= minLength) {
                    result.add(new Chunk(result.size(), chunkText.trim(), bufferStart));
                }
                // 重叠：保留 chunkText 末尾 overlap 个字符，接到下一块开头
                String tail = chunkText.length() > overlap
                        ? chunkText.substring(chunkText.length() - overlap)
                        : chunkText;
                buffer.setLength(0);
                buffer.append(tail);
                bufferStart = cursor - tail.length();
            }

            buffer.append(sentence);
            cursor += sentence.length();
        }

        // 收尾
        if (buffer.toString().trim().length() >= minLength) {
            result.add(new Chunk(result.size(), buffer.toString().trim(), bufferStart));
        }
        return result;
    }

    /**
     * 规范化：统一换行、压缩多余空白（保留段落结构）
     */
    private String normalize(String text) {
        return text.replace("\r\n", "\n")
                .replace('\r', '\n')
                // 连续 3 个以上换行压成 2 个（保留段落分隔，去掉大段空白）
                .replaceAll("\n{3,}", "\n\n")
                // 全角空格转半角，避免长度计算偏差
                .replace('\u3000', ' ')
                .trim();
    }

    /**
     * 按句子切分（中文标点 + 换行）
     *
     * <p>不引入 NLP 分词库：中文分句用标点即可，过度切分反而破坏结构。</p>
     */
    private List<String> splitIntoSentences(String text) {
        List<String> sentences = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean isBoundary = c == '。' || c == '！' || c == '？' || c == '；'
                    || c == '\n' || c == '.' || c == '!' || c == '?' || c == ';';
            if (isBoundary) {
                sentences.add(text.substring(start, i + 1));
                start = i + 1;
            }
        }
        if (start < text.length()) {
            sentences.add(text.substring(start));
        }
        return sentences;
    }

    public int getSize() {
        return size;
    }

    public int getOverlap() {
        return overlap;
    }

    /**
     * 分块结果
     */
    @Data
    public static class Chunk {
        /** 块序号（0 起） */
        private final int index;
        /** 块正文 */
        private final String content;
        /** 在原文本中的起始偏移（调试与「跳回原文」用） */
        private final int offset;

        public Chunk(int index, String content, int offset) {
            this.index = index;
            this.content = content;
            this.offset = offset;
        }
    }
}
