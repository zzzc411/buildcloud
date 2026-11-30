# ADR 决策记录

> 记录 spec v1.0（§11，D1-D21）**之后**的新决策。spec 内已记录的决策不重复在此登记。
> 命名：`{seq:03d}-{slug}.md`，如 `001-sharding-jdbc-version.md`。新建后回 spec §11 追加一行索引（只写编号+标题），并登记到 `docs/00-index.md`。

## 模板

```markdown
# ADR-{seq}: {标题}

- 日期：YYYY-MM-DD
- 状态：提议 / 接受 / 废弃（被 ADR-xxx 取代）
- 关联：spec §X / ADR-00x / plan-wN-xxx

## 背景
（为什么现在要决策；约束是什么）

## 决策
（选择了什么，一句话可执行）

## 理由与替代方案
（为什么选它；放弃的方案及放弃原因）

## 影响
（对代码/排期/文档的连带改动清单）
```

## 已有决策索引

| 编号 | 标题 | 状态 |
| --- | --- | --- |
| ADR-001 | 服务间 RPC 方式 = Spring Cloud OpenFeign | 接受（2026-11-25） |
| ADR-002 | 本地 Nacos 命名空间改用 public（dev 不可用） | 接受（临时，2026-11-25） |
| ADR-003 | BPM 审批结果跨服务回调转发器（bpm-server 新增 1 类 + 追加 bean） | 接受（2026-11-27） |
| ADR-004 | 逻辑删除与业务唯一约束口径（A 类 Service 校验 / B 类保留索引） | 接受（2026-11-27） |
| ADR-005 | RocketMQ starter 显式声明（基座 optional 不传递） | 接受（2026-11-28） |
| ADR-006 | 引入 Apache Seata 客户端（AT 模式），两自研服务显式声明 starter | 接受（2026-11-30） |
