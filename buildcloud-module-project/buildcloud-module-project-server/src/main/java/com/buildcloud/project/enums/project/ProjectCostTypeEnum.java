package com.buildcloud.project.enums.project;

import cn.hutool.core.util.ArrayUtil;
import cn.iocoder.yudao.framework.common.core.ArrayValuable;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.Arrays;

/**
 * 项目成本类型枚举
 *
 * 对应 bc_project_cost.cost_type（spec v1.2 §6.4「项目成本归集」+ plan-w6 Phase 3「项目成本」汇总口径）。
 *
 * 为什么先只落「材料成本」一种：本 Phase（W6-P1）唯一的写入方是 material 服务的出库回调，
 * 而人工/机械/分包/其他成本的来源业务（合同结算、签证变更）在 W7-W8 才建。
 * 枚举一次定义完整（与 {@code StockBizTypeEnum} 同思路），后续各 Phase 只写不新增枚举，
 * 避免每个 Phase 各写一份魔法数字，也避免「类型放列」那种改表才能扩类型的坑。
 *
 * @author buildcloud
 */
@Getter
@AllArgsConstructor
public enum ProjectCostTypeEnum implements ArrayValuable<Integer> {

    MATERIAL(1, "材料成本"),
    LABOR(2, "人工成本"),
    MACHINERY(3, "机械成本"),
    SUBCONTRACT(4, "分包成本"),
    OTHER(5, "其他成本");

    /**
     * 成本类型值（落库值）
     */
    private final Integer costType;

    /**
     * 成本类型名（前端展示）
     */
    private final String name;

    public static final Integer[] ARRAY = Arrays.stream(values())
            .map(ProjectCostTypeEnum::getCostType).toArray(Integer[]::new);

    @Override
    public Integer[] array() {
        return ARRAY;
    }

    /**
     * 校验成本类型值是否合法
     *
     * @param costType 成本类型值
     * @return 是否合法
     */
    public static boolean isValid(Integer costType) {
        return ArrayUtil.contains(ARRAY, costType);
    }

}
