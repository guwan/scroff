# Windows 客户端「共享内核 + 双瘦壳」重构实施计划

## 背景与目标

`windows/` 下现有两个 WPF 客户端，业务逻辑语义重复约 85–90%，靠手工复制同步，已出现行为漂移：

| 漂移点 | 现代版 Scroff | Win7 版 |
|---|---|---|
| 新建任务默认时间 | 当前时间 | 固定 07:50 |
| 列表「启用」开关 | XAML 硬编码灰 + 约 110 行可视树遍历同步 | DataTrigger 绑定（更干净） |
| CancelEdit | 不重置 | 重置时间/单选 |
| 死代码 | 未使用的 `RepeatDays` | 101 行未引用的 TimePickerDialog |
| 版本号维护 | csproj 一处 | csproj + AssemblyInfo 两处 |

Win7 为**主力机型且维护期 ≥ 1 年**，决定采用「单仓库 + 一个多目标共享内核 + 两个瘦启动壳」，永久消除双份维护成本，同时**保持两个 exe 的产物形态、部署方式、版本后缀完全不变**。

## 仓库调研结论

- 两个工程目前零 `ProjectReference`、无共享项目（.shproj）、无 `Directory.Build.*`，并列在 `scroff.sln`。
- 现代版：SDK 风格 csproj，`net8.0-windows`，C# 12，`System.Text.Json`，CommunityToolkit.Mvvm 8.4 源生成器。
- Win7 版：经典非 SDK csproj，.NET Framework 4.8，x86，锁 C# 7.3，Newtonsoft.Json 13.0.3，手写 INPC/RelayCommand。
- 工作区干净，位于 `master`，最新提交 `9a42790`，可安全开分支重构。
- 真正「有意分叉」的业务代码只有：
  1. `ScreenControlService`：Win7 广播不可靠，需 `PostMessage` + `EnumWindows` 逐窗口兜底 + Scroll Lock 唤醒（约 60 行净增）；现代版单次 `SendMessage` 广播 + Shift 唤醒。
  2. `StorageService`：JSON 库不同 + Win7 独有旧时间字段迁移（约 50 行）。
- 关键可行性事实（已核实）：
  - SDK 风格工程可直接 target `net48`，且编译器与 TFM 解耦——net48 也能用 C# 12 语法，无需再锁 7.3。
  - CommunityToolkit.Mvvm 8.x 面向 .NET Standard 2.0，net48 可直接用源生成器。
  - Newtonsoft.Json 13.0.3 在 net8 / net48 均可用。
  - 多目标类库可开启 `UseWPF` + `UseWindowsForms`，编译为各 TFM 对应程序集；net48 壳以 x86 进程可正常加载 MSIL 类库。

## 目标工程结构

```
windows/
├── Scroff.Core/                 # 新增：多目标类库（共享内核）
│   ├── Scroff.Core.csproj       # TargetFrameworks=net8.0-windows;net48，UseWPF+UseWindowsForms
│   ├── Assets/scroff.ico, screen.svg
│   ├── Services/                # 7 个服务（ScreenControl 用条件编译分叉）
│   ├── Converters/
│   ├── ViewModels/MainViewModel.cs   # 统一 CommunityToolkit 源生成器
│   └── Views/MainWindow.xaml(.cs)    # 阶段4：尝试单一共享 XAML
├── Scroff.App/                  # 由现 Scroff/ 改造：net8 瘦壳
│   └── 仅 App.xaml(.cs) + csproj + 图标，输出 Scroff.exe（1.0.x-win10）
├── Scroff.Win7/                 # 由现 win7/ 改造：net48 SDK 风格瘦壳，x86
│   └── 仅 App.xaml(.cs) + csproj，输出 Scroff.exe（1.0.x-win7）
├── IconBuilder/                 # 不动
└── scroff.sln                   # 三个项目：Core + 两个壳（壳依赖 Core）
```

- 统一命名空间为 `Scroff`（含 net48 壳），消除 `Scroff.Win7` 前缀造成的无谓 diff。
- JSON 统一为 **Newtonsoft.Json 13.0.3**（net48 已用且依赖 JArray 迁移，net8 同样支持，改动最小、风险最低）。
- MVVM 统一为 **CommunityToolkit.Mvvm 源生成器**，删除 Win7 手写 INPC/RelayCommand 样板。

## 实施步骤（每阶段结束均须两个 TFM 编译通过，可独立提交/回退）

### 阶段 0：安全网
1. 新建分支 `refactor/wpf-shared-core`（不直接在 master 上动）。
2. 记录当前两个 exe 的构建命令作为回归基线。

### 阶段 1：搭内核骨架，迁入「零框架分歧」代码
1. 新建 `Scroff.Core/Scroff.Core.csproj`，多目标 `net8.0-windows;net48`，开 `UseWPF`+`UseWindowsForms`，引用 CommunityToolkit.Mvvm、Newtonsoft.Json；LangVersion  latest。
2. 迁入并统一命名空间/语法（升级到现代 C#）：`TrayService`、`AutoStartService`（`Environment.ProcessPath` 用条件编译/兼容写法）、`HistoryEntry`、`NetworkMonitorService`、`Converters`、公共枚举 `ExecutionResult/ScheduleAction`。
3. 两个壳改为引用 Core，移除各自重复文件；先保证编译通过（暂不迁 Storage/Scheduler/VM/ScreenControl，壳内保留旧副本直到对应阶段）。
   - 注意：此阶段壳与 Core 暂存重复类型时，用「迁一个、两边删一个」的小步方式避免类型冲突。

### 阶段 2：统一数据与调度
1. 合并 `SchedulerService`（调度逻辑 72% 相同）。统一任务时间模型为 `Hour` + `Minute`（语义直观，且 Win7 迁移逻辑已存在）。
2. 合并 `StorageService` 到 Core，统一 Newtonsoft：
   - 反序列化 DTO 同时兼容三种历史文件：现代版 `Time`(TimeSpan 字符串)、Win7 `Hour/Minute`、更旧的 `"Time":"HH:mm:ss"`；读取后归一，写出统一为 `Hour/Minute`。
   - 保留 Win7 的旧字段迁移与 5 次重试/文件锁/500 条上限/.initialized 逻辑。
3. 编译 + 用两份旧 settings.json 样本验证读取兼容（手工构造样本，不读真实隐私数据）。

### 阶段 3：合并屏幕控制（唯一真分叉）
1. 在 Core 内以单一 `ScreenControlService` + 条件编译（`#if NET48`）承载两套 P/Invoke 与唤醒/兜底策略，或拆 `ScreenControlService.Net48.cs` / `.Net8.cs` 两个按 TFM 编译的 partial 文件（二选一，实施时取更清晰者）。
2. 保留各自经实测的行为：net48 = PostMessage 广播 + EnumWindows 兜底 + Scroll Lock；net8 = SendMessage 广播 + Shift。

### 阶段 4：统一 ViewModel 与 XAML
1. 合并 `MainViewModel` 到 Core，统一源生成器写法；对齐漂移行为（采用更合理者并在提交说明列出：新任务默认时间、CancelEdit 语义——以现代版「当前时间/不重置」或与你确认后的口径为准）。
2. 尝试将 `MainWindow.xaml` 作为单一共享 Page 放入 Core：采用 Win7 的 DataTrigger 绑定方案，删除现代版约 110 行可视树 hack；阴影效果 net48 支持故保留；副标题/版本改为绑定程序集 `InformationalVersion`；图标用 `pack://application:,,,/Scroff.Core;component/...` 并在两个 TFM 验证。
3. **退路**：若多目标类库 XAML / pack URI 在 net48 出现难解问题，则两个壳各自保留一份薄 `MainWindow.xaml`（绑定同一个共享 ViewModel），仍达成「逻辑单一来源」，仅 UI 声明保留两份。

### 阶段 5：收尾与验证
1. Win7 老式 csproj 转 SDK 风格、保留 x86；删除手写 AssemblyInfo（改由 csproj 统一版本号），删除 TimePickerDialog、`RepeatDays` 等死代码。
2. 两个壳 `App.xaml(.cs)` 仅保留启动/托盘装配/崩溃日志，统一差异（net48 保留 InnerException 链日志，合入现代版）。
3. 更新 `scroff.sln`：Core + 两个壳及依赖关系；移除/归位旧目录。
4. 全量构建两个 exe，核对：AssemblyName 仍为 `Scroff`、版本后缀 `-win10`/`-win7`、图标正确。

## 受影响文件 / 模块

- 新增：`windows/Scroff.Core/`（csproj + 迁入的 Services/Converters/ViewModels/Assets，可能含 Views）。
- 改造：`windows/Scroff/`（→ 瘦壳，仅 App 启动项 + csproj）、`windows/win7/`（→ SDK 风格 net48 瘦壳）。
- 修改：`windows/scroff.sln`、可能新增 `windows/Directory.Build.props`（统一 LangVersion/版本等）。
- 不动：`windows/IconBuilder/`、Java 服务端任何代码。

## 依赖与注意事项

- net48 多目标 + WPF + XAML 的工具链需 VS2022 17.x / 较新 .NET SDK；构建以 `dotnet build` 与 VS 双重确认。
- 源生成器（CommunityToolkit）在 net48 TFM 下由 Roslyn 编译期处理，运行时仅依赖 netstandard2.0 程序集，需确认发布目录含 `CommunityToolkit.Mvvm.dll`。
- net48 壳固定 x86；Core 类库保持 MSIL/AnyCPU，由壳决定进程位数。
- 旧用户 settings.json 的向前兼容是最高优先级，绝不能因模型统一导致老机器配置丢失或任务失效。

## 验证

- 每个阶段：`dotnet build` 同时产出 net8 与 net48 程序集，零错误（警告尽量清理）。
- 阶段2：用三类历史 settings 样本验证读取归一与回写。
- 阶段5：
  - net8 壳在 Win10/11 运行：开关机、定时、托盘最小化/退出、开机自启、历史记录。
  - net48 壳在 **真实 Win7** 运行：重点回归屏幕开关/唤醒（EnumWindows 兜底）、旧配置迁移、托盘、定时。
  - 核对两个 exe 名称、版本号、图标与重构前一致。

## 风险与对策

- **风险：多目标类库共享 XAML 在 net48 有兼容坑** → 阶段4 设有退路（壳各留薄 XAML，共享 ViewModel），不阻塞主收益。
- **风险：旧配置反序列化不兼容导致任务丢失** → 阶段2 用容错 DTO 兼容三版格式并样本测试，先读后写、保留迁移逻辑。
- **风险：大重构一次性难审** → 分 5 阶段、每阶段独立可编译提交、专用分支，可逐阶段 review/回退。
- **风险：ScreenControl 行为在真实硬件变化** → 两套经实测策略原样保留，仅做工程归并，不改唤醒/兜底时序；Win7 真机回归。
- **风险：C# 12 语法在 net48 运行时不支持** → 语法由编译器降级为 IL，net48 可运行；仅编译期可空注解无运行时依赖，构建验证把关。
