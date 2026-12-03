package com.buildcloud.ai.dal.mysql.memory;

import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import com.buildcloud.ai.dal.dataobject.memory.AiMemoryDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * AI 长期记忆 Mapper（W8-P12，P3）
 *
 * @author buildcloud
 */
@Mapper
public interface AiMemoryMapper extends BaseMapperX<AiMemoryDO> {

    /**
     * 按用户取记忆，按重要性降序（召回与淘汰共用）
     *
     * @param userId 用户编号
     * @param limit  最多取多少条
     */
    default List<AiMemoryDO> selectTopByUserId(Long userId, int limit) {
        return selectList(new LambdaQueryWrapperX<AiMemoryDO>()
                .eq(AiMemoryDO::getUserId, userId)
                .orderByDesc(AiMemoryDO::getImportance)
                .orderByDesc(AiMemoryDO::getUpdateTime)
                .last("LIMIT " + limit));
    }

    /** 按业务键查（去重用）：同一用户同一 key 只应有一条未删除记录 */
    default AiMemoryDO selectByUserAndKey(Long userId, String memoryKey) {
        return selectOne(new LambdaQueryWrapperX<AiMemoryDO>()
                .eq(AiMemoryDO::getUserId, userId)
                .eq(AiMemoryDO::getMemoryKey, memoryKey)
                .last("LIMIT 1"));
    }

    /**
     * 记忆被召回时累加命中
     *
     * <p>用 SQL 自增而不是读-改-写（同会话计数的理由，见 P2 评审 I3）。</p>
     */
    @Update("UPDATE bc_ai_memory SET hit_count = hit_count + 1, last_hit_time = NOW() "
            + "WHERE id = #{id} AND deleted = 0")
    int incrementHit(@Param("id") Long id);

    /**
     * 批量累加命中（一次 UPDATE，避免 N 次往返）
     *
     * <p>用 {@code <script>} 拼 IN 子句——MyBatis 的 foreach 语法，
     * 参数用 {@code ${}} 不行（SQL 注入），必须用 {@code #{}} 占位符配合 foreach。</p>
     */
    @Update("<script>"
            + "UPDATE bc_ai_memory SET hit_count = hit_count + 1, last_hit_time = NOW() "
            + "WHERE deleted = 0 AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
            + "</script>")
    int incrementHitBatch(@Param("ids") java.util.List<Long> ids);

    /**
     * 按重要性从低到高淘汰
     *
     * <p>软删除（deleted=1）而不是物理删除：记忆是可审计资产，删错了要能捞回来。
     * 先软删，后续可加定时任务做物理清理。</p>
     */
    @Update("UPDATE bc_ai_memory SET deleted = b'1', update_time = NOW() "
            + "WHERE user_id = #{userId} AND id IN ("
            + "  SELECT id FROM ("
            + "    SELECT id FROM bc_ai_memory WHERE user_id = #{userId} AND deleted = 0 "
            + "    ORDER BY importance ASC, hit_count ASC, update_time ASC LIMIT #{count}"
            + "  ) t"
            + ")")
    int evictLowest(@Param("userId") Long userId, @Param("count") int count);
}
