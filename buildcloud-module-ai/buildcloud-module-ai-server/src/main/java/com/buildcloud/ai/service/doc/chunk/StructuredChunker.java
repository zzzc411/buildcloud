package com.buildcloud.ai.service.doc.chunk;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结构化分块器：标题感知 + 递归切分 + 父子块（W8，plan-sp-rag-optimization P2）
 *
 * <h3>为什么现有 {@link TextChunker} 不够</h3>
 * <table>
 *   <tr><th>问题</th><th>后果</th></tr>
 *   <tr><td>不识别标题</td><td>「第二章 混凝土施工规范」可能被塞进上一段末尾（如果它在某个块的尾部），
 *       导致该块的话题归属错乱</td></tr>
 *   <tr><td>固定 300 字</td><td>规章条款长短差异大（有的 20 字、有的 2000 字），固定值必然切出
 *       "半个条款"</td></tr>
 *   <tr><td>无上下文</td><td>命中「养护时间不少于 7 天」这块，模型不知道是**哪个构件**的养护要求</td></tr>
 * </table>
 *
 * <h3>本类的三段式设计</h3>
 * <pre>
 *   ① 按标题切段（章 / 节 / 条）
 *        → 每段携带 sectionPath（如 "第三章 混凝土施工规范 > 第 3.2 条 混凝土养护"）
 *   ② 段内递归切分（段落 → 句子 → 字符）
 *        → 目标：不切穿一个句子
 *   ③ 生成父子关系
 *        → parent（小节级，≤maxParentSize）→ child（≤maxChildSize）
 *        → child 的 content **前缀注入 sectionPath**，让向量也"知道"自己在哪一章
 * </pre>
 *
 * <h3>为什么 child 不需要 overlap</h3>
 * <p>传统滑窗需要 overlap 是因为「这块结尾 = 下块开头」，模型看不到完整句。
 * 父子块下命中 child 返回**整个 parent**，上下文自然覆盖——**overlap 的职责被父块接管了**。
 * 这是父子块相对滑窗的核心优势之一。</p>
 *
 * <h3>标题识别的现实难度（必须承认）</h3>
 * <p>中文文档的标题格式极度不统一。本实现支持常见几类，**识别不到时降级为"整篇一个大节"**
 * （不丢内容，只是没有章节路径）：</p>
 * <ul>
 *   <li>Markdown：{@code # ...} ~ {@code ###### ...}</li>
 *   <li>中文编号：{@code 第一章}、{@code 第二章 XXXX}、{@code 第 1.1 条}、{@code 第 3 节}</li>
 *   <li>阿拉伯数字：{@code 1.}、{@code 1.1}、{@code 1.1.1} 开头的短行</li>
 *   <li>其它：{@code 总则}、{@code 附则}、{@code 附录}、全大写短行</li>
 * </ul>
 *
 * @author buildcloud
 */
public class StructuredChunker {

    // ---------- 标题正则（按优先级依次匹配） ----------
    /** Markdown 标题：### xxx */
    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,6})\\s+(.+)$");
    /** 中文章节条：第一章 / 第 1.1 条 / 第 3 节 */
    private static final Pattern CN_HEADING = Pattern.compile(
            "^第\\s*([一二三四五六七八九十百零〇\\d]+(?:\\.\\d+)*)\\s*([章节条款])\\s*(.*)$");
    /** 阿拉伯数字编号：1. / 1.1 / 1.1.1 后跟文字 */
    private static final Pattern NUM_HEADING = Pattern.compile("^(\\d+(?:\\.\\d+)*)[.、\\s]\\s*(\\S.*)$");
    /** 特殊短标题 */
    private static final Pattern SPECIAL_HEADING = Pattern.compile(
            "^(总则|附则|附录\\s*[A-Z]?|前言|序言|目录|说明)\\s*$");

    /** 标题行最大长度（超过这个长度就不太可能是标题，而是正文以数字开头） */
    private static final int MAX_HEADING_LENGTH = 60;

    private final int maxChildSize;
    private final int maxParentSize;
    private final int minChunkLength;
    /** 是否在 child 内容前缀注入章节路径 */
    private final boolean injectSectionPath;

    /**
     * @param maxChildSize      child 目标大小（字符）
     * @param maxParentSize     parent 上限（字符）
     * @param minChunkLength    最小块长度（过滤页眉页脚）
     * @param injectSectionPath 是否注入章节路径前缀
     */
    public StructuredChunker(int maxChildSize, int maxParentSize, int minChunkLength,
                             boolean injectSectionPath) {
        if (maxChildSize <= 0 || maxParentSize < maxChildSize) {
            throw new IllegalArgumentException(
                    "参数非法：maxChildSize=" + maxChildSize + " maxParentSize=" + maxParentSize);
        }
        this.maxChildSize = maxChildSize;
        this.maxParentSize = maxParentSize;
        this.minChunkLength = minChunkLength;
        this.injectSectionPath = injectSectionPath;
    }

    /**
     * 执行结构化分块
     *
     * @param text 原文
     * @return 分块结果（含 child 与 parent）
     */
    public SplitResult split(String text) {
        SplitResult result = new SplitResult();
        if (text == null || text.isBlank()) {
            return result;
        }
        String normalized = normalize(text);

        // ---------- ① 按标题切段 ----------
        List<Section> sections = splitByHeadings(normalized);
        result.setSectionCount(sections.size());
        result.setHeadingDetected(sections.size() > 1);

        // ---------- ② 段内递归切分 + ③ 父子关系 ----------
        long chunkIdSeq = System.currentTimeMillis();
        for (Section section : sections) {
            List<String> childTexts = splitSectionRecursively(section.getContent());
            if (childTexts.isEmpty()) {
                continue;
            }
            // 父块：整个小节（若超过 maxParentSize 则按句子截断到上限）
            long parentId = ++chunkIdSeq;
            String parentContent = truncateToSize(section.getContent(), maxParentSize);
            Chunk parent = new Chunk();
            parent.setId(parentId);
            parent.setContent(parentContent);
            parent.setSectionPath(section.getPath());
            parent.setRole(Chunk.ROLE_PARENT);
            parent.setParentId(null);   // 父块自身无父
            parent.setSectionIndex(result.getParents().size());
            result.getParents().add(parent);

            // child：每个小段
            for (int i = 0; i < childTexts.size(); i++) {
                String childBody = childTexts.get(i);
                Chunk child = new Chunk();
                child.setId(++chunkIdSeq);
                // **上下文注入**：前缀带章节路径
                child.setContent(injectSectionPath && !section.getPath().isBlank()
                        ? "【" + section.getPath() + "】" + childBody
                        : childBody);
                child.setSectionPath(section.getPath());
                child.setRole(Chunk.ROLE_CHILD);
                child.setParentId(parentId);
                child.setSectionIndex(i);
                result.getChildren().add(child);
            }
        }
        return result;
    }

    // ============================================================ ① 标题切段

    /**
     * 按标题把全文切成若干「小节」
     */
    private List<Section> splitByHeadings(String text) {
        List<Section> sections = new ArrayList<>();
        String[] lines = text.split("\n", -1);

        StringBuilder currentBody = new StringBuilder();
        // 章节路径栈：level → 标题文本
        String[] pathStack = new String[7];
        String currentPath = "";

        for (String line : lines) {
            HeadingMatch heading = parseHeading(line);
            if (heading != null) {
                // 遇到新标题：先把之前积累的内容存成一节
                if (currentBody.toString().trim().length() > 0) {
                    sections.add(new Section(currentPath, currentBody.toString().trim()));
                    currentBody.setLength(0);
                }
                // 更新路径栈
                int lvl = Math.min(heading.level, 6);
                pathStack[lvl] = heading.title;
                for (int i = lvl + 1; i < pathStack.length; i++) {
                    pathStack[i] = null;
                }
                currentPath = buildPath(pathStack, lvl);
                // 标题本身也进正文（保留上下文，避免"第三章"丢了）
                currentBody.append(line.trim()).append('\n');
            } else {
                currentBody.append(line).append('\n');
            }
        }
        // 收尾
        if (currentBody.toString().trim().length() > 0) {
            sections.add(new Section(currentPath, currentBody.toString().trim()));
        }

        // 若没识别到任何标题（sections 只有 1 个且 path 为空），整篇当一节
        if (sections.isEmpty()) {
            sections.add(new Section("", text.trim()));
        }
        return sections;
    }

    /**
     * 尝试把一行解析为标题
     *
     * @return null 表示不是标题
     */
    private HeadingMatch parseHeading(String rawLine) {
        String line = rawLine.trim();
        if (line.isEmpty() || line.length() > MAX_HEADING_LENGTH) {
            return null;
        }
        // Markdown
        Matcher md = MD_HEADING.matcher(line);
        if (md.matches()) {
            return new HeadingMatch(md.group(1).length(), md.group(2).trim());
        }
        // 特殊短标题
        if (SPECIAL_HEADING.matcher(line).matches()) {
            return new HeadingMatch(2, line);
        }
        // 中文章节条
        Matcher cn = CN_HEADING.matcher(line);
        if (cn.matches()) {
            String num = cn.group(1);
            String unit = cn.group(2);
            String rest = cn.group(3) == null ? "" : cn.group(3).trim();
            // 层级：章=1，节=2，条=3（条号里带点则更深）
            int level = switch (unit) {
                case "章" -> 1;
                case "节" -> 2;
                default -> 3;
            };
            if (num.contains(".")) {
                level = Math.min(6, level + num.split("\\.").length - 1);
            }
            // 【修正】标题必须包含「编号 + 单位 + 说明」，而不是只有编号。
            // 之前用 `line.length() > 0 ? line : rest` 恒等于 line，虽然保留了完整行，
            // 但路径构建时若 line 被截断就会丢掉小节名（W8 实测踩到）。
            // 这里显式拼装：第 3.2 条 + 空格 + 混凝土养护
            String title = rest.isEmpty() ? line : ("第 " + num + " " + unit + " " + rest);
            return new HeadingMatch(level, title);
        }
        // 阿拉伯数字编号（1. / 1.1 / 1.1.1）
        Matcher num = NUM_HEADING.matcher(line);
        if (num.matches()) {
            String numbering = num.group(1);
            String rest = num.group(2).trim();
            // 标题通常简短且不以标点结尾；正文句子常有「。」
            if (rest.length() > 0 && rest.length() < 40 && !rest.endsWith("。")
                    && !rest.endsWith("，") && !rest.endsWith("：")) {
                int level = Math.min(6, numbering.split("\\.").length + 1);
                return new HeadingMatch(level, line);
            }
        }
        return null;
    }

    private String buildPath(String[] stack, int upToLevel) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= upToLevel && i < stack.length; i++) {
            if (stack[i] == null || stack[i].isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(" > ");
            }
            // 路径里的标题过长会挤占 chunk 预算，但**不能截断到失去语义**。
            // 实测（W8）：第三节的「第 3.2 条 混凝土养护」被截到 30 字就丢了小节名，
            // 导致子块不知道自己属于哪一条。放宽到 50 字，足够容纳典型章节路径。
            String t = stack[i];
            sb.append(t.length() > 50 ? t.substring(0, 50) + "…" : t);
        }
        return sb.toString();
    }

    // ============================================================ ② 递归切分

    /**
     * 小节内递归切分：超长就逐级降级切分粒度
     *
     * <p>优先级：整个小节 → 段落（双换行）→ 句子 → 硬切</p>
     */
    private List<String> splitSectionRecursively(String sectionContent) {
        List<String> result = new ArrayList<>();
        if (sectionContent.length() <= maxChildSize) {
            if (sectionContent.trim().length() >= minChunkLength) {
                result.add(sectionContent.trim());
            }
            return result;
        }
        // 段落级
        for (String para : sectionContent.split("\n\\s*\n")) {
            String p = para.trim();
            if (p.isEmpty()) {
                continue;
            }
            if (p.length() <= maxChildSize) {
                if (p.length() >= minChunkLength) {
                    result.add(p);
                }
            } else {
                // 句子级
                result.addAll(splitBySentence(p));
            }
        }
        return result;
    }

    /**
     * 句子级切分：累积到接近 maxChildSize 就输出一块，**不切穿句子**
     */
    private List<String> splitBySentence(String paragraph) {
        List<String> result = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        int start = 0;
        for (int i = 0; i < paragraph.length(); i++) {
            char c = paragraph.charAt(i);
            boolean boundary = c == '。' || c == '！' || c == '？' || c == '；' || c == '\n';
            if (!boundary) {
                continue;
            }
            String sentence = paragraph.substring(start, i + 1);
            start = i + 1;
            // 加上这句会超长 → 先输出
            if (buffer.length() > 0 && buffer.length() + sentence.length() > maxChildSize) {
                String chunk = buffer.toString().trim();
                if (chunk.length() >= minChunkLength) {
                    result.add(chunk);
                }
                buffer.setLength(0);
            }
            // 单句本身就超长 → 硬切（兜底，避免死循环）
            if (sentence.length() > maxChildSize) {
                for (int k = 0; k < sentence.length(); k += maxChildSize) {
                    String piece = sentence.substring(k, Math.min(k + maxChildSize, sentence.length()));
                    if (piece.trim().length() >= minChunkLength) {
                        result.add(piece.trim());
                    }
                }
                continue;
            }
            buffer.append(sentence);
        }
        // 收尾
        String tail = paragraph.substring(start).trim();
        if (tail.length() > 0) {
            if (buffer.length() + tail.length() > maxChildSize && buffer.length() > 0) {
                String chunk = buffer.toString().trim();
                if (chunk.length() >= minChunkLength) {
                    result.add(chunk);
                }
                buffer.setLength(0);
            }
            buffer.append(tail);
        }
        if (buffer.length() >= minChunkLength) {
            result.add(buffer.toString().trim());
        }
        return result;
    }

    // ============================================================ 辅助

    private String normalize(String text) {
        return text.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace('\u3000', ' ')
                .replaceAll("\n{3,}", "\n\n")
                .trim();
    }

    /** 把内容截断到指定长度（尽量在句号处截断） */
    private String truncateToSize(String content, int maxSize) {
        if (content.length() <= maxSize) {
            return content.trim();
        }
        String cut = content.substring(0, maxSize);
        int lastPeriod = Math.max(cut.lastIndexOf('。'), cut.lastIndexOf('\n'));
        if (lastPeriod > maxSize * 0.6) {
            cut = cut.substring(0, lastPeriod + 1);
        }
        return cut.trim();
    }

    public int getMaxChildSize() {
        return maxChildSize;
    }

    public int getMaxParentSize() {
        return maxParentSize;
    }

    // ============================================================ 数据结构

    /** 标题匹配结果 */
    private record HeadingMatch(int level, String title) {
    }

    /** 一个小节 */
    @Data
    private static class Section {
        private final String path;
        private final String content;
    }

    /**
     * 分块（父或子）
     */
    @Data
    public static class Chunk {
        public static final String ROLE_PARENT = "parent";
        public static final String ROLE_CHILD = "child";

        private long id;
        private String content;
        /** 章节路径（如 "第三章 混凝土施工规范 > 第 3.2 条 混凝土养护"） */
        private String sectionPath;
        /** parent 或 child */
        private String role;
        /** 子块的父块 id（父块为 null） */
        private Long parentId;
        /** 在小节内的序号 */
        private int sectionIndex;
    }

    /**
     * 分块结果
     */
    @Data
    public static class SplitResult {
        private List<Chunk> parents = new ArrayList<>();
        private List<Chunk> children = new ArrayList<>();
        /** 识别出的小节数 */
        private int sectionCount;
        /** 是否识别到标题层级（false 表示降级为整篇一节） */
        private boolean headingDetected;

        public int totalChunks() {
            return parents.size() + children.size();
        }

        public String summary() {
            return String.format("section=%d heading=%s parent=%d child=%d",
                    sectionCount, headingDetected, parents.size(), children.size());
        }
    }
}
