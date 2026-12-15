# 项目笔记 · 问题 / 反思 / 优化

> 用法：每天收工前 15 分钟填写。踩坑必须记「根因」而不是只记「怎么绕过的」——面试讲踩坑经历时，根因才是加分项。
> 分区：📌 问题记录 ｜ 💭 反思 ｜ ⚡ 优化待办 ｜ 🧾 环境与账号备忘 ｜ 🎤 面试 15 问答案要点（Day 7 填）

---

## 📌 问题记录

| 日期 | 阶段 | 问题 | 根因 | 解决 | 状态 |
|---|---|---|---|---|---|
| 9/26 | S0 | 蓝图假设 Docker Compose 起中间件，但本机没有 Docker 也没装 WSL | Windows 家庭版装 WSL2+Docker Desktop 一次性成本高，且非项目核心 | 决策：开发期用本机原生 MySQL80 服务 + 原生 Redis（d:\develop\Redis）；Docker 只留给 Stage 6 部署（届时再决策 WSL2 或云服务器） | ✅ |
| 9/26 | S0 | Redis 启动后 ping 返回 NOAUTH | redis.windows.conf 里设了 requirepass | 密码写入 application-local.yml（已 gitignore），CLI 操作带 `-a` | ✅ |
| 9/26 | S0 | 本机 JDK 是 21，蓝图锁 JDK 17 | - | pom 里 `<java.version>17</java.version>`：JDK 21 编译器用 release=17 目标，产物与 JDK 17 语义一致，无需另装 | ✅ |
| 9/26 | S0 | 本机原生 Redis 是 3.2.100（微软 Windows 移植版），蓝图目标 7.x | 项目用到的命令（EVAL/GET/DECR/SADD/SISMEMBER/HSET/PEXPIRE）与 Redisson(3.0+)/Lettuce 均兼容 3.2，已实测 EVAL+SADD/SISMEMBER 通过 | 开发期先用 3.2；部署用 Docker redis:7-alpine。若 Day 4 锁相关出现莫名报错，备选方案：换 tporadowski Redis 5.0.14 Windows 版（10 分钟迁移） | 🔄 观察 |
| 9/28 | S0 | PowerShell 执行 `mysql -uroot -p < sql/schema.sql` 报「"<"运算符是为将来使用而保留」 | PowerShell 不支持 `<` 输入重定向（bash/cmd 专属语法），不是 MySQL 的问题 | 用 `mysql -uroot -p -e "source sql/schema.sql"`（mysql 自己读文件，还避开 PS 管道 GBK 编码坑）；根治：VSCode 终端默认 profile 改为 Git Bash，指南里的命令都是 bash 语法 | ✅ |
| 9/28 | S0 | PowerShell 执行 `curl localhost:8080/actuator/health` 报「无法识别该 URI 前缀」 | PS 的 `curl` 是 Invoke-WebRequest 别名（非真 curl），且该写法缺 `http://` 前缀；应用本身正常（后台实测 health=UP，Stage 0 已过） | 用 `curl.exe http://localhost:8080/...`；指南新增「0.终端约定」章节 + PS 对照表；约定：以后所有命令必须注明执行终端 | ✅ |
| 12/15 | S0 复核 | 旧快照写「Docker/WSL 未装、JDK 21」，与现状不符 | 9 月之后本机环境变化，文档没有跟着更新 | 实测复核：JDK 25.0.5.1（`mvn -q compile` 仍通过）、Docker 29.8.2 + Compose v5.6.0、WSL 用户确认已装；MySQL80 Running、Redis 仍 3.2.100；同步修正 AGENTS/CLAUDE/NOTES/README/pom 注释 | ✅ |
| | | | | | |

<!-- 模板（复制上面一行填写）：
| 日期 | S? | 现象 | 根因 | 怎么解决的 | ✅/🔄 |
-->

## 💭 反思

- 9/26：选型阶段两次推翻（seckill → shortlink → 自建）说明"先看约束再选方案"——30h 工期约束下，fork 大项目的隐性成本（环境坑）远大于自建骨架。**教训：工期紧张时，可控性 > 现成功能。**
- 10/7：Service 要不要 interface+Impl 的争论——我最初的理由是"规范、迟早用得上"，被反驳服之：接口+Impl 是 Spring 1.x 只能 JDK 动态代理时的历史产物，Boot 默认 CGLIB 后技术前提消失；本项目 Stage 2-6 将出现的 5 个 Service 多实现点为 0（方案 A/B 是 git tag 切换不是运行时双实现）；且 IDEA Extract Interface 让"现在不加"可 2 分钟无成本反悔。**教训："规范"要能说出它成立的技术前提；前提没了，规范就该重审——面试被问"为什么没抽接口"，这套理由本身就是加分项。**
- （每天至少一条：今天哪个决策花了最长时间？值不值？）

## ⚡ 优化待办（想到就记，别打断当天主线）

- [ ] P1：布隆过滤器否定实验——实现→压测→记录"穿透占比 <0.1%、QPS 无提升故回滚"（蓝图第 9 节，简历素材）
- [ ] P1：微服务拆分（Nacos + Gateway）
- [ ] P2：候补/换课接口（Redisson 锁的额外真实落点）
- [ ] P2：选课资格白名单（布隆的唯一合理落点，几十万级）

## 🧾 环境与账号备忘（本机，非机密的可写这里）

| 项 | 值 |
|---|---|
| MySQL | 本机服务 `MySQL80`（8.0，12-15 复核 Running），root 密码在 application-local.yml |
| Redis | `d:\develop\Redis`，**3.2.100**（12-15 复核未变），启动：`./redis-server.exe redis.windows.conf`，密码见 application-local.yml，CLI：`redis-cli.exe -a <密码>` |
| RabbitMQ | 4.4.1 zip 解压到 `D:\develop\RabbitMQ`，Erlang 29.2 在 `D:\develop\Erlang-29.2`（2026-12-15 安装）；启动 `start-rabbitmq.bat`，节点名 `rabbit@localhost`（中文主机名会让 CLI badarg），数据/日志已迁到 D 盘 |
| JMeter | `d:\develop\apache-jmeter-5.6.3`（与蓝图要求 5.6 一致，免装） |
| JDK / Maven | **JDK 25.0.5.1**（12-15 复核，`mvn -q compile` 通过）/ Maven 3.9.15（`D:\develop\maven`） |
| Docker / WSL | **均已装**（12-15 复核）：WSL 用户确认已装、Docker Desktop 29.8.2 + Compose v5.6.0；Stage 6 无需再装环境 |
| Git 打点 | 计划 v1-baseline → v2-cache-warmup → v2-lock-lua → v3-mq → v4-ratelimit → v5-fulllua → v1.0；**截至 12-15 实际无 tag**，Stage 0/1/2 已提交但漏打点 |

## 🎤 面试 15 问答案要点（Day 7 填，问题清单见蓝图第 11 节）

1. 为什么课程维度用 Lua 而不用锁？——（Day 4 后填）
2. ……
