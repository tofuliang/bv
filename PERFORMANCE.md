# 性能优化方案（TV 主线）

## 范围与测量原则

审查基线为 `feature/restricted-favor-squashed` 的 `48fbee60`；当前 `settings.gradle.kts` 只包含 TV app，移动端模块未参与构建。工作区 `libs` 子模块指针已有独立改动，基线与优化组必须使用**同一个**子模块提交。以下触发频率由源码推导，不是设备测得的加速幅度。先用 JDK 21、Android SDK 36 和同一台 TV/模拟器测量，再决定是否继续优化低优先级路径。

建议分别记录：冷启动至首页可交互时间、播放开始至首帧时间、连续播放 60 秒的主线程 p95/p99 帧耗时和掉帧数、前台/后台 CPU wakeup 与内存峰值、同一输入下的 HTTP 请求数、冷/热 Gradle 构建时长。使用 Android Studio System Trace / Memory Profiler、网络请求计数和 Gradle `--profile`；每次只改变一项，固定视频、账号、网络、设备、构建变体与缓存状态。对 Restricted 和 Default 两种变体分别验证。

## 第一轮：已实施，待设备量测

| 优先级 | 热路径及证据 | 最小修复 | 验收条件 |
| --- | --- | --- | --- |
| P0 | `VideoPlayerV3ViewModel.checkAndTriggerAutoSkip` 在 TV 每 100 ms 轮询时通过 `Prefs.enableSponsorBlock` 的 `runBlocking` 收集 DataStore；有片段时还可能读第二次。 | 在 ViewModel 订阅偏好 Flow，一次缓存并实时更新；轮询只读内存。 | 连续播放期间轮询路径零次同步 DataStore 读取；设置关闭→开启→关闭仍立即生效，跳过/手动提示规则不变。比较主线程阻塞时间与掉帧。 |
| P0 | `player/tv/BvPlayer.kt` 的 100 ms Timer 每 tick 创建一个 coroutine，理论上 600 个 job/分钟。 | 一个随组合生命周期运行的协程循环，保留立即采样及 100 ms 周期。 | 每个在屏幕上的播放器只有一个轮询 job；暂停时的进度/缓冲显示和自动跳过行为不变。比较 job 分配、wakeup、seek 延迟。 |
| P0 | `RecommendViewModel.loadMore` 首次补齐 24 项时，异常被 `loadData` 吞掉，最多重复请求同一游标 30 次；网络层另有重试。 | 失败立即结束本轮补页，成功但 Restricted 本地过滤为空的页面继续前进。 | 一次显式加载在失败页上至多一次仓库调用；成功页仍可跨页补齐且不超过原 30 页上限。测 HTTP 请求数和首页加载时间。 |
| P1 | `VideoShot` 的 seek 位置变化会调用 `getImage`，进而为当前 sprite tile 执行 `Bitmap.createBitmap`，同一秒也重复裁剪。 | 只在视频缩略图对象或整数秒改变时取帧；预览位置仍跟随每次 seek。 | 同秒多次 seek 不产生新裁剪，跨秒/换视频刷新画面，位置每次更新；测 Bitmap 分配、native heap、seek 帧耗时。 |

以上改动不改变轮询频率、网络重试配置、字幕处理和 SponsorBlock 的默认设置。尚无 Android SDK/设备的本机不能证明 APK 运行时增益；不得把理论触发次数当实测结果。

## 后续按收益与风险推进（尚未实施）

1. **P0：关注列表的并发峰值和重复整表请求。** `bili-api/.../UserRepository.getFollowedUsers` 首取一页后对其余全部页同时 `async`；`UserViewModel.updateUserInfo` 在请求完成后才设置更新状态，首页两个 effect 可同时下载整表。先将同用户更新合并为一个 in-flight 请求；只在 Restricted 变体需要过滤名单时主动抓取；将分页并发限制为固定窗口，并对账号切换/关注变动明确失效。验收：大关注数时在途页数有上界、首次登录只发一组请求、名单切账号后不串号；量测请求峰值/首页耗时。**风险：**缓存失效与列表实时性；先以请求计数和账号切换场景验证，再引入跨页面复用。
2. **P1：TV 后台停止无意义轮询。** `BvPlayer` 在组件未销毁时继续更新位置和时钟，即使 Activity 已 `onPause`。按生命周期的可见状态停止轮询，恢复时先立即采样一次；保留前台暂停时的 seek/buffer 刷新。验收：后台 30 秒 tick 数为零，返回即看到正确进度，PiP/多窗口与前台暂停无回归。**风险：**不可简单以 `isPlaying` 关闭轮询。
3. **P1：搜索输入合并与响应顺序。** `SearchInputScreen` 每个关键词变化触发 ViewModel 新网络 job；旧 job 不随输入变化取消。ViewModel 按当前 query debounce 200–300 ms、取消旧请求，提交结果前核对 query。验收：快速键入 5 字仅最后关键词发请求，慢速输入仍获得建议，旧响应不能覆盖新结果。**风险：**建议出现有小幅延迟；空关键词行为保持原样。
4. **P1：仅历史刷新只取历史。** `VideoDetailViewModel.updateHistory` 现在通过 `getVideoDetail` 重新拉详情、收藏状态和 more-info，仅使用 history。Web 路径取已有 CID 调 `getVideoMoreInfo`，App 路径保留原接口直至确认对等数据。验收：播放器返回时 Web 请求数 3→1，`lastPlayedCid`/进度与多 P 视频完全一致。**风险：**CID 对应分 P 错位。
5. **P1：字幕 HTTP client 复用。** `VideoPlayerV3ViewModel.loadSubtitle` 每次新建 `HttpClient(OkHttp)` 且未关闭。按 ViewModel 或应用生命周期复用专用字幕客户端并在结束时关闭，不混用带 B 站 Cookie 的客户端。验收：重复切字幕不增加独立连接池/线程，响应内容和首屏延迟无回归。**风险：**字幕 URL 属于不同域，Header/TLS 策略须保持。
6. **P2：前台大列表与图像。** `BottomSubtitle` 每 100 ms 对全部 cue `find`，先用长字幕 trace 确认；若明显，加载时建立索引并保留重叠 cue 的原始顺序优先级。`VideoInfoScreen` 模糊背景改用受约束的 Coil 图像尺寸前须比对截图/峰值 Bitmap；TV lazy 列表先给排序/筛选结果稳定唯一 key，不随意缩小可缩放原图。验收：字幕边界/seek 回退完全等价，裁剪视觉不变，长列表焦点保持。
7. **P2：构建输出和缓存。** `app/build.gradle.kts` 同时构建四个 ABI split 与 universal；仅在明确只发布 universal 的 CI job 中用显式构建属性关闭额外 splits，保持本地/分发矩阵。给缺失 `setup-gradle` 的工作流按已有 alpha 工作流模式加缓存；配置缓存、`api`→`implementation` 及过滤 12 种变体仅在兼容性验证后逐项处理。验收：APK 输出矩阵符合各 job 合约，冷/热 `--profile` 比较 packaging 与总构建时长，缓存命中有记录。**风险：**不能为提速删掉受限版或依赖者需要的 ABI 包。

## 评审→修复门禁

每轮先确认具体热路径和用户可见边界，再按文件分片修改；对改动做独立评审，任何有依据的 P0/P1 问题先修复再量测。与原提交比较时必须固定 `libs` 子模块提交、JDK、SDK、设备与输入。若测量无明显收益或行为不等价，回退该单项优化；不将未运行的场景或计划中的收益写成已验证结果。

## 本轮检查记录

- 独立评审发现推荐页的 `beforeAppendData { clearData() }` 会中途清除 `loading`，补页可能与自动加载并发；已改为由批量加载独占状态。复审又发现 TV 手动刷新可能被并发守卫丢弃；已让手动刷新等待当前加载结束，再清单并从首页重载。再次复审未发现该路径新增的可操作问题。
- 使用现有 Gradle 发行包附带的 Kotlin 编译器与 coroutines jar，配合临时依赖替身编译**真实** `RecommendViewModel.kt`，执行并通过四种 JVM 冒烟场景：失败页只调用一次、Restricted 成功空页继续前进、重叠普通加载被忽略、刷新等待当前加载后重新取首页。替身与产物均未加入仓库。
- `git diff --check` 检查补丁格式。没有安装 Android SDK、没有连接的设备，也没有可供项目 Gradle 构建使用的 JDK 21；未运行 APK 编译、TV 界面/播放器实机测试或性能 profiler。因此缩略图帧耗时、主线程 jank、CPU/内存收益尚待按上文设备方案验证。

## 第二轮：整体程序路径已实施

| 范围 | 改动 | 直接成本 | 验收边界 |
| --- | --- | --- | --- |
| 启动/账号 | TV 首页移除重复的 `updateUserInfo()` 启动调用；登录状态 effect 仍负责初始已登录和登录切换。 | 已登录冷启动不再从两个 effect 同时启动资料/关注刷新。登录流程中的 `updateAvatar()` 仍可能有独立资料请求，不能把总请求数简单归零。 | 未登录、已登录、登录后、退出后重进；账号切换不能复用旧账号名单。 |
| 关注网络 | Web/App 关注分页改为每批最多 4 页，并按批次顺序合并。 | 将剩余页的无界 `async` 数量限制为固定窗口，避免大关注数账户瞬时创建大量任务/请求；不截断数据。 | 所有页完整、页序稳定、任一页失败仍传播；大账号请求峰值需设备/网络计数确认。 |
| 搜索建议 | 查询快照 + 250 ms debounce + 取消旧 Job + latest-wins。 | 快速输入不再每个字符都发建议请求，也不让旧响应覆盖新查询。 | 快速五字符、慢速逐字输入、清空关键词、倒序响应；建议列表只能在 Main 更新。 |
| 搜索图片 | 搜索行共享进程级 GIF-capable `ImageLoader`；无图标行不再创建 painter/request。 | 避免每个搜索行创建 loader；无图标热搜/历史行跳过图片请求对象和解码路径。 | Android P+ 与旧版本 GIF 解码、热搜/建议/历史焦点和点击行为保持。 |
| 字幕网络 | 播放 ViewModel 复用专用 OkHttp Ktor client，并在 `onCleared` 关闭。 | 切换字幕不再重复创建连接池/客户端。 | 不共享 B 站认证客户端；响应内容和 ViewModel 生命周期不变。旧字幕响应覆盖竞态仍列为后续独立修复。 |
| CI 构建 | 手动 Alpha、Feature、Release 工作流加入已有 `setup-gradle@v3`。 | 跨独立 runner 复用 Gradle 用户目录缓存，减少重复下载/解析；不等同于 task-output 或 configuration cache。 | 保持构建目标、产物和密钥步骤不变；连续两次运行比较 cache hit 与 wall time。 |

第二轮的运行时改动已通过独立评审；未发现账号、分页、查询响应顺序、Compose 线程或资源生命周期回归。`actionlint` 和 Ruby YAML 解析均通过，`git diff --check` 通过。项目 Gradle 检查在本机因 JDK 26 与当前 Kotlin/IntelliJ JavaVersion 解析不兼容，在配置阶段以 `IllegalArgumentException: 26.0.2` 失败；因此没有声称 API 模块或 APK 编译通过。当前仍没有 Android SDK 和连接设备，帧耗时、内存、网络峰值和缓存命中收益均待实机/CI 量测。

补充验证：使用临时依赖替身编译**真实** `SearchInputViewModel.kt`，四个 JVM 场景通过：快速 `a→ab→abc` 只发布 `abc`、旧在途请求被取消且不会发布、重复关键词的旧请求被取消、空关键词仍请求并发布。使用临时替身编译**真实** `bili-api UserRepository.kt`，Web/App 各以 12 页、600 用户验证：结果完整且按页序合并，乱序返回时在途请求最多 4 个，页 1/7/11 失败均正确传播且不会启动后续窗口。临时源码替身、类文件和下载物均已清理，未改仓库。
