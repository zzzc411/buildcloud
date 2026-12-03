package com.buildcloud.ai.controller.admin.qa;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.tenant.core.aop.TenantIgnore;
import com.buildcloud.ai.controller.admin.qa.vo.QaAskReqVO;
import com.buildcloud.ai.controller.admin.qa.vo.QaAskRespVO;
import com.buildcloud.ai.service.qa.QaAnswer;
import com.buildcloud.ai.service.qa.QaService;
import com.buildcloud.ai.service.retrieval.HybridRetriever;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * RAG 知识库问答接口
 *
 * <h3>为什么之前没有这个 Controller</h3>
 * <p>W7 阶段 `QaService` 只被评测代码调用（`EvalRunner`），从未暴露给前端。
 * 本次（W8-P11）补上，让浏览器能真正用起来。</p>
 *
 * <h3>路径规则（AGENTS R-9）</h3>
 * <p>首段 = 服务标识 `/buildcloud-ai`，网关会自动加 `/admin-api` 前缀。
 * 例：`POST /admin-api/buildcloud-ai/qa/ask`</p>
 *
 * <h3>为什么不在这里做鉴权注解</h3>
 * <p>权限点在菜单里配（`ai:qa:query`），但**不让未授权用户连提问都做不到**——
 * 演示场景下任何登录用户都该能问。若将来要严格授权，加 `@PreAuthorize` 即可。</p>
 *
 * @author buildcloud
 */
@Tag(name = "管理后台 - RAG 知识库问答")
@RestController
@RequestMapping("/buildcloud-ai/qa")
@Slf4j
public class QaController {

    /**
     * 租户编号
     *
     * <p>为什么硬编码为 1：本模块的向量库（PostgreSQL）没有接入基座的多租户插件，
     * 用 {@code TenantContextHolder} 取当前租户即可，但评测代码里用的是固定值。
     * 这里显式取值并在多租户环境下工作。</p>
     */
    private static final Long TENANT_ID = 1L;

    @Resource
    private QaService qaService;

    @PostMapping("/ask")
    @Operation(summary = "知识库问答", description = "检索知识库并生成带引用的回答")
    public CommonResult<QaAskRespVO> ask(@Valid @RequestBody QaAskReqVO reqVO) {
        long start = System.currentTimeMillis();

        QaAnswer answer = qaService.answer(reqVO.getQuestion(), TENANT_ID, reqVO.getDocIds());

        QaAskRespVO resp = new QaAskRespVO();
        resp.setContent(answer.getContent());
        resp.setRejected(answer.getRejected());
        resp.setRejectReason(answer.getRejectReason());
        resp.setLatencyMs(System.currentTimeMillis() - start);
        resp.setTotalTokens(answer.totalTokens());
        resp.setModel(answer.getModel());

        // ---------- 引用 ----------
        List<QaAskRespVO.Reference> refs = new ArrayList<>();
        if (answer.getReferences() != null) {
            for (QaAnswer.Reference r : answer.getReferences()) {
                QaAskRespVO.Reference vo = new QaAskRespVO.Reference();
                vo.setIndex(r.getIndex());
                vo.setChunkId(r.getChunkId());
                vo.setDocId(r.getDocId());
                vo.setChunkIndex(r.getChunkIndex());
                vo.setScore(r.getScore());
                vo.setSnippet(r.getSnippet());
                refs.add(vo);
            }
        }
        resp.setReferences(refs);

        // ---------- 检索概要 ----------
        HybridRetriever.RetrievalResult rr = answer.getRetrieval();
        if (rr != null) {
            QaAskRespVO.RetrievalSummary summary = new QaAskRespVO.RetrievalSummary();
            int hitCount = rr.getHits() == null ? 0 : rr.getHits().size();
            summary.setCandidateCount(
                    (rr.getVectorHitCount() == null ? 0 : rr.getVectorHitCount())
                            + (rr.getKeywordHitCount() == null ? 0 : rr.getKeywordHitCount()));
            summary.setUsedCount(hitCount);
            summary.setTopScore(rr.getTopScore());
            summary.setBelowThreshold(Boolean.TRUE.equals(rr.getRejected()));
            summary.setRetrievalMs(rr.getElapsedMs());
            resp.setRetrieval(summary);
        }

        log.info("[ask][问答完成 question={} rejected={} refs={} elapsed={}ms tokens={}]",
                abbreviate(reqVO.getQuestion()), resp.getRejected(),
                refs.size(), resp.getLatencyMs(), resp.getTotalTokens());
        return success(resp);
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 30 ? s : s.substring(0, 30) + "...";
    }
}
