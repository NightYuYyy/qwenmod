# r31–r37.3 Bug 修复记录

范围：`mod-r31`（3.4.4 / 206）至 `mod-r37.3`（3.5.5 / 218）。记录虚拟屏、无障碍、Shizuku、数据库与工作区相关的已修 bug。

## r31 — 虚拟屏会话静默重建（VR-1）
- **现象**：回合结束会话被销毁后，后续 `launch` / `screenshot` / `inspect` / `tap` / `tap_node` / `swipe` / `key` / `text` 直接抛 `No virtual screen session`。
- **修复**：在 `opMutex` 内按默认尺寸静默重建并继续执行，返回 `session_recreated: displayId=N`；重建后清空 `lastInspect`，旧索引失效，避免按旧索引误点新屏。`destroy` / `status` / `tasks` / `preview_on/off` 不触发重建。

## r32 — 虚拟屏移交质量（VR-2 / VR-3 / VR-4）
- **VR-2**：移交前权限框、小窗、跳过广告残留，页面滚动位置丢失 → 先 `waitForIdle`，只点有遮罩语义的弹窗，全屏只认“跳过/skip”，最大可滚动节点回顶，找不到关闭按钮的对话框用定向 BACK 兜底。
- **VR-3**：Agent 为跑腿新开的 App 残留在 recents → 记录该包建屏前是否已在主屏后台，Agent 新开任务移交后 `removeTask` 结束，失败则随虚拟屏销毁。
- **VR-4**：销毁虚拟屏时抢焦点/把原 App 移走 → 建屏记录主屏前台包，销毁时前台未变则直接释放，不移动任务。

## r33 — 虚拟屏文本注入多行/缩进与回读校验（VF-1）
- **现象**：多行文本换行被压平、缩进丢失，单行框遇到换行可能触发 ENTER 提前提交，注入后无法确认是否落地。
- **修复**：读取焦点输入框 `TYPE_TEXT_FLAG_MULTI_LINE`；多行框走剪贴板粘贴真实 `\n`/`\t`，单行框压成空格且绝不发 ENTER，CRLF 归一 LF；返回 `readback=match|mismatch|suppressed|unavailable`、`field_len=before->after`，密码框只标 `suppressed`。

## r33.1 — 文本注入 VF-5 / VF-6 / VF-7
- **VF-5**：实际 `\r`/`\r\n` 及调用方误传字面量 `\\r` 未归一 → 统一归一为 LF，返回 `cr_normalized` / `cr_literal_normalized`。
- **VF-6**：`inspect` 截断长文本没有标记，调用方误把截断内容当完整文本 → 节点加 `text_len` / `text_truncated`，顶层 `truncated_by` 加入 `text`，验收以 `text` 动作的 readback 为准。
- **VF-7**：焦点缺失或注入失败仍谎报 “Text sent to the focused field” → 新增 `applied=true|false|unknown`；`focus_not_found` / `focus_lost_after_injection` / mismatch 为 `applied=false` 且 `ok=false`，密码框 `suppressed` 为 `applied=unknown`。

## r34 — `shizuku_shell` 只读判读与批量一次确认（VF-3）
- **现象**：只读判读过粗，管道、引号、`/dev/null` 重定向、`awk`/`sed` 查询等被误杀；批量命令逐条弹审批卡。
- **修复**：新增 `ShizukuShellPolicy` 分离词法与命令层，支持 `;`/`&&`/`||`/`|` 分段、纯字面量引号、白名单重定向和更多只读命令；`commands[]` 支持 1–8 条：整批只读自动执行，任意一条需确认只弹一张卡并逐条标 `只读/需确认/禁止`，拒绝整批不执行，永久禁止项执行前整批拦截；新增 `ShizukuShellToolUI` 确认卡。

## r34.1 — 策略口径对齐 + VF-8 假聚焦自愈初版
- **策略原因**：新增 `ShizukuPolicyReason` 枚举和 fail-closed 优先级，单条/批量响应统一带 `read_only` / `policy_reason`；拒绝原因改为 `user_denial_reason`，与策略原因分开。
- **误判修复**：双引号内 `$` 只在后接变量/特殊参数/命令替换时判展开；`file` 加入普通只读白名单（`-C/--compile` 仍要确认）；批量上限固定 8；空文本 no-op 返回 `note=empty_content`。
- **VF-8 初版**：树报 `focused=true` 但输入通路已断的“假聚焦”导致粘贴不落地；新增输入前自检和首次 mismatch 且原文未变时补 tap 重试一次。r34.2 修正了其探针误判 LIVE、重试被门控跳过的问题。

## r34.2 — VF-8 写撤焦点探针与重试真值表
- **根因**：r34.1 只按无障碍树 `FOCUS_INPUT` + 窗口 focused/active 判 LIVE，B 站切走再切回会复读树信号；重试入口和幻影 note 又被 `before.focused==true` 门控，字段为 false 时静默跳过重试且无 note。
- **修复**：恢复事件后首次注入前，用罕见哨兵 `_q` 走与正式注入相同的 `plan.mode`（paste 或 keys）并严格全文回读：原文不变=`STALE`；原文+哨兵=`LIVE` 并用 `KEYCODE_DEL` 删除后回读确认原文；不可读/异形变化=`UNAVAILABLE`；未探=`SKIPPED`。哨兵碰撞按全文严格相等区分，不误删原文已有 `_q`。
- **重试真值表**：仅首次 `mismatch` 且字段一字未变才重读 bounds、补 tap、重试一次；重试 `match` → `note=refocus_retry, attempt=2`；仍一字未变 → `field_reports_focused_but_paste_not_landed`；变了但仍 mismatch（部分落地）→ 维持原 mismatch 路径；首次就变了不重试。

## r35 — VF-2 控件树/坐标口径、VF-8 四态、VF-9 失败签名
- **VF-2 语义缺失**：WebView/Flutter/Compose/自绘大容器无节点导致 inspect 空树 → 追加不带 `i` 的 `opaque_container=true` 诊断节点（`likely=...`、`recommend=screenshot`），不占 `MAX_NODES`、不进入 `tap_node` 索引；顶层输出 `opaque_containers` 与 `recommend`。
- **VF-2 坐标**：截图与 tree bounds/tap/swipe 统一逻辑像素；截图/tap/swipe 全部按 `0..1000` 视觉网格换算，`tap_node(i)` 直接用 bounds；`VirtualScreenTree` 增加 `width/height` 并输出 `screen_size=WxH`。
- **VF-8 四态**：`focus_probe` 从 `LIVE|STALE|UNKNOWN` 拆为 `LIVE|STALE|SKIPPED|UNAVAILABLE`，区分“按设计未探”和“探了失败”。
- **VF-9 失败签名**：注入接口失败时，若注入前后都读不到焦点字段 → 统一 `verify=unavailable, note=focus_not_found, applied=false`；有字段但接口失败 → `verify=not_sent, note=injection_failed`；选择器、微信等无字段场景口径一致。

## r36 — VR-9 / VR-8 / VR-7 / VR-2 收尾
- **VR-9 fail-closed 移交**：`HandoffPolicy.decideHandoff()` 取代简单 `before != after`；主屏需双采样（间隔 300ms）一致、已从建屏 App 切到目标 App、排除 Launcher/分屏歧义、焦点框/IME/通知栏均为空且主屏探测可用，否则返回具体 reason 并静默销毁，不再把 Via/跑腿 App 甩到桌面。
- **VR-8 销毁出口统一**：`!handoff` 分支不再只写 `discarded` 就 release，标准 App 任务逐个走 `retireTask()` 出口，fate 输出 `discarded(finished)` / `discarded(closed)`，recents 不残留虚拟屏任务。
- **VR-7 弹层计数**：无障碍 flags 不再塞 HandoffPolicy 位；按“有遮罩语义的独立 window”计数，排除 IME 与 SystemUI 状态/导航/通知栏，真弹窗+IME 只数弹窗；`handoffCleanupInternal` 等待窗口列表就绪最多 800ms，仍为空标 `no_windows`。
- **VR-2 / VR-7 摘要与滚动**：`idleWaited` 改为 `idleOk`，输出 `idle=ok|unavailable` 不再写 `timeout`；`dialogs` 只数实际关闭弹层；`scroll_top` 只整理主窗口且避免顶部空滚/触发 refresh。

## r37 / r37.1 — A11Y-4 / A11Y-6（Phone Use 管线）
- **A11Y-4 多窗口**：新增 `PhoneLayerPolicy`，按 window layer 分层，上层有 `touch_outside` 或重叠 ≥60% 标下层 `covered`；元素中心落上层窗口且自身 ≥50% 被盖判 OVERLAP；被遮元素直接丢弃、不可点；输出 `Windows`/`Overlay`/`window`/`layer`。
- **A11Y-4 同窗口**：r37.1 增加 `PhonePaintNode` + `sameWindowCovered()`，DFS enter/exit 绘制序判断后绘制 surface 是否包含元素中心；`touch_outside` 容器不误杀自身内容；`overlayReason`、`z=` 输出。
- **A11Y-6**：`grid=RxC` 改为 `items=N cols=M`，不把 RecyclerView `rowCount` 当真实行数；无 `CollectionInfo` 时按可见直接子节点 bounds 推断行列。
- **注意**：这两轮实际改的是 Phone Use（主屏无障碍），对用户提供的 B 站虚拟屏 9.2 样本不生效；由 r37.2 纠正。

## r37.2 — A11Y-4 / A11Y-6 虚拟屏管线纠正
- **根因**：用户样本 `{"windows":[{"id":3185,...,"nodes":[...]}]}` 来自虚拟屏 `ScreenInspect.inspect()`，不是 Phone Use；r37/r37.1 在 vc215/vc216 的虚拟屏路径完全没有变化。
- **A11Y-4 虚拟屏遮挡**：新增 `ScreenOcclusionPolicy`，虚拟屏 DFS 记录 enter/exit 绘制序；后绘制 surface 节点 bounds 包含元素中心即判覆盖。被覆盖节点 `click:false` + `covered:true`，存在遮挡时全窗口带 `z:<enter>`；窗口/顶层输出 `overlay`、`overlay_reason`（`view_overlap`/`touch_outside`）、`covered_count`/`covered_nodes`；`tapInspectNode` 拒绝 `covered=true` 节点。B 站样本 i=29「立即观看」被 i=93 联想层覆盖，i=32 不误伤，联想层自身不 covered。
- **A11Y-6 虚拟屏集合字段**：优先系统 `CollectionInfo`；无 `CollectionInfo` 且可滚动时读取最多 40 个可见直接子节点 bounds 推断 `items`/`cols`；网格单元输出 `row`/`col`/`row_span`/`col_span`/`heading`。

## r37.3 — 数据库损坏保护与工作区修复（适配上游 3.4.1）
- **DB 损坏删库**：AndroidX 默认 `onCorruption` 遇到 SQLite 损坏（含 FTS 索引不一致）会删除 `.db`/`-wal`/`-shm`，导致对话全丢 → 给 requery 工厂加 `PreserveDatabaseFilesOnCorruptionFactory`，`onCorruption` 只记日志不删文件，异常交由安全模式处理，库文件保留可导出。
- **FTS 索引损坏**：索引损坏时保存会话会回滚或搜索直接报错 → `MessageFtsManager.resetIfOnlyIndexCorrupt()` 先用 `PRAGMA quick_check` 判定，只有结果正常或问题全部落在 `FTS5 table main.message_fts` 才删表重建索引，主库损坏返回 false 保留原异常；`ConversationRepository` 把 FTS 索引移到会话事务提交之后，统一 `withIndexRecovery`，索引重建成功后后台全量重建（`Mutex` 防并发），删除会话改为先删会话再清索引，避免重建把已删会话写回。
- **`/tmp` 粘滞位**：`RootfsPatcher` 原只设 `rwxrwxrwx`（0777），Claude Code 等拒绝在无粘滞位目录建 socket → `/tmp`、`/var/tmp` 设为 `1777`（`Files.setAttribute("unix:mode")` → `Os.chmod` → Java 权限兜底，跳过软链，避免宿主机误改软链目标）。
- **proot 升级**：升级到 `5.1.107.105`（臂64/x86_64 `libproot_exec.so` 与 arm64 loader），修复 `/proc/self/uid_map` 为空导致跨 PRoot socket 身份不一致、共享存储建硬链接失败把原文件改名为 `.l2s.*` 丢文件导致 git 无法提交、信号杀死退出码误报 0；同步更新 AI 的共享存储提示。

## 验证摘要
- r31–r37.2 各轮定向单测累计覆盖：`HandoffPolicyTest` 10、`ScreenGeometryTest` 3、`TextInputPolicyTest` 15、`ShizukuShellReadOnlyTest` 19、`PhoneLayerPolicyTest` 11、`PhoneUseToolTest` 21、`ScreenOcclusionPolicyTest` 3；r37.3 新增 `MessageFtsCorruptionPolicyTest` 2 与 `FtsMatchQueryTest` 4 通过，`rootfsPatcherAppliesAndroidProotDefaults` 通过。
- 说明：Windows 上部分需要 `sh`/`awk` 的 workspace 宿主 shell 用例本来就失败，与上述修复无关。
