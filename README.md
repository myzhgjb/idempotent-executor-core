# idempotent-executor · 幂等执行器（防重复副作用）

同一个业务动作被提交 1 次还是 100 次，外部系统都只应该发生一次副作用；进程在"外部已执行、本地还没记账"的窗口里被杀，重启后必须先对账再决定要不要重做。

后端 Spring Boot 3.2.5 + Java 17，前端原生 HTML/CSS/JS（零 CDN），账本用本地 JSON 文件持久化。

---

## 一、这个项目想解决什么

长任务 Agent 调用外部系统（建单、扣款、发消息）时有三个经典坑：

1. **重复提交**：用户点两次、前端重试、MQ 重投，都会让同一个动作执行多次；
2. **崩溃窗口**：外部建单成功、本地还没写"已完成"，进程被 `kill -9`。重启后既不能当没做过（会重复建单），也不能当成功（可能其实失败了）；
3. **并发穿透**："查账本 → 判断没有 → 执行"这三步之间，另一个请求也查到了"没有"，于是两个都执行了。

这个项目把这三件事拆成可验证的代码：幂等键、账本、对账、按 key 串行化，以及一个"连续提交 3 次 / 并发 5 个 / 半提交"的演示工作台。

---

## 二、核心工程点

### 1. 幂等键 = 业务键 + 内容 SHA-256

```
key = sha256(businessKey + "|" + content)[0..24]
```

- 只用业务键会把"同一张发票改了金额再提交"误判为重复，改后的单永远发不出去；
- 内容参与哈希后，同键同内容稳定、内容变了就是新动作；
- 完整 64 位摘要保留在 `contentHash` 里，对账时逐位比对，不只是比前 24 位。

### 2. 账本三态：RUNNING / DONE / FAILED

| 状态 | 含义 | 下一步 |
|---|---|---|
| RUNNING | 决定要执行，结果未知（崩溃就卡这里） | 先对账，不能盲目重跑 |
| DONE | 外部已确认成功 | 直接返回历史结果 |
| FAILED | 明确失败 | 允许重试 |

账本每次变更都立即落盘（`data/ledger/ledger.json`），否则重启后 RUNNING 会变成"没有记录"，重跑就重复了。

### 3. 流水线：提交 → 查账本 → 执行 → 落账

执行器按固定顺序走，每一步都记录耗时与说明，前端把这四段画成流水线：

- 命中 DONE：停在第二步，直接返回缓存结果；
- 命中 RUNNING：先对账，外部有记录就补记 DONE（`RECONCILED`），没有才允许执行；
- 都没有：先写 RUNNING → 调外部 → 写 DONE。

"先写 RUNNING 再碰外部系统"是关键顺序。反过来（先执行再记账）崩溃就彻底查不出到底做没做。

### 4. 并发：同 key 串行 + 双重检查

`ConcurrentGuard` 按幂等键加锁，抢到锁后再查一次账本。实测 5 个线程同时提交同一个 key：**1 个执行，4 个排队后命中缓存**，外部只有 1 条记录。

### 5. 外部系统自己也要去重

`ExternalStub` 按 `(businessKey, contentHash)` 联合主键插入，已存在就返回旧记录。这是最后一道保险——即使账本文件被误删，重复调用也建不出第二条。

---

## 三、架构

```
┌──────────────────────────────────────────────────────────────┐
│  浏览器工作台（原生 HTML/CSS/JS）                              │
│  KPI ×5 │ 提交表单 │ 请求流水线 │ 结果卡（3 次/并发/半提交）    │
│         │ 幂等账本表格 │ 外部系统记录                          │
└───────────────────────────┬──────────────────────────────────┘
                            │ REST /api
┌───────────────────────────▼──────────────────────────────────┐
│  ExecutionService（演示编排：单次/三次/并发/半提交）            │
└───────────────────────────┬──────────────────────────────────┘
                            │
┌───────────────────────────▼──────────────────────────────────┐
│  IdempotentExecutor                                           │
│  SUBMITTED → LEDGER_LOOKUP → (CACHED | RECONCILED | EXECUTED) │
│                              → LEDGER_BEGIN → EXECUTED        │
│                              → LEDGER_COMMITTED               │
└──┬────────────────┬─────────────────┬──────────────────┬─────┘
   │                │                 │                  │
┌──▼──────┐  ┌──────▼──────┐  ┌───────▼───────┐  ┌───────▼──────┐
│ Ledger  │  │ConcurrentGu.│  │ ReconcileQuery│  │ ExternalStub │
│3 态账本 │  │ 同 key 串行 │  │ 崩溃后对账    │  │ 联合主键去重 │
│JSON 落盘│  │ 双重检查    │  │               │  │ 真实执行计数 │
└─────────┘  └─────────────┘  └───────────────┘  └──────────────┘
```

一次请求的状态走向：

```
无历史 ──► 写 RUNNING ──► 调外部 ──► 写 DONE
                │
                └──崩溃──► 下次提交：RUNNING ──► 对账 ──┬── 有记录 ──► 补记 DONE
                                                      └── 无记录 ──► 重新执行
```

---

## 四、目录结构

```
idempotent-executor/
├── pom.xml
├── src/main/java/com/myzhgjb/idempotent/
│   ├── IdempotentExecutorApplication.java
│   ├── key/          IdempotencyKey（业务键 + 内容 SHA-256）
│   ├── ledger/       Ledger（RUNNING/DONE/FAILED，JSON 落盘）
│   ├── executor/     IdempotentExecutor（流水线 + 对账 + 崩溃模拟）
│   ├── external/     ExternalStub（联合主键去重）、ReconcileQuery
│   ├── concurrency/  ConcurrentGuard（同 key 串行）
│   ├── engine/       ExecutionService（单次/三次/并发/半提交/看板）
│   └── api/          ExecutionController
├── src/main/resources/
│   ├── application.yml
│   └── static/       index.html / style.css / app.js
├── src/test/java/... IdempotencyTest（13 项）
└── screenshots/
```

---

## 五、运行

### 1. 环境要求

- JDK 17+、Maven 3.8+
- 无需数据库、无需 Docker，离线可跑

### 2. 打包

```bash
mvn clean package -DskipTests
```

实测输出（节选）：

```
[INFO] Building idempotent-executor 1.0.0
[INFO] --- spring-boot:3.2.5:repackage (repackage) @ idempotent-executor ---
[INFO] Replacing main artifact with repackaged archive
[INFO] BUILD SUCCESS
```

产物：`target/idempotent-executor-1.0.0.jar`（约 21 MB）

### 3. 启动

```bash
java -jar target/idempotent-executor-1.0.0.jar --server.port=8112
```

实测输出（节选）：

```
2026-12-08T11:57:14.291+08:00  INFO  --- [main] o.s.b.w.embedded.tomcat.TomcatWebServer : Tomcat started on port 8112 (http)
2026-12-08T11:57:14.402+08:00  INFO  --- [main] c.m.i.IdempotentExecutorApplication    : Started IdempotentExecutorApplication in 3.2 seconds
```

首次启动会自动灌一组演示数据：一张正常重复提交的单、一张半提交（RUNNING）的单、一张正常完成的单。

### 4. 打开工作台 / 调接口

浏览器访问 <http://localhost:8112>。

```bash
# 连续提交 3 次（同一个业务键、同一份内容）
curl -s -X POST http://localhost:8112/api/submit-three \
  -H "Content-Type: application/json" \
  -d '{"businessKey":"INV-2026-0201","content":"供应商=华东电子;金额=12800.00;含税=是","amountYuan":"12800.00"}'

# 5 个并发同 key
curl -s -X POST "http://localhost:8112/api/concurrent?threads=5" \
  -H "Content-Type: application/json" \
  -d '{"businessKey":"INV-2026-0203","content":"供应商=鼎信供应链;金额=4300.00;含税=是","amountYuan":"4300.00"}'

# 半提交：外部已建单、账本停在 RUNNING
curl -s -X POST http://localhost:8112/api/split-brain \
  -H "Content-Type: application/json" \
  -d '{"businessKey":"INV-2026-0204","content":"供应商=快捷贸易;金额=3900.00;含税=否","amountYuan":"3900.00"}'
```

### 5. 跑测试

```bash
mvn test
```

实测输出：

```
[INFO] Tests run: 13, Failures: 0, Errors: 0, Skipped: 0 -- in com.myzhgjb.idempotent.IdempotencyTest
[INFO] Tests run: 13, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

覆盖点：键稳定性与内容敏感性、SHA-256 格式、首次执行、缓存命中、三次提交只执行一次、RUNNING 对账认账、RUNNING 无外部记录时重做、FAILED 可重试、并发只放行一个、账本重启后可读、流水线阶段与耗时、内容变化产生新记录、看板计数自洽。

---

## 六、运行截图

### 1. 连续提交 3 次：业务动作只执行 1 次

![连续提交](screenshots/01-submit-three.png)

从图里能看到：

- 结果卡大字「**1 次业务动作实际执行**」，下面三颗标签：第 1 次 `EXECUTED`，第 2、3 次 `CACHED`；
- 外部记录仍是 1 条，累计执行 1 次；
- 流水线停在「查账本」并标为蓝色当前步，后面两段标注"本次未走到（命中缓存或已提前返回）"；
- 账本表 2 条：`INV-2026-0201` DONE、`INV-2026-0202` RUNNING；
- 右侧黄色卡提示半提交：外部已建单、账本未 DONE。

### 2. 并发 5 个同 key + 半提交

![并发与半提交](screenshots/02-concurrent-split.png)

- 并发卡：「**1 次真实执行 / 5 个请求**」，排队等锁 4 次，来源分布 `EXECUTED×1、CACHED×4`；
- 流水线高亮「执行外部动作」，右侧徽章 `半提交`，说明账本停在 RUNNING；
- 账本表里两条 RUNNING（0202、0204），结果列为空——这正是需要人工或对账介入的状态；
- 外部记录表 4 条，金额与业务键一一对应，没有因为并发出现重复单号；
- 顶部 KPI：提交 5 次、实际执行 4 次、缓存命中 2 次。

---

## 七、接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/dashboard` | 看板 + 最近一次三种演示结果 |
| GET | `/api/ledger` | 账本全量 |
| POST | `/api/submit` | 单次提交 |
| POST | `/api/submit-three` | 连续提交 3 次并汇总 |
| POST | `/api/concurrent?threads=5` | 并发同 key |
| POST | `/api/split-brain` | 半提交崩溃演示（外部成功、账本 RUNNING） |
| POST | `/api/reset` | 清空账本与外部记录 |

---

## 八、实测数据

| 场景 | 结果 |
|---|---|
| 连续提交 3 次（同 key 同内容） | 业务动作执行 1 次，外部记录 1 条，后 2 次 CACHED |
| 并发 5 个同 key | 真实执行 1 次，排队 4 次，外部记录 1 条 |
| 半提交后再次提交 | 对账命中，补齐 DONE，执行次数不变 |
| RUNNING 但外部无记录 | 允许重做，执行次数 +1 |
| 内容变化（同业务键） | 生成新幂等键，允许新记录 |
| 账本重启 | 从 `data/ledger/ledger.json` 重新加载，状态不丢 |
| FAILED 后重试 | 允许执行并回到 DONE |

---

## 九、与原版/理想方案的差距

| 维度 | 生产方案 | 本项目 |
|---|---|---|
| 账本存储 | Redis / MySQL 唯一索引 | 本地 JSON 文件 |
| 分布式锁 | Redis RedLock / ZooKeeper | 单进程 ReentrantLock |
| 外部系统 | 真实 ERP / 支付网关 | 进程内 Stub |
| 过期清理 | TTL + 归档 | 无（演示数据量小） |
| 对账 | 定时批处理 + 人工工单 | 请求时同步对账 |
| 失败补偿 | 重试队列 + 死信 | 手动重试接口 |

刻意保留的边界：

- 对账只查"有没有"，不比对金额——真实系统还要校验金额、币种、状态；
- 不加"自动重试直到成功"的循环，重复失败应该暴露给人；
- 账本不存业务明文，只存键与结果单号，避免把敏感数据写进幂等表。

---

## 十、许可

MIT License。代码可自由用于学习与二次开发。

> 本项目为工程演示，所有单据、金额、外部记录均为仿真数据。
