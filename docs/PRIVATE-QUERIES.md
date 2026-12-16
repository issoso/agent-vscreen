# 私人查询（2.1.0）

这是**本机查询**的一个受限入口。远程 MCP 客户端能发请求，不能自己操作副屏。只支持把用户开放、在手机上运行并核对过的一项数值送回同一配对。它**不是**任意 Android 应用 API，也没有桌面小组件、自动订阅、跨应用组合或 MCP 交互卡片。

## 手机端

1. 在首页「在副屏打开应用」打开要用的应用并接管，示教最多四次文字按钮点按，在保存页另存为含数值结果的查询。已有示教和普通配对不变；文字结果不能开放。
2. 若已按既有流程开启公网 MCP，为需要这一能力的客户端单独配对。比对手机和客户端的配对码，在手机确认界面选 **仅私人查询**（手机上还没有数值查询时不显示这一项），完成既有生物识别或设备凭据确认。该配对不能在设置里升成通用权限，也不能由现有通用配对替代。
3. 在副屏全屏页打开 **本机查询 › 私人查询**。选择查询、一个数值结果和该配对，按 **开放这项查询**，再用既有强确认（指纹或设备凭据，不接受长按）批准；开放、撤销和分享都写入安全日志。授权 30 分钟、最多接收 5 个新请求；客户端能看到查询名，所以名称不要包含敏感信息。
4. 请求到达时，首页「等你处理」多一张卡片并发一条通知，不启动应用、不点屏、不自动确认。打开那个应用并接管，回到示教起始页，核对配对、应用与步骤，再按 **在这台手机上运行**。运行仍用本机查询的当前副屏、原签名、画面核对、控制权检查和安全检查。需要认证或新的系统/敏感操作确认就停止；不把确认交给 MCP。
5. 手机上显示核对到的数值与单位。确认无误再按 **分享这个数值**；也可拒绝。拒绝后客户端拿不到它。客户端取到的已分享数据不能撤回，撤销只能阻止此后的读取和操作。

请求等候不超过 5 分钟；运行有 45 秒上限（本机引擎仍有自己的 30 秒上限）；待分享预览和已分享值分别最多保留 90 秒。界面只在这些时刻到点或记录变化时刷新，不定时轮询。应用更新或重装、查询改版或切换版本、撤销、到期、关闭公网、取消配对及进程重启都会使相应授权失效，不会自动恢复。一次只在当前接管的副屏运行，别把等待队列当定时任务。

## 已认证的 MCP

新配对仍走原有 OAuth 2.1；不接受本机 API Token、URL 参数或客户端伪造的会话身份。OAuth 的对外最小兼容范围仍写作 `look`，但这种配对的服务端权限**不包含**通用 `look`。普通配对不会得到下表工具；这种受限配对也不能调用普通工具、远程截图、CLI、事件、控制命令及通用 MCP Tasks。客户端不用持有本地版任何凭据。

| `tools/call` 名称 | `arguments` | `structuredContent` |
| --- | --- | --- |
| `vscreen_private_list` | `{}` | `queries`：本人授权的 `query_id`/`name`；可为空 |
| `vscreen_private_request` | `query_id`，客户端生成的 `request_id` | `run_id`，`state`，`result_available`，`awaiting_phone_share` |
| `vscreen_private_result` | `run_id` | 同上；手机核对并明确分享后才有 `result: {number, unit}` |

各 ID 用小写标准 UUID，严格拒绝额外参数。网络重试复用本次的 `request_id`，不创建另一次运行。已撤销、过期、跨配对或未知 ID 统一为 `UNAVAILABLE`；不要自动改用新请求 ID 重跑。支持原有 legacy 和 stateless `2026-07-28` MCP 单请求；不支持私人查询的批量或进度流。每个回复的 `structuredContent` 带 `ok`、`code`、`next`，与其他工具一致；不可用时 `code` 为 `UNAVAILABLE`、`next` 为 `ask_user`。旧客户端还可以从文本内容读取同一份经过筛选的 JSON。现代请求的路由头仍需和方法/工具名匹配。

`tools/list` 只列固定描述符，不包含授权记录和结果；绝不把私人目录并入公共缓存。私人路由现代列表 `ttlMs=0`，HTTP 按既有规则 `Cache-Control: no-store`。服务端只回有限数值与经授权的单位；不回字段标签、App 页面、步骤、原始文字、截图或凭据。它仅对当前 OAuth 资源、客户端、独立配对和凭据有效；普通 MCP 公共列表保持原缓存策略。受限 OAuth 记录用独立存储键，旧版看不到这些凭据，不能把同一凭据当作通用看屏凭据。

## 任务状态与中断

- `queued`：收到请求，没有执行。
- `not_run`：被拒绝、过期，或确认没有派发点击的中止；不表示已读取到数值。
- `attempted`：执行意图已先落盘，不代表任何点击已生效。
- `checked`：选定数值已通过核对，不表示用户已分享或对方已收到；`result_available` 另行表示。
- `unknown`：可能已尝试操作，不能确认结果。先在原应用核对，不自动重跑。

重启时把 `queued` 转为 `not_run`、把 `attempted` 转为 `unknown`；不会恢复授权、任务执行、已核对数值或分享。重启或撤销授权后，同一配对仍能用原 `run_id` 查到最后的状态。手机私有的不可备份历史最多保存 128 条，仅保存随机查询/任务/配对标识及日期/状态，不保存旧画面或结果，不进入共享笔记、KeptPack、通用 RunBook 或公开消息。授权、待分享与发送的数值只在进程内存中保存。记录文件读不出来时，原文件另存为 `.broken` 留查，再从空记录开始；另存失败就停用私人查询，不会在坏文件上继续写或派发输入。

## S19 验收

- 隔离：两个不同配对（包括同一客户端重新配对）、普通凭据、未认证请求、旧版存储分区、现代/旧版列表和真实 HTTP no-store。
- 生命周期：排队不执行；前台明示执行；只接受准确的数值/单位；单独批准分享；等待、预览、结果过期；请求 ID 幂等；拒绝、撤销、改版、进程中断和日志损坏不续跑。
- 本地边界：S17 圈选重读、S18 示教查询与单步修复需继续通过。模拟配对/合成测试页只能验证指定路径，不替代真实客户端的 OAuth、机型副屏或真实手机验证。

## English summary

Use a distinct **Private queries only** public MCP pairing, expose one numeric result from a saved query with your fingerprint, then approve both the run and the exact value on the phone. Requests show in the home page's waiting list and as a notification. No generic screen access, background execution, widgets, subscriptions or automatic retries. A numeric value is never written to history. Existing permissions and routines are unchanged.
