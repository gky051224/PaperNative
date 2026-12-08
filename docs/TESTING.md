# 测试记录与真机验收

## 环境与范围

2026-12-07，Windows 11，JDK 21.0.9，Gradle 8.13，AGP 8.12.3，Kotlin 2.2.21；compile/target API 35。Android 14 / API 34 Pixel_7 模拟器，1600×1000、200 dpi；另实际切到 600×1000 检查窄窗口菜单。不是联想真机，也不是完整多 API 测试矩阵。

当前版本 `0.3.0-alpha03`（versionCode 3），包名保持 `org.papernative.notes`。沿用数据库 schema2、显式 v1→v2 迁移和 .paper v1/v2 兼容，不使用破坏性 fallback。测试只证明记录的条件，不构成零 bug 保证。

## alpha03 最终回归与 APK

执行命令：

```powershell
.\gradlew.bat :core:document:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:connectedDebugAndroidTest --offline --no-daemon
```

最终命令退出码 0，BUILD SUCCESSFUL。核对 XML：**81 项核心 JVM 测试（20 归档 + 16 原有核心 + 18 连续视口 + 27 几何），23 项设备测试，均为 0 失败/错误/跳过。** 核心测试在此前 alpha03 构建执行通过，最后一次命令复用 UP-TO-DATE 结果；设备测试本次实际执行。`:app:testDebugUnitTest` 为 NO-SOURCE，没有额外 app JVM 用例。

lint：**0 错误、36 警告**，未隐藏，包括依赖/target 版本、平台 ExifInterface、绘制分配、资源和 KTX 建议。kapt 另提示未识别 room.schemaLocation/kapt.kotlin.generated 选项。模拟器控制台报告认证警告，但 ADB 连接及全部 23 项设备测试成功完成。

APK：`app/build/outputs/apk/debug/app-debug.apk`；`0.3.0-alpha03` / code 3；**17,230,342 bytes**。

SHA-256：`096FCCF618B106DD9DA3E7121FA458C09FD0E130CEE7036E255766A669E8FF59`。

`apksigner verify` 通过；debug 证书 SHA-256：`98f75ce9874a21b91384bc2fac09a9eccb6fd8345d6f126c28e3c239bd3d2024`，与 alpha02 相同。最终 APK 已 `adb install -r` 覆盖安装成功；未在本轮做旧 alpha02 APK→alpha03 的完整安装升级场景，也未连接/安装到联想平板。正式发布仍需要稳定发布签名。

报告位置：
- `core/document/build/test-results/test/`
- `app/build/outputs/androidTest-results/connected/debug/`
- `app/build/reports/lint-results-debug.html`

## alpha03 新增自动化覆盖

- `DocumentViewportTest`：纵向页排布、页间距命中排除、可见区、空文档、2000 页几何、平移边界、缩放焦点、resize 锚点/相同尺寸 no-op、跳页和适配。2000 页几何不等于实际 2000 页资源压力测试。
- `NotebookCanvasTest`：持久多页原生视图、保存状态重绑不改变计数/视口/像素、A/B 页局部坐标与提交归属、图片之上新笔迹的临时/正式层级一致、零压力重复 UP 不改变既有尾部；真正的最后移动即使 UP 压力为零也保留，不凭距离阈值截掉快速书写末端。
- `AttachedEditorTest`：真实 MainActivity/Compose/ViewRoot，实际窗口 PixelCopy。延迟生产保存管线，比较 MOVE、UP 待保存、保存完成三个采样时点的已建立笔迹区域像素；断言存在真实墨迹、同一原生 View、缩放/偏移不变、保存完成不增加内容绑定。不是高速摄影/所有中间帧验证，不能替代联想硬件测试。
- `ContinuousSessionTest`：三个模板首张与新增页继承、离本重开；A 页延迟保存时选择/加载/编辑 B 页、全局 FIFO 与每页命令/revision；失败暂停编辑但允许换页，恢复副本包含所有脏页，重试与数据库命令幂等。使用隔离命名样本，不清空已有数据库。
- 保留已有 schema1 真实迁移、PNS1/PNS2、长划分组、局部擦除、套索、PDF 映射、附件备份/恢复及生产 PDF 输出回归。

## alpha03 实际界面操作

最终 APK 安装后，通过真实应用界面与系统文件选择器操作，并查看截图：

1. 分别从新建对话框选择 Grid / Blank / Ruled 创建笔记；确认模板预览和选中态。方格本添加到三页，侧栏跳第一页，单指上滑后同屏显示第一页底部、页间距和第二页顶部，不再是切换单页 View。
2. 第一页插入 PageOne，第二页插入 PageTwo；通过 Android stylus 输入在第二页画线，截图确认文字、笔迹及方格背景。侧栏跳页和“适合页面”可操作。
3. 系统保存器导出 notebook.paper.zip 与 annotated.pdf。独立 pypdf 读取实际导出 PDF 为 3 页，逐页文字为 PageOne / PageTwo / 空，未串页。
4. 通过系统选择器恢复该 .paper 为新本，成功提示后 force-stop、冷启动重新打开恢复本；截图确认两个页面的文字及第二页线条仍在，方格模板保留。系统按 ZIP MIME 添加 .zip 后缀，首次拉取未带后缀路径失败，核对实际文件名后成功读取；不是备份导出失败。
5. 切换为 600×1000 窄窗口，实际展开“更多操作”；重命名、备份、PDF、设置均可见，标题和单行保存状态没有被固定的五个图标挤没。该截图还同屏显示恢复本的两页内容。

本轮实际界面检查不包含最终包的完整图片/套索/PDF 多选手工矩阵；这些保留自动设备回归及 alpha02 历史手工记录，不能当作本轮全部重做。

## alpha02 历史验证

alpha02 曾完成 63 项核心 JVM、16 项设备测试，0 失败/错误/跳过；lint 0 错误/36 警告。真实 SAF 一次选择 LessonA/LessonB/Broken 三份 PDF，2 成功/1 明确失败；PDF 上插入文字和 PNG，导出 PDF/.paper、恢复新本，文件夹移动、强停重开和套索移动/缩放均实际检查。独立 pypdf 核对导出页数/新增文字。

该阶段测试发现并修复来源无 DISPLAY_NAME 时的命名回退、通配图片 MIME 导致备份拒绝、套索移动后选中对象坐标过期。alpha03 保留这些回归。原 alpha01 曾通过 16 核心/6 设备测试，并修复画布越界覆盖工具栏。

## 尚未验证，不能宣称通过

- 联想 Pad Pro 13 原装笔真实抬笔闪烁、压感/延迟/倾角/按键、笔尾上报、掌触及 30 分钟连续书写。合成 MotionEvent、ADB stylus 和模拟器 PixelCopy 均不能替代硬件测试。
- API 26 和最新系统，完整分屏/旋转/中文大字号/TalkBack/深色模式矩阵；本次只有英文常规字号与窄窗口手工检查。
- 全部多指增减/笔掌交替、跨边界长划、高亮长分段在真实硬件上的连续帧矩阵；现有测试仅覆盖指定情形。
- 百页资源快速滚动、位图/文件描述符峰值、过期解码与取消竞态压力测试；48 MiB 是已计入位图分配预算，不是进程总内存硬上限。千笔密集页性能未验证。
- 真实磁盘耗尽/断电/进程强杀的所有保存与导入阶段；当前自动失败用受控注入，手工强停发生在已保存后。
- 所有云盘提供者、权限失效、加密/恶意/超大 PDF，以及完整自动 UI 全流程。模板备份/强停手工检查只做方格，三个模板的离本重开有自动测试。
- GitHub Actions、完整 alpha02 安装升级、发布签名及正式商店发行。本轮未创建或推送仓库。
- 识别/内容搜索、WebDAV、AndroidX Ink 未实现，不适用“已测试”声明。

## 联想真机验收清单

1. **先在旧版导出重要 .paper 备份**，然后直接覆盖安装新 APK。勿卸载或清数据；安装不兼容时不要通过删除旧应用解决。
2. 记录 Android/ZUI 与原装笔型号。用测试笔记检查快速短划、长划、图片上方新笔划的抬笔；确认刚写笔迹不短暂消失，保存完成不改变视口。
3. 连写一行后用笔尾横擦中间，只应擦接触范围；撤销恢复。快速翻回笔尖应恢复工具，图片/文本/PDF 背景不被擦掉。
4. 检查手掌先落/后落、笔离开仍有掌触；默认单指连续滚页，双指缩放；开启手指书写/套索后改用两指浏览，手指加入/离开不突然跳页。
5. 三个模板分别创建并新增页，确认继承；PDF 后新增页应为白纸。三页上下滚动同屏两页，跨页书写、逐页撤销/重做，保存中也可浏览已加载页。
6. 多选至少三份 PDF，可混坏文件；成功项独立成册。图片/文字/套索编辑后等待已保存，强停重开，核对背景、笔迹与对象。
7. 导出 .paper 恢复新本与 PDF，逐页核对；PDF 背景栅格化且固定比例，不能当作原结构 PDF 或脱敏文件。
8. 连续写至少 30 分钟、反复滚页，记录卡顿/内存/发热。Saved 只表示排队命令已提交，未提交或正在书写内容在断电时可能丢失。
9. 备份另存到设备以外。备份未加密，包含原 PDF/图片附件，不应视为脱敏文件。
