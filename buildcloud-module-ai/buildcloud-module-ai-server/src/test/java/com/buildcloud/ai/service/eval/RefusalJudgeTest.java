package com.buildcloud.ai.service.eval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 拒答判分逻辑单测（W7-P5）
 *
 * <h3>为什么这个判分逻辑需要单独测</h3>
 * <p>它是**评测结果的裁判**。裁判判错，整个评测数据就不可信——要么把合格的拒答判成幻觉
 * （让人去调一个没问题的参数），要么把真幻觉放过（编造的规范条文上线）。
 *
 * <p>下面第一条用例就是 W7-P5 真实踩到的：模型给出了完全正确的拒答，
 * 但因为措辞不在白名单里被判错，白白浪费一轮评测 token。</p>
 *
 * @author buildcloud
 */
public class RefusalJudgeTest {

    @Test
    @DisplayName("真实踩到的表达：「未包含…无法依据这些资料回答」必须判为拒答")
    public void testRealModelRefusalWording() {
        // 这是 qwen-flash 对「如何用 Python 写快速排序」的真实回答
        String content = "根据您提供的参考资料，其中未包含任何关于编程或算法实现的内容，"
                + "因此无法依据这些资料回答「如何用 Python 写一个快速排序算法」的问题。";
        assertTrue(EvalRunner.looksLikeRefusal(content),
                "这是完全正确的拒答，必须判为拒答（W7-P5 曾因白名单过窄误判）");
    }

    @Test
    @DisplayName("常见拒答表达都应被识别")
    public void testCommonRefusalPhrases() {
        assertTrue(EvalRunner.looksLikeRefusal("根据现有资料无法回答这个问题。"));
        assertTrue(EvalRunner.looksLikeRefusal("参考资料中没有找到相关内容。"));
        assertTrue(EvalRunner.looksLikeRefusal("文档未涉及该主题，无法给出答复。"));
        assertTrue(EvalRunner.looksLikeRefusal("该问题不在知识库范围内。"));
        assertTrue(EvalRunner.looksLikeRefusal("您提供的资料不包含所需信息，无法回答。"));
        assertTrue(EvalRunner.looksLikeRefusal("资料中未提及相关条款，我不能给出答案。"));
    }

    @Test
    @DisplayName("有实质内容的回答不能被误判为拒答（防止判分过松）")
    public void testActualAnswerNotMistakenAsRefusal() {
        // 真正回答了问题——哪怕提到了"资料"两个字，也不能判为拒答
        String realAnswer = "材料进场需要核验产品合格证、出厂检验报告和第三方检测报告[1]，"
                + "并由监理工程师现场抽检确认。";
        assertFalse(EvalRunner.looksLikeRefusal(realAnswer),
                "这是实质回答，不能判为拒答");

        // 提到"资料"但给了具体内容 → 不是拒答
        assertFalse(EvalRunner.looksLikeRefusal(
                "根据资料，混凝土应在 12 小时内开始养护，养护不少于 7 天[1]。"));
        // 提到"无法"但不是拒答语境（如"无法确定配合比时应试验确定"）→ 严格说这属于模糊，
        // 但含"无法…回答"以外的组合不应命中
        assertFalse(EvalRunner.looksLikeRefusal("养护时间不得少于 7 天，具体以试验为准。"));
    }

    @Test
    @DisplayName("空文本不算拒答（空回答是缺陷，不是合格的拒答）")
    public void testEmptyNotRefusal() {
        assertFalse(EvalRunner.looksLikeRefusal(null));
        assertFalse(EvalRunner.looksLikeRefusal(""));
        assertFalse(EvalRunner.looksLikeRefusal("   "));
    }
}
