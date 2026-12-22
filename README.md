# 高校选课系统（course-selection）

> 高并发下的并发正确性：超卖、重复选课、时间冲突、学分超限，四个问题一个都不能出现。
> 单体 Spring Boot 3 · 30 小时工期 · 所有性能数字均为 JMeter 实测。

## 技术栈

JDK 17 · Spring Boot 3.2 · MyBatis-Plus 3.5 · MySQL 8 · Redis（Lua 原子扣减）· Caffeine（L1）· Redisson（学生锁）· RabbitMQ（异步落库）· JMeter 5.6 · Docker Compose

## 核心设计（一句话版，详见 [course-selection-blueprint.md](course-selection-blueprint.md)）

- **双粒度并发控制**：课程维度 Redis Lua 原子扣减（无锁，避免全员串行）；学生维度 Redisson 锁（粒度与数据边界一致）
- **事务与锁的顺序**：锁在 `@Transactional` 外层，事务方法独立 Bean（`SelectionTxService`）
- **兜底链**：Lua 判重 → 学生锁 → `uk_student_course` 唯一索引（锁不是 100% 可靠）
- **削峰**：RabbitMQ 异步落库 + 消费幂等 + 死信；按 studentId 令牌桶限流（校园网 NAT，按 IP 会误杀整栋宿舍楼）
- **不用布隆过滤器**：课程全集可枚举、全量缓存 + 空值短 TTL 即可——加了、测了、否掉了

## 压测演进数据（2026-12-21 JMeter 5.6.3 实测）

> 场景：学生抢同一门容量 100 的热门课（线程号=学号，每人连发 12 次），并发 200/500/1000。口径、环境与原始结果见 [docs/05-交付文档.md](docs/05-交付文档.md)。

| 版本 | 配置 | QPS（200/500/1000） | P95 ms（200/500/1000） | 业务成功（200/500/1000） | 超卖数（200/500/1000） | 错误率 |
|---|---|---|---|---|---|---|
| v1 | 直连 MySQL 朴素版 | 1112 / 1553 / 1940 | 390 / 555 / 816 | 136 / 128 / 113 | **36 / 28 / 13** | 0% |
| v2 | + 缓存 + Lua 扣减 + 学生锁 | 608 / 948 / 1034 | 857 / 758 / 1209 | 100 / 100 / 100 | 0 / 0 / 0 | 0% |
| v3 | + MQ 异步落库 | 618 / 944 / 1027 | 696 / 766 / 1240 | 100 / 100 / 100 | 0 / 0 / 0 | 0% |
| v4 | + 令牌桶限流（防刷场景 400 请求中 143 个 1006） | 554 / 780 / 843 | 790 / 769 / 1246 | 100 / 100 / 100 | 0 / 0 / 0 | 0% |

方案 A（纯 Lua 全原子，去学生锁）vs 方案 B 对比：_未做（可选实验）_

## 本地启动（Windows，非 Docker）

```bash
# 1. MySQL：本机 MySQL80 服务；建库导表
mysql -uroot -p < sql/schema.sql
# 2. Redis：D:/develop/Redis5（5.0.14，端口 6380；Redisson 3.27 不兼容 3.2）
cd /d/develop/Redis5/bin && ./redis-server.exe redis.windows.conf &
# 3. 填好 application-local.yml 中 MySQL/Redis 密码后启动（该文件不进 Git）；必须用 JDK 21（JDK 25 会让 Lombok 失效）
export JAVA_HOME="D:/develop/JDK" && export PATH="$JAVA_HOME/bin:$PATH"
# 4. RabbitMQ（Stage 3 起需要）：双击 D:\develop\RabbitMQ\start-rabbitmq.bat，管理台 localhost:15672 (guest/guest)
mvn spring-boot:run
curl localhost:8080/actuator/health
```

服务器部署（Docker Compose）见 `docker/`，Stage 6 完成。

## 开发文档

- [course-selection-blueprint.md](course-selection-blueprint.md) — 完整规格（DDL / 接口 / Lua / 验收标准）
- [DEVELOPMENT_GUIDE.md](DEVELOPMENT_GUIDE.md) — 7 天逐日执行指南
- [NOTES.md](NOTES.md) — 问题 / 反思 / 优化记录
- [sql/schema.sql](sql/schema.sql) — 建表脚本（含索引设计理由）
- [docs/](docs/) — 项目文档体系：
  - `00-进度与动作记录` / `01-项目红线与边界` / `02-技术笔记` / `03-代码规范`
  - `04-需求文档`（A 底座 + B 选课决策 Agent 改造需求）/ `05-交付文档`（含压测实测数据）/ `06-产品介绍文档`
  - `07-选课Agent讨论记录` / `08-交互文档` / `09-技术路线` / `10-项目路线`（Agent 改造 M1–M3 已完成，M4–M7 规划中）
- [benchmark/](benchmark/) — JMeter 压测脚本与结果摘要（v1–v4 对照）
