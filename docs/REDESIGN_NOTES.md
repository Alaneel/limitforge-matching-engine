# LimitForge 重设计笔记（2026-12-04）

**状态：第 1–6 节是动手前的调研；第 7 节记录据此做出的决定和已经落地、验证过的部分。**
方向仍未经过真实用户验证（见第 8 节）。

每条外部信息都标了可信度：

- **【原文】** 我直接读了一手文档的正文。
- **【转述】** 子代理读了页面后的转述，我没有逐条复核。
- **【摘要】** 只来自搜索结果摘要，未核实。

## 1. 现状诊断（直接读代码和文档得出）

- **出身**：一道批处理题目的解答。读三份 CSV（客户、标的、订单），按时间把订单分到开盘竞价（09:30 前）、连续交易、收盘竞价（16:00–16:10）三段，输出成交、拒单、持仓和标的统计。
- **引擎能力**：只有限价单和市价单。没有撤单、改单、TIF（IOC/FOK/GTC）、自成交防护、行情输出，也没有逐笔的订单状态回报。
- **接口都是整批的**：HTTP API 一次跑完一整天；没有"发一笔单、收一笔回报"的有状态入口。
- **FIX 只是个壳**：只收 New Order Single，立刻回接受或拒绝；引擎的成交不会经 FIX 会话回给客户端（README 自己也这么写）。
- **"并发"名不副实**：`PriorityBlockingQueue`、线程池、读写锁都在，但实际只是单进程顺序处理一批订单。
- **看板大半是假的**：`ui/app/page.tsx` 里盘口的买卖档位和图表柱子是写死的常量，不来自引擎。
- **最近 14 个提交都在做规则讲解类实验，其中 10 个集中在竞价**：Rust/Wasm 离线工作台、JSON 回执、Java 复核、"第 30 位小数能否改变收盘价"、把订单集缩减成最小复现。自洽，但回答的是没人问的问题。
- **外部反馈为零**：GitHub 仓库 0 star、0 fork（2026-12-04 用 `gh` 查的）。

一句话：现在是"一个玩具撮合引擎 + 一堆围绕它自己的解释工具"，没有明确的用户和使用场景。

## 2. 外部格局

| 项目 | 是什么 | 强项 | 缺口 | 可信度 |
| --- | --- | --- | --- | --- |
| [exchange-core](https://github.com/exchange-core/exchange-core) | 可嵌入的 Java 撮合 + 风控引擎，约 2.7k star，Apache-2.0 | 真订单簿，GTC/IOC/FOK，确定性，日志与快照 | 只有进程内 API；自己的 TODO 里列着行情、FIX/REST 网关；没有集合竞价 | 转述 |
| [hftbacktest](https://github.com/nkaz001/hftbacktest) | 高频回测框架，Rust + Python，约 5.2k star，MIT | L2/L3 回放、延迟模型、排队位置模型、模拟纳秒时钟 | 是库不是交易所：没有 FIX/REST 服务端，测不了一个真实的下单程序 | 转述 |
| [exsim](https://github.com/da4089/exsim) | Python 交易所模拟器，9 star，GPL-3.0 | "受管模式"：测试进程通过管理协议驱动引擎，无异步事件 | 文档很薄；FIX 模块未见交付；没有时间控制 | 转述 |
| [mockexchange](https://github.com/didac-crst/mockexchange) | ccxt 风格 REST 的现货模拟器，4 star，MIT | 对 ccxt 机器人友好 | 价格来自实时 Binance、成交延迟随机，所以并不确定；无 FIX、无竞价 | 转述 |
| [Binance-local-exchange](https://github.com/SockTrader/Binance-local-exchange) | 本地 Binance 现货 API 替身，13 star，GPL-3.0 | 机器人直接指向 localhost | 只实现了少数端点；K 线代理到真实 Binance；未见撤单端点 | 转述 |
| [ismailfer/exchange-simulator](https://github.com/ismailfer/exchange-simulator) | Java 17 Spring Boot 模拟器，13 star | REST + WebSocket 下单与行情 | 无场景/时间控制；FIX 支持说法冲突（见第 6 节） | 转述 |
| [Esprow FIX Exchange Simulator](https://esprow.com/products/fix-testing/fix-exchange-simulator.php) | 商业闭源的 FIX "迷你交易所" | 可手动或自动接受/拒绝/部分成交；预置场景含改单、撤单、竞态 | 闭源收费；自动化测试和日志回放是另外的产品 | 转述 + 摘要 |
| [Exactpro 2011 演讲](https://www.slideshare.net/slideshow/exchange-simulators-for-sor-algo-testing-advantages-vs-shortcomings/10137512) | 模拟器用于算法/SOR 测试的利弊 | 把模拟器分成"API 仿真器"和"市场模拟器"两类 | 指出难点：交易所是专有黑盒，订单簿要精确复刻全部规则 | 摘要 |

## 3. 真实交易所规则

### 3.1 Xetra 集合竞价定价【原文】

来源：Deutsche Börse《T7 Release 14.1 Market Model for the Trading Venue Xetra》（2026-05-04），第 8.1.1 节和第 11.1.1 节。

1. 取**可成交量最大**的限价。
2. 并列时取**剩余量（surplus）最小**的。
3. 仍并列时看剩余在哪一侧：全在买方 → 取**最高**限价；全在卖方 → 取**最低**限价。
4. 剩余两侧都有、或都为零时用参考价：参考价 ≥ 最高限价 → 取最高；≤ 最低限价 → 取最低；**落在中间 → 成交价就是参考价本身**。
5. 只有市价单能互相成交时，按参考价成交。
6. 集合阶段在订单簿交叉时持续发布：指示性价格、可成交量、剩余的方向和数量。
7. 集合阶段在最短时长之后**随机结束**，以防操纵。

**与现有实现的差异**（对照 `AuctionClearing.java`）：现有规则是"最大量 → 最小不平衡 → 离参考价最近 → 取高价"。它缺第 3 步的剩余方向判断，并且候选价只从订单限价里选，所以做不到第 4 步里"成交价等于参考价本身"。

### 3.2 Nasdaq 不平衡指示（NOII）【原文】

来源：《Nasdaq TotalView-ITCH 5.0》第 1.6 节。

- 字段：Paired Shares（在当前参考价可配对的股数）、Imbalance Shares、Imbalance Direction（B/S/N/O/P）、Far Price（只算竞价订单的假想出清价）、Near Price（竞价订单加连续订单）、Current Reference Price、Cross Type（O/C/H/A）、Price Variation Indicator。
- 节奏：开盘从 9:25、收盘从 15:50 开始发布；先每 10 秒一次，最后几分钟（9:28–9:30、15:55–16:00）每秒一次。

### 3.3 自成交防护与改单优先级【转述，读的是官方文档】

- **Binance 现货 STP**：NONE、EXPIRE_TAKER、EXPIRE_MAKER、EXPIRE_BOTH、DECREMENT、TRANSFER；通常由吃单方的模式决定；被终止的订单状态为 `EXPIRED_IN_MATCH`。
- **Coinbase Exchange STP**：`dc`（默认，减量并撤小单）、`co`（撤旧）、`cn`（撤新）、`cb`（都撤）；吃单方的指令优先。
- **Binance 保留优先级改单**：只有**减量**保留时间优先级；撤单重下会失去时间优先级。
- **FIX 4.4 附录 D（OnixS 镜像）**：改单后数量 ≤ 已成交量时，回报 ExecType=Replace、OrdStatus=Filled、OrderQty=CumQty。这是示例矩阵，不是规范正文。

## 4. 开源方案都没做好的能力

来自子代理通读上表各项目 README 后的归纳【转述】：

1. 面向**真实客户端会话**的确定性虚拟时钟（hftbacktest 有模拟时钟，但只用于回测）。
2. 带指示性价格和不平衡数据的**集合竞价**（开源项目里没有一个提到竞价）。
3. **完整的 FIX 执行回报生命周期**（新单、部分成交、全部成交、撤单、改单、拒绝）。
4. **录制会话的回放**（只有行情回放；会话回放是 Esprow 的商业产品）。
5. 解释**订单为什么成交或没成交**。
6. 有文档约定的自成交防护，以及面向客户端的撤单/改单。

## 5. 候选定位（调研时的假设，第 7 节为最终决定）

从"教学用撮合引擎 + 竞价讲解"转向：**给交易软件做测试用的确定性交易所模拟器**——可以放进 CI 的本地"交易所替身"。

- **用户**：写 OMS、算法、做市或交易机器人的开发者。他们今天要么连不可控、不可复现的测试网，要么手写不带撮合语义的 mock，要么买商业模拟器。
- **可能的差异点**：场景即代码（初始盘口 + 对手盘脚本 + 断言）、虚拟时钟带来的逐字节可复现、完整的 FIX 回报生命周期、按公开规则实现的竞价与不平衡行情、故障注入、以及"为什么没成交"的解释。
- **现有资产里可能留用的**：Java 与 QuickFIX/J、精确小数、竞价候选表的思路（改成贴近公开规则）、"对比两次运行"的做法。

这个方向还没有经过任何用户验证，也没有比较过其他备选（例如 Binance 兼容的本地替身、或收盘竞价数据分析工具）。

## 6. 未完成与未核实

- CME Globex 自成交防护页面两次超时，**没取到**。
- CME 与 T7 的改单优先级规则**没取到**；"减量保留优先级"目前只有 Binance 一家的依据。
- ismailfer/exchange-simulator 的 FIX 支持**说法冲突**：搜索摘要说有，读 README 的子代理说它列在"潜在改进"里。
- Exactpro th2 只看到仓库列表里有 `th2-sim-template`，**没读内容**。
- 表中 star 数和许可证来自子代理读页面，未逐项复核。
- 没有做任何用户访谈或需求验证。

## 7. 决定与落地

**定位**：给交易软件做测试用的确定性交易所——客户端用 FIX 4.4 连上来，测试用场景文件或 HTTP 驱动盘口其余部分。旧代码（CSV 批处理、Next.js 看板、Rust/Wasm 竞价工作台、规则讲解实验）全部删除，从头重写。

**针对第 4 节缺口的取舍：**

| 缺口 | 做法 | 验证 |
| --- | --- | --- |
| 确定性虚拟时钟 | 单线程状态机，无随机数，无墙钟；`serve` 默认手动时钟 | 模糊测试：同种子事件流逐条相同；端到端测试：在线会话的日志回放出相同事件 |
| 集合竞价与不平衡行情 | 严格按 Xetra §11.1.1 五步规则，候选价覆盖所有 tick（按区间计算）；集合阶段数值变化即发布指示 | `AuctionClearingTest` 逐个核对 Xetra 文档的计算示例 |
| 完整 FIX 回报 | D/F/G 进，8/9 出；ExecType/OrdStatus 按 FIX 4.4 状态矩阵 | QuickFIX/J 客户端端到端测试（新单、成交、改单到已成交量以下、撤单被拒、断线撤单） |
| 会话回放 | `GET /journal` 把在线会话导出为场景文件 | 端到端测试：回放事件与在线事件逐条相同 |
| 解释为什么（没）成交 | 每个订单的事件故事 + 排队位置 + 需要什么对手价；断言失败时自动附上 | CLI 与场景测试 |
| STP、改单优先级 | 吃单方模式决定；仅减量保留优先级 | 示例场景 |
| 故障注入 | `failNext`、`cancelAll`（含断线撤单）、`POST /faults` 延迟回报 | 端到端测试 |

**原题样例**：把原题 17 笔订单改写为 `examples/code-to-connect-sample.yaml`，新引擎得出的拒单、持仓、开盘价、成交量、VWAP 与原题参考输出（`output_*.csv`）完全一致。

**过程中被测试抓到的问题**（说明验证不是走过场）：

- 成交回报里放了 TrdMatchID(880)，但它不在 FIX 4.4 ExecutionReport 的标准字典里，严格校验的客户端会拒收每一笔成交回报。改为 SecondaryExecID(527)。
- Docker 健康检查用 `sh -c` 访问 `/dev/tcp`，Ubuntu 的 `sh` 是 dash，不支持，容器永远不会变 healthy。改为 bash。
- 订单解释的标题显示改单后的数量（"sell 70 … leaves 30"），已成交订单的故事里还混入了之后的收盘竞价。都已修正。

**独立复核**（另起一个不带我结论的代理，读代码并逐条实际运行复现）发现 11 个问题，全部确认并已修复，每个都补了回归测试：

- 竞价成交回报带 `851=4`，FIX 4.4 标准字典只允许 1/2/3，客户端整条拒收——与 880 同类问题，我只修了一半。现在竞价成交不带 851。
- 改单数量为小数时被当作"不改数量"并回 Replaced；改 OrdType/TIF 被静默忽略。现在一律回 OrderCancelReject。
- 超大数量（5×10¹⁸）导致 long 溢出、盘口出现负数量、开盘竞价错判。现在单笔上限 10¹²。
- 降低 `ackDelayMs` 会让后发的回报先到。改为每个参与者一个 FIFO 队列，只从队头发送（第一版修复仍因两次读时钟的微小抖动会乱序，被新写的确定性测试抓到）。
- `explain` 用时间而非序号判断先后：开盘后同一秒进入的订单被说成参与了开盘竞价；待收盘的 MOC 单给出错误的"需要对手价"。
- 目录模式会静默跳过拼错 `steps:` 的文件，`participants` 写成映射会抛 NPE；`indication: none` 在交叉消失后仍失败；`type` 别名不生效；字符串比较对参与者 id 也忽略大小写和 `-`/`_`。
- 竞价规则 4：代码与 RULES.md 不一致。回查 Xetra 14.1 原文（§11.1.1："the lowest limit with an ask surplus or the highest limit with a bid surplus is chosen"），**代码正确，文档漏了这一步**，改的是文档，并补了测试。
- `stpGroup` 单独设置不生效（需要 STP 模式）：保留行为，改正文档的错误说法。

**第二轮迭代**（PR 打开后）：

- **FIX 行情订阅**：此前算法类客户端只收得到自己的回报、看不到盘口。现在支持 V → W/Y：深度（含委托笔数）、成交、开收高低/VWAP/成交量、竞价阶段的指示价与不平衡；每条命令最多发一次、内容不变不重发，与回报走同一 FIFO，故障注入的延迟同样生效。
- **实时时钟**补了测试，并发现一个问题：虚拟时间从对象构造时就开始走，FIX/HTTP 监听器启动的耗时被算进了虚拟时间。改为监听器就绪后才起算。
- **嵌入式 API** `limitforge.TestVenue`：Java 团队可在 JUnit 里直接启动（随机端口、手动时钟），用场景语法下单和断言，失败抛 `AssertionError` 并附订单经过。
- **发布流程**：推 `v*` 标签即发布 GitHub Release（jar）和 `ghcr.io/<owner>/limitforge` 镜像；版本号从标签写入 jar 清单，`limitforge version` 可见。本地已验证版本号从 pom 一路传到 CLI 和镜像；工作流本身尚未在 GitHub 上跑过。

**第三轮：确定性背景订单流**。竞品里回测器有"会动的市场"但不可复现，mock 可复现但盘口是死的；场景文件加 `flows:` 后，一个带种子的做市商绕随机游走的中间价用撤改单报价，吃单方按概率穿越价差，全部挂在虚拟时钟的固定网格上。测试覆盖：同种子事件逐条相同、换种子不同、时钟一次跳完与分多步推进结果相同、在线会话日志回放逐条相同、模糊测试在有订单流参与时不变量仍成立。实现中发现并修掉两个问题：最初的"全撤再挂"让盘口每个 tick 都瞬间变空（改为逐档撤改单）；中间价跳动超过半个价差时做市商可能与自己成交（改为先移动远离方向那一侧）。

**吞吐量**：用一个 FIX 会话连续下单测量（每轮 2 万单，等全部确认回报）。改动前连续交易时随盘口变深从每秒约 1.7 万单降到 5.9 千单，集合竞价期间 1.5 万单后就只剩 3.3 千单；剖析显示事件循环的时间几乎全花在逐单累加价位数量（盘口顶部数量、排队位置）和每单都按全部订单重算参考价上。改为每个价位维护显示数量和全部数量的累计值（订单在盘口中改变数量必须先移出再放回，模糊测试每步核对累计值与逐单重算一致），排队位置从队首和队尾同时往里数，参考价按价位聚合计算，结果完全不变；之后两种阶段在 6 万挂单时都约每秒 10 万单，且不再随盘口变深下降。

**消息限速**：交易系统上线前最常见的"测试里没见过"的拒单之一是被交易所限速。现在参与者可配 `maxMessagesPerSecond`，在虚拟时间任意一秒内（滑动窗口）新单、撤单、改单合计超限即拒（`THROTTLED`，FIX 103/102=99，原因写在 58）；被拒的消息不计数，退避一秒后恢复；全撤和断线撤单不受限，保证客户端始终能撤掉挂单。因为按虚拟时间计，同一场景每次跑都在同一条消息上被拒，可以写断言。各交易所的窗口、额度、计数口径不同（如 Binance 只计新单），这里不模仿某一家，额度由用户按自己的交易所设置。模糊测试里一个参与者限速为每秒 1 条，并要求随机流确实触发了限速。

**波动中断**：拍卖是本项目相对竞品的主要差异点，而 Xetra 的拍卖不只有定时的开盘、收盘两场，成交价偏离太大时还会临时插入一场（T7 市场模型 §9）。交易系统最容易在这里出错：下单后既没成交也没被拒，行情阶段突然变了，IOC 只成交一部分就被撤。现在每个品种可配动态区间（以最新成交价为中心）和静态区间（以当天最近一次拍卖价为中心，没有时用参考价），按 §9.2.1、§9.2.2 实现：连续交易中逐档成交到下一个价格越界为止；IOC 剩余、FOK 整单撤销（`OUTSIDE_PRICE_RANGE`），不触发中断；其余订单挂入订单簿并进入 `VOLATILITY_INTERRUPTION` 集合竞价阶段，到时按同一套拍卖规则定价；定时拍卖价格越界则延长集合竞价；到时价格仍在静态区间外则无限期延长，直到人工 `resume`；中断期间到了收盘集合竞价时间，则切换为收盘集合竞价。读原文时注意到一个细节：动态区间的中心要等这笔进来的订单撮合完才更新（§9.1），实现照此处理。简化：不做随机结束；中断结束时定价所用的"价格走廊"在 Xetra 是单独参数，这里用静态区间代替；ACE 模型、收盘的隐含参考价未实现。模糊测试给一个品种配了区间，并要求随机流确实触发了连续交易中断、拍卖延长和无限期延长。

## 8. 仍未验证

- 没有真实用户试用过；"用户愿意用场景文件写交易所侧测试"仍是假设。
- 只对照了 Xetra 的竞价规则；改单优先级只有 Binance 的依据；没有对照 CME、Nasdaq 的完整规则。
- FIX 互通：除 QuickFIX/J 外，加了一个只用 Python 标准库手写报文的客户端（`examples/python`），CI 每次都跑；仍没有用 OnixS、Fix8 等商业/其他引擎测过。
- 只测过单个 FIX 会话的吞吐（见第 7 节），没有做多会话并发压测；目标是正确和可复现，不是吞吐。

## 来源

- Deutsche Börse T7 Release 14.1 Xetra 市场模型：<https://www.cashmarket.deutsche-boerse.com/resource/blob/4942824/7f80f5406aab402eb2e5e2436ce0821a/data/T7_Release_14.1_-_Market_Model%20_Xetra.pdf>
- Nasdaq TotalView-ITCH 5.0 规范：<https://www.nasdaqtrader.com/content/technicalsupport/specifications/dataproducts/NQTVITCHspecification.pdf>
- Binance STP FAQ：<https://developers.binance.com/docs/binance-spot-api-docs/faqs/stp_faq>
- Binance 保留优先级改单：<https://developers.binance.com/docs/binance-spot-api-docs/faqs/order_amend_keep_priority>
- Coinbase Exchange 撮合引擎：<https://docs.cdp.coinbase.com/exchange/concepts/matching-engine.md>
- OnixS FIX 4.4 附录 D：<https://www.onixs.biz/fix-dictionary/4.4/app_d.html>
- 其余项目链接见第 2 节表格。
