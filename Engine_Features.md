# 引擎功能清单（Engine Features）

> 版本：v0.1（2026-10-14 建档）
> 定位：按模块分级盘点每个功能的**完成状态**与**验收状态**。`doc/Engine_Roadmap.md` 叙阶段沿革（何时做、为何做），本文按模块点名现状（有什么、验没验）——待验收挂账与后置项一眼可扫。
> 维护纪律：功能落地、验收翻状态时同步更新本文（与红线 12「文档先行」同一收口动作）；本表只记结论与日期，拍板细节、坑点归各设计档。
>
> 图例：
> - **完成状态**：✅ 完成 ｜ 🔄 部分（注明缺口）｜ ⬜ 未做/后置（注明归期或拍板）
> - **验收状态**：✅ 已验收（附方式+日期：单测 / 用户实测 / 三端实测）｜ ⏳ 待验收（已落地未实测）｜ —（随消费方链路验收/支撑设施，无独立验收面）

---

## 1. javelin-rhi —— Vulkan 渲染后端

> 设计档：`doc/RHI_Design.md` 及分卷一~四；进度档：`doc/RHI_Implementation_Progress.md`；排障：`doc/Vulkan_Pitfalls.md`

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| Instance / Device / Swapchain / FrameLoop 基础设施 | ✅ | ✅ 六阶段各 Demo 用户实测，MultiCameraDemo 终验（2026-09-25 关账） |
| Uniform 通道（UBO1 共享缓冲+动态偏移 / push constants） | ✅ | ✅ 随渲染 Demo |
| RenderGraph / Attachment / 多相机 RenderView | ✅ | ✅ MultiCameraDemo（分屏/透明排序/resize） |
| PSO / PipelineCache / SPIR-V 加载 | ✅ | ✅ 随渲染 Demo |
| 呈现模式（FIFO / MAILBOX=vsync 语义） | ✅ | ✅ 用户实测（2026-10-06/07 帧节奏排查关账） |
| MSAA resolve attachment（能力查询 / 深度不 resolve）——**RHI 设施保留休眠（2026-11-13 引擎侧 MSAA 移除后无调用者）** | ✅ | ✅ 用户实测（2026-10-06；现无消费方） |
| resize 重建 + 显存手动 dispose 优先（Cleaner 仅兜底） | ✅ | ✅ 用户实测（2026-10-09 OOM 修复验收） |
| Cleaner 统一延迟销毁（Registration 合一：手动 dispose 与 Cleaner 兜底共用两帧队列、废除句柄登记；device.dispose 前 flush；compute 内部 layout 补注册，Vulkan_Pitfalls #26） | ✅（2026-10-30） | ✅ 用户实测（2026-10-30，resize/热刷回归 + F3 存活计数） |
| Buffer staging（deviceLocal 上传） | ⬜ 后置 | — |
| 描述符池环形 | ⬜ 后置 | — |
| backbuffer 句柄入 structureHash | ⬜ 后置 | — |
| R32Uint 拾取附件 + 图像读回 | ✅（2026-10-23，Engine_Picking_Design v0.1：TextureReadbackRing 环 + copyImageToBuffer/Buffer.read/Fence.isSignaled/RHIClearUintColor/Format.bytesPerPixel） | ✅ 用户实测（2026-10-23，随拾取全链） |
| **SSBO + compute 全链**（三期批次①，2026-10-31 落地：compute 管线布局装配补齐（原空壳——setLayouts+pushConstantRange，stage=COMPUTE）/ pushConstants stageFlags 按 bindPoint 分流 / **Buffer 进图同步**——PassDef addBufferRead/Write + 依赖推导 + structureHash + VkBufferMemoryBarrier 屏障计划（通用资源面，非光照特化）/ DescriptorUpdate.storageBuffer VK_WHOLE_SIZE 修正+offset/range 重载 / 删 VulkanPipelineLayout+createPipelineLayout 死代码；SSBO 描述符链/dispatch/compute 进图骨架为 RHI 实装期既有） | ✅（2026-10-31） | ✅ 用户实测（2026-10-31，ComputeSsboTest 全环——双段 compute 链+图形读+读回 65536 元素逐比对通过 + ComputeShaderImporterTest 绿；排障两条入 Vulkan_Pitfalls #27/#28） |
| **纹理种类底座（3D 纹理 / 2D 纹理数组 / storage image 写口）**（⑥ P4-05 / P4-17 前置，2026-11-16 落码：`TextureType.TYPE_2D_ARRAY` + `TextureDesc.validateShape`（3D ⇒ arrayLayers=1、CUBE 六面正方形等）+ `texture3D`/`texture2DArray` 便捷构造 + `VulkanTexture` 2D 数组 image/view 映射 + `TextureRegion.whole3D`/`whole2DArray` + `VulkanDevice.uploadRegionOf` 按种类取上传区域（原来 3D/数组只拷 1 层）+ `DescriptorUpdate.storageTexture`（compute 写纹理唯一入口，STORAGE_IMAGE + 恒 GENERAL）+ **跨帧布局记忆 RHI-13**（布局状态随资源持有：`VulkanTexture.layout` 跨帧沿用、`pipelineBarrier` 以真实布局为准并回写、`LayoutTracker` 退役删除——跨帧持久纹理不再每帧被声明 UNDEFINED）；**验证件 `TextureTypesTest`**：compute `image3D` 写 16³ R8 + `sampler3D` 采样 + `copyImageToBuffer(whole3D)` 逐体素比对 / 2D 数组上传逐字节比对；设计 `RHI_Texture_Types_Design.md` v0.3） | ✅（2026-11-16 落码） | ✅ 用户实机（2026-11-18：`TextureTypesTest` 两条读回全一致 + 3D 采样 XOR 图案；编辑器常规画面与 TAA 零差异、`[VVL]` 零 ERROR；`ComputeSsboTest`/`CubemapTest` 回归正常；`TextureDescShapeTest` 6 用例；口径 `doc/RHI_Texture_Types_Design.md` v0.3 §5.1） |
| 校验层 + DebugUtilsMessenger 回调（dbg-1，2026-11-12 落地：`JavelinSetting.engineDebug` 默认 false（2026-11-21 由 true 改拍，排障用 `--debug=true` 打开）、启动期消费、`--debug=true\|false` 经 `LaunchArgs` 命令行覆盖；`VulkanInstance` 无 `VK_LAYER_KHRONOS_validation` 即 fail-fast 不启动；消息 WARNING/ERROR × VALIDATION/GENERAL/PERFORMANCE 路由 logback `[VVL]` 前缀；Engine_DebugTools_Plan §2） | ✅（2026-11-12） | ✅ 用户实测（2026-11-12，启动正常、`logs/error/error.log` 零 ERROR；「违约现形」能力同日实证——首跑即刷出五连报并据以定位坑 #37/#38） |

## 2. javelin-core —— 引擎核心

### 2.1 基础设施（serialize / reflective / settings / obj）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| 二进制序列化（Capsule / BinaryImporter / write-read 契约、共享引用保真；**大数组 IO = 缓冲流 + byte[] 批量读写**） | ✅ | ✅ 单测 + .scene 往返用户实测（2026-10-04）；大数组 IO 修复用户实测（2026-11-07——天空盒 6.29MB 加载 5448ms→3ms，Pitfalls #33） |
| 反射体系（@Reflective + 注册器，Class.forName 显式化、零注解扫描） | ✅ | — 随序列化 / AOT 链验收 |
| 设置系统（`JavelinSetting`，落 `Game/javelinSettings.settings`；**2026-11-15 六域化**：图形 / 窗口 / 图层 / 标签 / 场景 / 引擎调试，各域一律嵌套对象、旧档平铺根键的兼容读取退役） | ✅ | ✅ 用户实测（2026-10-06/07 vsync/maxFps 关账；六域化随设置窗批次 2026-11-15 验收） |
| ObjectId / ObjectCache 对象身份与引用缓存 | ✅ | — 随序列化 / 桥链 |

### 2.2 场景系统（scene）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| Node / Component / Transform / GameScene 组件模型 | ✅ | ✅ GameSceneTest 单测（一期） |
| Layer / Tag / LayerMask 数据模型 | ✅ | ✅ 单测 + Inspector 头部编辑（2026-10-11）；**2026-11-15 重构**：注册表单点 `LayerAndTagManger`（引擎构造期投影、设置窗改动即时刷新），Tag 只增删不改名、`Untagged` 内建不可删、删标签同时从场景节点摘引用；`Layer.COUNT`(31) 单点 + `of` 越界/未注册抛错（`LayerAndTagMangerTest`） |
| 生命周期帧驱动状态机 | ✅ | ✅ 用户实测（2026-10-04） |
| .scene 文本序列化 + 保存/重载（含内嵌材质） | ✅ | ✅ 用户实测（2026-10-04 建树→保存→重启还原） |
| 渲染激活过滤 isActiveInHierarchy（Unity 口径，翻转即时注销） | ✅ | ✅ 随 Gizmo 显隐 / 编辑器日常 |
| Node.userData 运行态挂载（不入序列化） | ✅ | — 随 Gizmo 轴判别 |
| 场景级 raycast（Collider 注册表查询，L1——Physics 静态门面 + RaycastHit + Scene.getColliders 投影） | ✅（2026-10-28） | ✅ 单测全绿（2026-10-30，PhysicsTest 14 用例；Engine_Collision_Design §10） |
| **灯族组件（子类化拍板 2026-10-31）+ lights 注册表 + getSun 主光自动裁决**（三期批次②，2026-10-31 落地：`Light` 抽象基类（color/intensity/castShadow）+ `DirectionalLight`/`PointLight`(+range)/`SpotLight`(+range+锥角)——每型只显自己的字段、**不支持切换类型**（Collider 族同构）+ .scene 通则序列化（type 不落盘=子类身份）+ 双语包键/light 图标；GameScene lights 分流与 read 重建；**getSun=最强激活方向光自动裁决（对齐 Unity 拍板，isMain 标志推翻删除）**，EditorScene 用户场景口径透传；**菜单解锁**——hierarchy.create.light 三命令（directional/point/spot），Editor_Menu_Design v0.19） | ✅（2026-10-31） | ✅ 用户实测（2026-10-31——菜单挂灯/检查器编辑/主光自动裁决/F3 灯数；单测全绿；随批排障:检查器 isX 字段命名撞闸门、@InsHeader 子类显式贴法契约立定） |
| **唯一性作用域 `@UniqueComponent`**（2026-11-08 落地：不写参数=每节点至多一个、`scene=true`=全场景至多一个（跨节点判）；拒绝在落表前——`Node.addComponent` 前置判 / `GameScene.attachSubtree` 整棵子树预检（含批内互比）/ `register` 末道兜底，失败不留半挂态、不静默去重；注解读取走处理器生成的 AOT 安全通道 `ReflectiveFactory.registerAnnotationValue`（core 禁 `getAnnotation`）；首例 `Environment`，Engine_Scene_Design §2.5） | ✅（2026-11-08） | ✅ 用户实机验收（2026-11-08——环境组件创建/节点检查器编辑/天空盒生效；随验 bug 修复：禁用环境组件即摘天空盒，Pitfalls #34）；单测 SceneComponentTest 未跑 |
| environment / sun | ✅ 组件 v0.1（2026-11-08：`Environment` = 挂节点上的普通组件（场景唯一），装天空盒；环境光升级归四期 GI 期）/ sun 解析已落见上行 | ✅ 用户实机验收（2026-11-08，同上） |

### 2.3 相机（render.Camera）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| 透视 / 正交投影（FOV 弧度制） | ✅ | ✅ CameraTest 单测 + Demo |
| cullingMask / viewportRect / depth 渲染排序 / per-camera 清屏 | ✅ | ✅ 多相机 Demo + 编辑器日常 |
| ClearFlags（SOLID_COLOR / DEPTH_ONLY / DONT_CLEAR / SKYBOX——默认 SKYBOX 对齐 Unity，文案「清屏模式」对齐 HDRP） | ✅ | ✅ 同上 + 批次⑤实机 |
| Camera.screenToRay（Unity ScreenPointToRay 口径、viewportRect 归一化；**简式尺寸自取=引擎静态实例渲染表面**，显式尺寸重载保留） | ✅（含 2026-10-28 简式） | ✅ CameraTest 单测（2026-10-06，显式重载；简式随运行验收） |
| 引擎壳鼠标射线 mouseRay（Input 鼠标坐标 + screenToRay 尺寸自取 = Unity Camera.main.ScreenPointToRay(Input.mousePosition) 形态；相机→射线→Physics.raycast 一行链） | ✅（2026-10-28） | ✅ 用户实测（2026-10-31，运行时） |
| ClearFlags Skybox 项（三期批次⑤，cubemap+纯视觉，Engine_Skybox_Design v0.5——**三步全部验收关账**：步骤一 RHI cubemap 底座 ✅ 2026-11-02（CUBE_COMPATIBLE 旗标 + textureCube 构造 + TextureRegion.layerCount/cubeFaces 六层整拷 + CubemapTest 读回比对通过；坑 Pitfalls #30）；步骤二 SkyboxPass ✅ 2026-11-02（ClearFlags.SKYBOX 枚举+i18n、SkyboxPass 覆盖制[skybox.vert/.frag 内置源+36顶点VB+z=w+LEqual/ZWrite Off]、管线 3.5 位、TestAssetManager、SkyboxDemo 五验收点；坑 Pitfalls #31）；步骤三资产面 ✅ 2026-11-07 用户实机全链——3a 数据面（CubemapImage 像素资产 + EquirectConverter[RGBE 解码 rgbe.c 原文口径 + 双线性转六面 u 公式 three.js 原文核对；纬度归一化排障修 Pitfalls #32] + CubemapImporter[.hdr/.pano] + 单测）+ 3b 场景接线（GameScene.skybox 场景级 Asset 引用首例 + RS 资产重载[所有权区分] + 桥身份门控推送）+ 3c 场景根行检查器（.scene 键 provider 首例 + skybox 行活实例直写）；**随验六连排障全修**（SKYBOX 默认值/清屏拖影撤 LOAD 赌注/sRGB 量化偏暗/vs 矩阵复合黑区/采样器 cubeLinear CLAMP_TO_EDGE 棱/转换器纬度归一化角部——Skybox 档 §1.3~§1.5）；cubemap 六面缩略面板后置。**v0.5（2026-11-08）：载体迁入 `Environment.skybox`（挂节点上的普通组件、全场景唯一），原 `GameScene.skybox` 字段与 `Scene.getSkybox()` 退役，桥改读 `scene.getEnvironment()`，编辑入口=节点检查器（`.scene` 检查器撤出环境）——旧 .scene 的 skybox 键不再读取**） | ✅ 全部（2026-11-02 步骤一/二 + 2026-11-07 步骤三用户实机：.hdr 拖入导入/场景根行换绑/视口即时换背景/转动无痕）；✅ 2026-11-08 载体迁移用户实机验收（环境节点/检查器编辑/禁用即摘——随验 bug 修复 Pitfalls #34） |
| main 相机语义消费（Scene.getMainCamera——Unity Camera.main 口径：首个激活 isMain，无则 null；mouseRay 首个消费方） | ✅（2026-10-28） | ✅ 单测全绿（2026-10-30，GameSceneTest） |

### 2.4 渲染系统与管线（render）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| RenderingSystem / FrameLoop / UBO1 帧环形收编 | ✅ | ✅ 一期 Demo（清屏出画面起） |
| RenderPass 有序列表 + AbstractForwardPass + 透明分桶 | ✅ | ✅ SceneRenderDemo 用户运行 |
| Mesh 子网格（SubMesh 区间列表 + setSubmeshes/getSubmeshCount + 上传校验 + 旧产物单子网格兼容，资产档 §2.9） | ✅（2026-10-29） | ✅ 单测全绿（2026-10-30，MeshSerializationTest 往返/边界） |
| RHI drawIndexed 三参扩展（firstIndex 范围绘制，参数序对齐 vkCmdDrawIndexed） | ✅（2026-10-29） | ✅ 用户实测（2026-10-30，随多子网格渲染实机） |
| MeshRenderer 多材质（materials 列表 i 位对应子网格 + 每 (renderer, 子网格) 一 RenderObject + 缺失位 DefaultMaterial 兜底（**语义变化：原 material null 不渲染作废**） + getMaterial/setMaterial 兼容门面 + 旧 .scene material 单键兼容，场景档 §5.1 v0.5） | ✅（2026-10-29） | ✅ 单测+用户实测（2026-10-30，SceneSerializationTest 往返/兼容 + 多材质渲染实机——**随验收修复文本列表 guid 硬编码 Asset.class 崩 + default.scene 手迁 5 处文本头**） |
| Material.surfaceType 面型裁决（分桶 + PSO 覆盖 Blend/ZWrite，方案 B，材质档 §4.1） | ✅ | ✅ 用户实测（2026-10-23） |
| RenderList Pass 名分桶严格制（passes map + RenderPass.shaderPassName + pipelineFor passName 维；GizmoPass 去身份过滤/去双画，材质档 §4.2） | ✅ | ✅ 用户实测（2026-10-23） |
| SceneRenderBridge pull 翻译（场景→RenderObject） | ✅ | ✅ 同上 |
| GizmoPass 末尾置顶（颜色 LOAD + 深度 CLEAR 两层深度语义） | ✅ | ✅ 随 Gizmo 链（2026-10-14 拖拽验收） |
| ~~MSAA 视口附件~~ **已移除（2026-11-13，用户拍板）**——`AntialiasingMode`/`JavelinSetting.antialiasing`/`msaaColorFor·msaaDepthFor`/`isMsaaPath`/各 Pass MSAA 分支与 3 处 resolve 调用点全删；RHI 多采样设施保留休眠；**AA 空窗至 TAA（P4-10）**，AA 路线 = TAA 取代 MSAA（P4-07 作废） | 🪦 已移除（2026-11-13） | 历史验收（2026-10-06 用户实测；原实装见管线档 §5.3） |
| **后处理链（四期第 1 项，2026-11-13 落地）——步骤一 HDR 切换点 + Tonemap / 步骤二 Bloom（独立开关）**：`RenderingSystem.lightingRtFor/postRtFor`（每视口 RGBA16F 场景色/中间 RT，惰性建/resize 换绑/两帧退役）+ `PipelineContext.sceneColorTarget()`（场景色终点与显示终点分离，四场景 Pass 换取值来源）+ 帧构建按 `RenderPipeline.usesHdrSceneTarget()` 定 HDR（**链非空才生效**）+ `PostProcessNode` 契约与 `PostProcessChain` 具体化 + `DefaultHybridRenderPipeline` 链展开（**展开点=最后一个场景 Pass 之后、overlay 制 Pass 之前**——否则 Tonemap 全屏覆盖 Gizmo/调试线/调试视图）+ `TonemapPass`（覆盖制全屏三角形 + set0 专属采样布局 + 恒 CLEAR 接管原场景 Pass 清屏语义；内置 `builtin-asset-core/postprocess/tonemap.vert/.frag` 走 SpvShader 导入链，**高光肩部曲线 KNEE=0.8**——≤0.8 逐像素不变、>0.8 指数压向 1.0；原 ACES 因实机「发灰/不纯」换装，档 §9.5）+ `JavelinSetting.postProcessing`（默认关=直通逐像素不变）+ 工具菜单 `tools.postProcessing` 切换写盘；**MSAA 已随同日拍板移除（HDR 与 AA 无冲突，AA 空窗至 TAA）**。**步骤二 Bloom（2026-11-13 同日）**：`BloomPass`（链中节点，单节点内 8 个覆盖制全屏 Pass = 阈值提取 + 3 级降采样 + 3 级上采样累加 + 合成；跨视口/多级坐标用 push `uvRect` + 顶点 vUV）+ `RenderingSystem.bloomRtFor`（per-view 尺寸递减 1/2..1/16 RT 族）+ 内置 `bloom*.vert|frag` 走 SpvShader 导入链 + `JavelinSetting.bloom` + `tools.bloom`（**独立开关，与 Tonemap 解耦**，档 §3.7/§9.6） | ✅（2026-11-13） | ✅ 用户实机（2026-11-14 运行通过：主口径混合管线；两开关四态、亮部发光、双视口不串、overlay 不被覆盖；口径 §9.4/§9.6） |
| **项目设置窗口（编辑器，Edit → Project Settings；2026-11-14 落地）**：对标 Unity `Edit → Project Settings → Graphics → HDRP Global Settings`——**非模态**窗口（左栏分类 `JList` + 右栏 `CardLayout`，骨架预留多分类），首版「图形 \| 后处理」页：后处理/Bloom 开关 + Bloom 阈值/软膝/强度 + Tonemap 肩部（**即时生效**，走 `PostProcessSetup` → push 常量）+ 背景清屏色（即时）+ 管线档位（只读/重启）；关窗 load-modify-save 写 `<project>/Game/javelinSettings.settings`。**配套**：后处理参数由着色器常量改 **push 常量**（新 `PostProcessSettings` §9.8）+ `BloomPass`/`TonemapPass` push 块扩宽；**编辑器启动读项目文件图形/后处理字段**（`ProjectLoadingFrame.loadEditorSetting`——闭环修正「菜单里开 Bloom、重启就丢」）；新增**编辑域**菜单 `edit.projectSettings`（`Edit → 项目设置…`，Unity File→Edit 序）。设计归 `Editor_ProjectSettings_Design.md`（v0.2）。**v0.2 重构（2026-11-15）**：**页面声明改注解驱动**——`ProjectGraphicsSchema` 命令式链退场，`SettingsSchema.pagesOf` 扫设置根上类型贴 `@Setting` 的字段派生页清单、页内按 `@SettingGroup`/`@InsField`/`@SettingHint`/`@SettingSelect`/`@SettingRestart` 展开（加页/加项只改设置类）；**双页**：图形（`GraphSetting` 页根，含 **SSAO 独立成组**：开关随 `SsaoSettings` 走）+ 窗口（`WindowSetting` 页根）；**编辑/打包分流**——窗口页 `@Setting(editorStartup=false)` 宿主 = 项目文件那份，编辑只落文件、不影响编辑器活实例（编辑器启动也不读它，恒 HYBRID/恒关 vsync/144 限帧不变）；表单容器实现 `Scrollable`（宽度跟随视口）；**v0.3 扩五页（2026-11-15）**——加「图层（`LayerSettings`，即时）/ 标签（`TagSettings` + `@InsTagList`：名字只读、只增删、`Untagged` 不可删，即时，删标签同步摘场景节点引用）/ 场景（`SceneSetting` + `@SettingAsset` 资产选择器选打包默认启动场景）」，说明行改 `HintArea`（`JTextArea` 原生软换行，弃 HTML 手算宽度）+ 行 label 顶对齐 | ✅（2026-11-14 落地；v0.2 注解化重构 2026-11-15；v0.3 五页 2026-11-15） | ✅ 用户实机（v0.1 2026-11-14；**v0.2 注解化重构 2026-11-15 验收通过**——图形页即时生效/窗口页不影响编辑器/双页无横向滚动条/旧档 SSAO 迁移；**v0.3 五页 2026-11-15 验收通过**——层名改名即时刷新下拉、删标签同步摘场景引用、说明行换行不再裁字；口径 `Editor_ProjectSettings_Design.md` §2~§6） |
| **灯收集与 set1 光照数据通路**（三期批次②，2026-10-31 落地：SceneRenderBridge Light→RenderLight pull 翻译（身份对应/每帧位姿参数同步）+ LightCollector 纯逻辑收集（方向光两遍收主光槽 0/点聚光预排序 intensity÷distSq/视空间球剔除自写——FrustumIntersection 对含 Y 翻转反射矩阵不可信）+ RenderingSystem 帧收集打包（binding0 LightingParamsBlock UBO **DYNAMIC 每视口动态偏移** 320B 块/512B 步长 + binding1 lightList SSBO 引擎常驻 256KB 首视口口径 + 超容 WARN 状态位）+ Opaque/Transparent set1 绑定带动态偏移 + ShaderInjector **fs 声明注入**（lighting/lightList，保留字生效）+ F3 行 8 在册灯数；**着色消费归批次③**（本批无画面验收项）；多视口 lightList 各自列表挂账批次③，字段详表 Uniform_Keys §4-1） | ✅（2026-10-31） | ✅ 用户实测（2026-10-31，同批次②合挂销账） |
| **Cluster 构建 + Forward 着色消费（= Forward+ 成形，三期批次③，2026-11-01 落地）**：**CPU 构建拍板**（原 GPU 三步形态两硬伤作废——单命令缓冲帧图无中帧 CPU 回读门 + GPU 原子取槽序无法兑现「64 截尾=去最弱」；两路线帧占损同构，GPU 化归四期，灯光档 §6 v0.7）——`ClusterBuilder` 纯逻辑（两遍构建+前缀和单线程、透视指数/正交线性切分、球 AABB 8 角保守投影带符号保号、池溢出截断+WARN+计数收缩）；RenderingSystem **per-view 化**（lightList/clusterGrid/clusterIndices 三缓冲+set1 描述符集按视口惰性创建/视口尺寸变化重建/两帧退役——**首视口挂账解除**；gridDim/zParams/viewport 填真值；registerFrameStorage 通用通道清退）；**CameraBlock 扩 view**（@64B，旧产物超集合法免重导）；ShaderInjector 注入 **javelinLighting 光照段函数**（声明+函数一体：Lambert+环境项+方向光全局段+cluster 点/聚光衰减（**距离窗 = (1-(d/range)²)² Unity URP 口径**，2026-11-01 实机拍板换装）+SPOT 锥——一批落全；数据面实例名保留字、函数名与 cam/pc 同类可自由使用；**ambient 纯黑拍板**（Unity 口径：无环境源即纯黑，原 0.15 灰占位作废——真值源归四期天空盒环境光））；**内置 Lit.shader**（+伴生 meta，首个消费 NORMAL/UV 顶点属性）+ **新建材质默认 shader = Lit 拍板**（default.shader 维持兜底专用）+ F3 行 9 cluster 读数 + `Material.fillMissingDefaults`（坏 stub 落盘/旧 .mat 属性缺补默认——盘上加载路径回填缺口随排障补）；单测 ClusterBuilderTest（覆盖手算投影/Y 翻转保号专项/截尾强度序/池前缀链/正交线性/近平面全范围/复用扩容）+ ShaderImporterTest Lit 端到端；**随验收四坑排障**（GLSL 块名限定/坏 stub 落盘 NPE/桥层 SpotLight range 漏分支/cos 读反——Pitfalls #29） | ✅（2026-11-01） | ✅ 用户实测全过（2026-11-01：三型灯明暗正确+光圈软化认可+**Scene-Game 双视口各自光照正确**——首视口挂账销账+**单测全绿**（ClusterBuilderTest/ShaderImporterTest）+**40 盏 HSL 彩色点光压力场景帧率稳、F3 行 9 读数正常**——压力场景随验生成进 test 项目 default.scene；**2026-11-11 修复 Lit.shader 顶点 UV location 错位（输入 2→3，Pitfalls #36），FORWARD / HYBRID 两路贴图恢复**） |
| **主光阴影 ShadowPass 单张硬影（三期批次④-A，2026-11-01 落地）**：RHI 三补（`SamplerDesc` 深度比较重载（compareOp，VulkanSampler 填 compareEnable/compareOp）+ `GraphicsPipelineDesc` depthBias 三参重载（静态 PSO 级，动态态后置）与**空颜色格式 depth-only 新约**（VulkanGraphicsPipeline rendering 空颜色路径天然支持））+ `ShadowMath` 纯逻辑视锥构造（JOML lookAt 同式光空间基 + 行和投影半宽 + `ortho zZeroToOne=true` + up 稳定轴防退化；Y 不翻——shadowMap 自写自消费自洽）+ **着色器走资产导入链（2026-11-01 用户拍板，tool 内嵌 spv 路线同日推翻）**：`SpvShader` 资产类 + `SpvShaderImporter`（.vert/.frag 扩展名即 stage，shaderc 编译，ClassUtil 自动注册）+ 内置源 `builtin-asset-core/shadow/shadow.vert/.frag`（伴生 meta + builtin-asset.index 收新后缀 + FileType/glsl 图标/双语包键）+ `ShadowPass`（覆盖制不消费材质 Pass 声明——用户 shader 零阴影负担；depth-only 无色附件 PSO + 无描述符集 + **128B 专属 push 布局**（lightViewProj@0+model@64）；PSO 静态 bias 2.0/1.5（实测再调）；**per-view 幂等挂载**（帧号门控，恒挂载只清不画保写者存在+图结构稳定）；AssetManager 按路径装载内置产物（EditGridAppState 先例），缺失/坏 stub 显性报错不兜底）+ RenderingSystem（`computeShadow` 收集域（主光裁决同 LightCollector 口径/caster 世界 AABB 并集超集保守）+ shadowMap 2048² D32 DEPTH+SAMPLED + compare LESS 采样器常驻（**LINEAR 口径** = 硬件双线性 2×2 免费软化；2026-11-01 实机验收拍板换装——原 NEAREST 硬取样在斜投影边缘呈块状锯齿被否，3×3/5×5 邻域 PCF 归四期）+ packLightingParams 扩 sunViewProj @336（块 400B/步长 512B 不变）+ **binding4 并入 set1 布局**（同 set 号单布局 Vulkan 约束；per-view set 各自指同图）+ **阴影图分辨率可调**（Light 基类 shadowResolution 上移三型灯齐显/预设档 256~4096 下拉无 Custom/按需重建旧图两帧退役）+ Opaque/Transparent `addTextureRead(shadowMap)` 依赖边 + ShaderInjector（**javelinLighting 签名扩第三参 worldPos**（vs 从 pc.model 直出，fs 零重建；签名变更=契约变更）+ binding4 `sampler2DShadow` 声明 + 保留字 shadowMap；主光槽 0 castShadow 门控 → NDC xy×0.5+0.5 采样 compare）+ Lit.shader 双镜像（builtin+test 资源）vs worldPos 插值/fs 三参调用；单测 ShadowMathTest（8 角覆盖/up 换轴/正交 w=1）+ ShaderImporterTest.litShaderEndToEnd 扩三参；**注入器改动须强制重导**（Pitfalls #29 口径）；Deferred 复用拆 ④-B 后批（2026-11-01 拍板）；随批两散件（**project.create.scene 创建场景命令**——空 GameScene 落盘 guid 与 meta 同源/脏确认三键复用/创建即切换 Unity 口径（SceneFileType.openScene 抽公开入口）+ **启动场景记忆写环**——swapScene 回写 defaultOpenScene 重启恢复上次场景） | ✅（2026-11-01） | ✅ 用户实测全过（2026-11-01：主光投影正确/调 castShadow 即时增减投影物/透明物不投影不接影/Scene-Game 双视口不掉影/阴影图分辨率切档即时重建/重启恢复上次场景；**NEAREST→LINEAR 随验拍板**（边缘块状锯齿）、PCF/CSM/bias 精调归四期） |
| overlay 挂点（DebugText / RenderStats，buildFrameGraph） | ✅ | ✅ 用户实测（2026-09-27） |
| **渲染管线拆分（2026-11-13，结构重构）**：`AbstractRenderPipeline`（共用骨架：单条有序 Pass 列表 + 场景 Pass 身份集 + 后处理链 + 清屏/Pass 管理 + 链展开模板）+ `DefaultHybridRenderPipeline`（混合独用）+ `ForwardRenderPipeline`（纯前向独立类）；`RenderPipeline` 接口补 `setClearColor`/`setPostProcessingEnabled`/`postProcessingEnabled`、`profile()` 改身份常量；**启动期**由 `JavelinSetting.renderPipeline` 选实现类、**运行期不再切档**（删 `setProfile` 与「工具｜混合渲染」菜单）；编辑器固定 HYBRID；`JavelinSetting.renderPipeline` 默认改 HYBRID | ✅（2026-11-13） | —（结构重构，随混合/前向链路验收） |
| **HYBRID 档（Deferred 复用，三期批次④-B，2026-11-08 落地）**：`GBufferPass`（消费 `Pass GBuffer` 同名桶剔透明——三张 MRT = albedo RGBA8 / 世界法线 RGBA16F / 世界位置 RGBA32F+w 有效标志；复用本视口 depth；`registerPassColorFormats` 按 shader Pass 名给 PSO 三格式）+ `LightingPass`（覆盖制全屏三角形；frag 带 `//@javelinLighting` 标记 → 导入期注入相机块+光照段函数+G-Buffer 三采样——**与材质 Forward fs 同一 `javelinLighting` 常量**，同一 set1 cluster/shadow；背景按 worldPos.w<0.5 discard；无深度附件；**清屏职责自 OpaqueForward 移交**）+ set1 扩 binding5/6/7（G-Buffer 三采样 per-view，NEAREST/CLAMP 采样器；resize 换绑并重建 set1）+ ~~`PipelineProfile` 双 Pass 列表（`setProfile` 运行期切；两档同步）~~ **2026-11-13 拆为两个独立实现类、启动期选定（见上「渲染管线拆分」行）** + `JavelinSetting.renderPipeline` 持久化 + 引擎启动消费 + ~~HYBRID 强制 1x（MSAA-GBuffer 归四期）~~ **MSAA 已移除（2026-11-13）** + ~~编辑器 `tools.renderPipeline` 命令~~ **已删（2026-11-13）** + 内置 Lit.shader/default.shader 各补 `Pass GBuffer`（default 保 HYBRID 下紫色错误显性化）+ ShaderImporterTest 补 GBuffer pass 断言；**不引入 lightingRT/HDR/Composite**（四期第 1 项；lit 后续见「后处理链步骤一」行） | ✅（2026-11-08） | ✅ 用户实测（2026-11-10：HYBRID 档光照正常、与 FORWARD 两路一致；随验坑 Pitfalls #35——set0 相机块 stageFlags VERTEX-only 致 LightingPass fs 读 cam.view 读零全黑，修=ALL_GRAPHICS 超集） |
| **SSAO（四期施工序 ① = GI 第一步，2026-11-14 落地；2026-11-21 降噪重做）**：`SsaoPass`（链中节点，单节点内覆盖制全屏 Pass = AO 计算半分辨率 / **可分离两遍双边模糊**（水平 `_BlurH` → 竖直 `_BlurV`，各 9 tap，支撑 9×9；**保边权用视空间 z 差、`sigmaZ` 自适应**）/ 合成 `scene × mix(1, AO, intensity)`）+ **不读深度**、读 G-Buffer 世界位置（w=有效标志）+ 世界法线（**零 RHI 改动，仅 HYBRID 档**；深度采样三缺口实证见档 §2.1）+ `RenderingSystem.ssaoRtFor(view, index)`（per-view 半分辨率 `R16_SFLOAT` RT 族，index 0/1/2，8 处生命周期照 `bloomRtFor`）+ 内置 `builtin-asset-core/postprocess/ssao*.vert\|frag` 走 SpvShader 导入链 + **链序声明 `PostProcessNode.order()`**（SSAO=10/Bloom=20，AO 恒在泛光之前、不依赖开关先后）+ 开关 `JavelinSetting.ssao` + **新 `SsaoSettings`**（半径/深度偏移/强度，嵌套对象保缺键默认，接项目设置窗口三行）+ FORWARD 档忽略并 warn + i18n 双语键 → `Engine_SSAO_Design.md` v0.6 | ✅（2026-11-14） | ✅ 用户实机（2026-11-14「看起来没问题了」；口径档 §9.3）；**2026-11-21 噪点重做（BUG-12）用户实机「看起来比之前好，先这样」→ 收口**（两遍分离 + 自适应 sigmaZ/bias + `R16_SFLOAT`，口径档 §10.3；采样数可配转 REND-22 后置） |
| **TAA（四期施工序 ③，2026-11-15 落码并验收）**：`TaaPass`（链中节点 `order()=15`（SSAO 之后、Bloom 之前），两覆盖制全屏 Pass = 重投影累积写历史 / 拷贝（**带去抖**）写链输出；参数走**自管 UBO**（每视口 `frameSlots×256B`，**set0/set1 引擎布局与 `Engine_Uniform_Keys.md` 零改动**）+ Halton(2,3) 8 相**半像素**投影抖动（**注入 set0 相机块写入点** `writeCameraBlock`，阴影拟合/灯收集/簇构建仍用未抖动矩阵）+ G-Buffer 世界位置重投影（上帧抖动后 viewProj）+ 历史 **Catmull-Rom 9-tap 重采样**（压累积低通糊）+ 速度自适应降权（0.5~2 纹素）+ 3×3 邻域钳制（**默认关闭**，thinTAA 口径）+ **相机移动帧直出且停抖**（`disableOnCameraMove` 口径，未抖动 viewProj 逐元素判据）+ 描述符集按 ping-pong 代常驻（稳态零分配））+ `RenderingSystem.taaRtFor(name, 0/1)`（RGBA16F per-view 历史 ping-pong）+ `TaaHistory`（抖动矩阵 + 帧号 + 位姿判据；首帧 / resize / 切场景 / 断帧 / 移动帧即直出）+ 设置面（**2026-11-15 v0.5 起改为 `Camera` 组件字段**：`antialiasing`（OFF / TAA）+ 锐化强度 / 历史锐化 / 防闪烁 / 速度抑制四项；历史权重 0.95 与抖动幅度 0.5 转内部常量；原 `TaaSettings` + 项目设置「时域抗锯齿」组已删除）；**四项收进 `TaaSetting` 嵌套参数组**——`antialiasing` 贴 `@InsFieldGroup(keys={OFF,TAA}, value={"" ,"taaSetting"}, label="ins.camera.taaSetting")`（选 TAA 才展开、组头可折叠收起）、四个 `@InsSlider` 滑条行（`@InsFloatRange(0~1, step 0.01)`）+ `RenderingSystem` per-camera 参数快照与抖动（`taaJitterFor(cameraName)`）+ 内置 `builtin-asset-core/postprocess/taa.vert`/`taa.frag`/`taa_copy.frag` 走 SpvShader 导入链 + i18n 双语 5 键 + 单测（设置往返/缺键默认、抖动相位与「零抖动 = 原矩阵」「1px = 2/W」）；仅 HYBRID 档（FORWARD 忽略并 warn 一次）；**铁律：TAA 不在链上必停抖** → `Engine_TAA_Design.md` v0.4 §9 | ✅（2026-11-15） | ✅ 用户实机（2026-11-15「看起来没啥问题了」，经三轮实机反馈修正：描述符池耗尽 / 整屏跳动→copy 去抖 / 累积糊→CR 采样 / thinTAA 口径对齐）；**同日晚相机级迁移 + Inspector 形态一并验收**（`Camera` 上抗锯齿开关 → 选 TAA 展开四项 → 组头 `▾/▸` 可折叠 → 四项滑条拖动即生效，per-camera 后处理成立）；步骤二剩余项（YCoCg 方差钳制 / 静景收敛加速 / 天空无穷远重投影）归 P4-11 |
| **锐化（TAA 步骤二首项 = P4-11，2026-11-15 落码）**：`SharpenPass`（**链尾终节点**——LDR 中间 RT → 3×3 **RCAS**（Robust Contrast Adaptive Sharpening，照 Babylon `Shaders/fsr1Sharpen.fragment.fx` 逐行移植 + `ffxFunctions` 三近似函数内联；lobe 定向限幅 `FSR_RCAS_LIMIT=0.1875`，高对比不振铃）→ 显示目标；接管链尾 `isRegionClear`+CLEAR+scissor 清屏；push `vec4 params`（x = 强度，直作 `con.x`）；set0 单纹理 NEAREST/CLAMP，描述符集按视口 + 纹理身份缓存；PSO 按输出格式缓存）+ `TonemapPass` **由终节点降级为 `order()=40` 普通节点**（锐化在链上写中间 RT；锐化关时链尾自动回落直出——展开按「最后一个节点写 colorTarget」判定）+ 内置 `builtin-asset-core/postprocess/sharpen.vert`/`sharpen.frag` 走 SpvShader 导入链 + 设置面（**2026-11-15 v0.5 起改为 `Camera.sharpenStrength`**（相机级，按视口 push；未启用抗锯齿时 0 = 直出，`sharpen.frag` 显式短路）；原 `SharpenSettings` + 项目设置「锐化」组已删除）+ i18n 双语（`ins.camera.*` 键）+ 单测（`CameraTest` 抗锯齿默认值与 setter 往返）；**两档通用**（不读 G-Buffer，无档位 warn）→ `Engine_TAA_Design.md` §9.4/§9.5 / 后处理档 v0.9 | ✅（2026-11-15） | ✅ 用户实机验收（2026-11-15：RCAS 锐化出图 + 相机级强度滑条即时生效，无振铃） |
| **阴影质量分级 步骤一（四期施工序 ②，2026-11-14 落地）——品质档 PCF + bias 调参面 + 设置窗口**：`ShadowQuality`（HARD 单采样 / SOFT_LOW 4 tap÷16 复现 3×3 / SOFT_HIGH 9 tap÷144 复现 5×5，**枚举序即 UBO 编码**；MJP 亚纹素权重照 Babylon `shadowsFragmentFunctions.fx:382/443` 字面移植）+ **新 `ShadowSettings`**（品质档/强度/PCF 半径/参考深度偏移/bias 常量/bias 斜率，嵌套对象保缺键默认）+ `LightingParamsBlock` 扩 `shadowParams`（@400，实需 400→416B，**动态偏移步长 512 不变**）+ `ShadowMath.buildSunViewProj` 新 4 参重载回填光空间 z 范围（参考深度偏移「世界单位→裁剪 z 增量」折算，正交光空间常数 z 偏移 = 常数世界距离）+ `ShaderInjector` 注入段（新辅助函数 `javelinShadowTap` 越界按受光 + 硬影/软核分支 + 强度 `mix` + 参考深度偏移；**两渲染档同一函数**）+ `ShadowPass` bias 两项取设置（PSO 静态态，变化即整批退役重建、旧管线经新提为 public 的 `RenderingSystem.retireResource` 两帧销毁）+ `JavelinEngine` 启动下发 + 项目设置窗口「阴影」组（品质档下拉 + 五数值行 + 静态态提示）+ 启动读盘/关窗写盘 + i18n 双语 12 键 + 单测三件（设置往返/枚举全取值/旧档保默认、z 范围回填、注入段静态断言；`litShaderEndToEnd` 走 shaderc 真实编译注入段）。**一-C per-object（2026-11-14，步骤一全件关账）**：`MeshRenderer.castShadow/receiveShadow` 补 `@InsField`；`receiveShadow` 双档承载（FORWARD push @68 / HYBRID G-Buffer `albedo.a`）+ `javelinReceiveShadow()` 分变体注入（同一 `javelinLighting` 单源门控）；桥每帧 in-place 同步 castShadow/receiveShadow（修坑 #39 运行期切开关不生效）；阴影正交盒改全体不透明对象（caster ∪ receiver）并集 + 1.0 外扩（修坑 #40 关地板投射致影子被裁）。**步骤二 CSM（2026-11-14，P4-03 关账）**：`ShadowMath.buildCascades`（lambda 切分 + 相机基向量自建 + 逐级联球拟合方形盒 + 纹素吸附 + up 稳定轴）+ `RenderingSystem.viewShadows` per-view 资源族（atlas，≥2 级联 2×2 保持正方形）+ `computeShadow(cam)` 逐视口级联拟合（原全局 AABB 并集退役）+ `ShadowPass` 逐视口单 Pass（一次 CLEAR + 回调内逐级联切象限）+ UBO 扩 `sunViewProj[4]`/`cascadeSplits`/`shadowParams2`/`cascadeInvZ`（块 656B、步长 768）+ 注入段级联选择 + atlas 象限 uv + PCF 象限夹取 + 相邻级联混合带 + `ShadowSettings` 增级联数/距离/切分 + 设置窗口三行 → `Engine_Shadow_Quality_Design.md` v0.5 / `Engine_Uniform_Keys.md` §4-1 | ✅（2026-11-14） | ✅ 用户实机（2026-11-14 步骤一「看起来没问题，我验收了」、一-C 与步骤二 CSM「看起来没问题了」；口径档 §9.3/§9.4/§9.5）；余步骤三可选收尾（D16/PCSS/逐级联剔除/DBG-03/多灯阴影）；**BUG-11 接触漏光修复 2026-11-21 用户实机验收通过**（`refZ` 半纹素外扩 + 五项缺省重标，重导 `.shader`/`lighting.frag` + 阴影组恢复默认后接触环亮缝消失；口径档 §9.6） |
| **~~渲染设置门面 `RenderSettings`（2026-11-14 落地，2026-11-15 退役）~~**：core 静态门面（`cn.donting.javelin.core.render.RenderSettings`，形态对齐 Input/Time）——背景/后处理/阴影的统一读写入口：背景 `setBackgroundColor`、后处理开关 `setPostProcessing/Bloom/SsaoEnabled` + 参数 `setBloom/TonemapKnee/Ssao`（+ 分量 setter/getter）、阴影扁平 setter + `shadow()` live 实例兜底、只读 `pipelineProfile()`；真值源仍 `JavelinSetting`；`JavelinEngine` init `bind` / shutdown `unbind`。**退役（2026-11-15）**：设置对象图显性化（`GraphSetting` 分组 + 注解声明面）后门面读写面与设置 getter/setter 完全重复、静态 bind 绑的是局部 pipeline 属易错点——**下发收进 `JavelinEngine.applyRenderSettings()`，读写一律走设置对象**（`Engine_Rendering_Design.md` §11）。注：三效果开关收拢进 `PostProcessSettings` 的成果保留并延续（SSAO 其后又独立成组） | 🪦 已退役（2026-11-15） | — 未走实机验收即随设置重构退役（现口径见 `Engine_Rendering_Design.md` §11） |
| 视锥剔除 | ⬜ 后置优化（Aabb/Mesh.bounds 已备） | — |
| **Lumen Mesh Cards（U1，Lumen 档 §9.3/§9.4；2026-11-29 落地）**：`Mesh.cards` 字段全链（P-E=C）——`render/lumen/MeshCard`（序列化实体：轴/side/axisU/四至/分辨率/深度壳层，随 Mesh 产物 ~KB 级）+ `MeshCardBuilder`（**每轴一张、射线沿轴逐层推进**——命中后越过命中点续查（只取最近命中会漏闭合盒内壁）×「1 主+4 抖动」/texel（UE 32 条起步低一档）、覆盖率 <2% 整轴丢弃、分辨率 pow2 钳 [4,512]）+ `Mesh.recalculateCards()`（TRIANGLE_LIST 限定）+ `SimpleMeshImporter` 导入期构建（失败 warn 降级不阻断，hit lighting 回退域）；`SurfacePageAllocator`（128² 页、sub-page bin、距离 bucket 整页淘汰、per-page 世代判废）+ `CardPageTable`（(meshGuid, cardIndex)→）；card 直显 `LumenCardDebugAppState`（全场景 card 盒线框、状态行 14、工具菜单「Lumen Cards」） | ✅（2026-11-29） | ✅ 用户实机（2026-11-29「Cards 看起来没问题」——重导 `.smesh` 后菜单开直显，Cornell 盒六面+内壁 card 无空洞无错位；单测 MeshCardBuilderTest 6 用例 + SurfacePageAllocatorTest 4 用例 2026-11-29 全绿——随跑修测试页数前提（256² atlas = 4 页非 2 页），分配器逻辑无误） |
| **Lumen Card Capture（U2，Lumen 档 §9.4；2026-11-29 落地）**：覆盖制 `CardCapturePass`（per-card 正交投影 + AABB 粗筛 + 逐 card 切捕获图槽 + 材质常量 CPU 预读 push **240B**）+ 捕获图 2048² 四层 MRT（RGBA8/RG8_SNORM card 局部/R11G11B10F/R16F 线性深度）+ D32 整图 CLEAR + `LumenSurfaceCache` 调度器（300 页/帧预算、12.5% 重捕配额、半分配回滚、淘汰联动）+ `SurfaceAtlas` 四层持久 atlas + `lumencopy.compute` 逐槽直通（槽表 SSBO、unknown 格式一 kernel 写四层、WorkGroupID y=槽序/x=组序）；内置三件伴生 `.meta` 全（缺 meta 不入索引=静默排除）；res>128 整 mesh 走 hit lighting 回退 | ✅（2026-11-30） | ✅ 用户实机（2026-11-30 RenderDoc 逐环五判据：MRT 绑定/槽表 SSBO 读数/copy 三 binding/atlas depth 层写入两态（近 0.002·远 1.00）/VVL `--debug=true` 零 ERROR——随验五连修见 Lumen 档 v0.17：push 240B 三方对齐/axisScale 倒数/lumencopy 重写/res>128 回退/捕获图补 SAMPLED usage；12.5% 配额重捕归 U3 随验） |

### 2.5 资产（assets）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| Mesh / VertexAttribute / VertexLayout | ✅ | ✅ 一期 |
| Shader / Material 数据模型 + 渲染侧桥（MaterialBlock std140 / materialSet / pipelineFor） | ✅ | ✅ MaterialTest 单测 + Demo（2026-09-25） |
| Material.surfaceType 字段 + Capsule 序列化（旧场景回退 OPAQUE） | ✅ | ✅ 用户实测（2026-10-23） |
| Material 序列化（.scene 内嵌往返闭环） | ✅ | ✅ 用户实测（2026-10-04） |
| Mesh.bounds / Aabb（set 即算 / 惰性兜底 / 上传前钉死） | ✅ | ✅ 单测（2026-10-06） |
| AssetManager 资产索引查询（listAssetPaths、调用先重载 index.asset） | ✅ | ✅ 随打包启动场景下拉（2026-10-11） |
| .mat 资产格式 + AssetManager 读写（MaterialImporter + project.create.material + .mat 文件类型，材质档 §3.2） | ✅ | ✅ 用户实测（2026-10-23） |
| 贴图像素资产 Image + Texture2D 引用层改造（三层模型：Image 磁盘一份/Texture2D 持设置——一图多设置免复制，贴图档 §1） | ✅（2026-10-25） | ✅ 用户实测（2026-10-25） |
| .texture 纹理资产（Texture2D 文本序列化 + TextureImporter + 检查器面板 + null-image 渲染占位守卫，贴图档 §7） | ✅（2026-10-25） | ✅ 用户实测（2026-10-25） |
| Texture2D 运行期可变 + revision（上传冻结废除——setImage 换图作废旧 GPU 句柄重传/采样设置直接生效；revision 驱动描述符集重建，贴图档 §8 v0.3） | ✅（2026-10-30） | ✅ 单测+用户实测（2026-10-30，Texture2DTest 改断言 + 运行期换图/采样实机） |
| Material.setShader Unity 保参口径 + textureRevision（同名同类型保留值/新属性取默认/旧属性丢弃；贴图槽版本比对自动重建，材质档 §3.3 v0.5） | ✅（2026-10-30） | ✅ 单测+用户实测（2026-10-30，MaterialTest 重写保参三分支用例 + 换 shader 实机） |
| .smesh 子网格段（[SUBMESH_N] 连续递增 + 与 [INDEX] 互斥显性化，资产档 §2.9） | ✅（2026-10-29） | ✅ 用户实测（2026-10-30，多子网格 .smesh 导入实机） |
| 动态 Mesh / 动态纹理 | ⬜ 后置（材质档 §6 / 资产档 §2.8） | — |

### 2.6 输入（input）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| 三层架构（Window 回调→InputSubsystem 双缓冲边沿→Input 静态门面） | ✅ | ✅ InputCameraDemo + RawInputDemo 用户实测（2026-09-27） |
| bind/查询合流 Input + 失焦清态防卡键 | ✅ | ✅ 同上 |
| 性能基线（IMMEDIATE 空载 ~10180 fps） | ✅ | ✅ 存档（2026-09-27） |
| 独占全屏 | ⬜ 未做 | — |

### 2.7 碰撞（physics / math）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| L0 纯数学层（Ray / 球 / 盒 / 圆柱相交例程，解析解对照） | ✅ | ✅ 单测全绿（2026-10-06） |
| Collider 组件族 + fitFromMesh（Box 精确 / Sphere 保守 / Cylinder 半径取 max） | ✅ | ✅ 单测（2026-10-06） |
| 世界 Aabb（行和公式=精确值，8 角点仅对照基准） | ✅ | ✅ 单测（2026-10-06） |
| L1 场景查询 API 面（Physics 静态门面：raycast 最近命中 + raycastAll 全命中；maxDistance/layerMask 参数——Unity 口径；Engine_Collision_Design §10） | ✅（2026-10-28） | ✅ 单测全绿（2026-10-30，PhysicsTest 单测） |
| L2 物理（刚体 / MeshCollider / 物理库选型） | ⬜ 待拍板（窄相 vs 物理库） | — |

### 2.8 子系统 / 调试 / 窗口（subsystem / appstate / debug / window）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| Subsystem / AppState 双层（底层冻结可暂停 / 控制层挂卸单心跳） | ✅ | ✅ 一期接线 Demo |
| 窗口抽象 + GLFW 实现（Window 与 RenderSurface 分离、showWindow） | ✅ | ✅ 一期 |
| 引擎静态实例 + 渲染表面访问口（JavelinEngine.getInstance()（构造赋值/shutdown 摘除）+ renderSurface()——相机 screenToRay 尺寸自取源，JavelinEditor.getInstance 同款先例） | ✅（2026-10-28） | ✅ 用户实测（2026-10-31，随 mouseRay 运行时） |
| DebugText 点阵调试文本（含汉字、行级 printf / attr 调色 / clear；**内置资源 2026-11-07 迁 `builtin-asset-core/debug`**——字库源形态改新资产类型 `.chars` 字符集文本 + `BitmapFontImporter` 烘焙 `BitmapFont`，vs/fs 走 SpvShader 导入链，子系统经 `AssetManager` 装载） | ✅（2026-09-27；资源形态 2026-11-07 重构） | ✅ 用户实测（2026-09-27；AOT 资源路径 2026-10-13 复验；**资源形态重构 2026-11-07 复验销账**） |
| RenderStats / GPUInfo（11 类存活计数 + draw call 快照双缓冲）+ F3 overlay | ✅ | ✅ 用户复跑（2026-09-27） |
| vsync 语义（MAILBOX 防撕裂不限速）+ maxFps 限帧器（0=不限） | ✅ | ✅ 用户实测（2026-10-06/07） |

### 2.9 Inspector 注解面（inspector）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| @InsField 显式 opt-in + 读 getter 写 setter 铁律 + 浮点 4 位小数口径 | ✅ | ✅ Inspector v0.1 用户实测（2026-10-11） |

## 3. javelin-editor —— 编辑器

> 设计档：`doc/Editor_Design.md` / `doc/Editor_Menu_Design.md` / `doc/Inspector_Design.md`
> （engine-editor-web 前端工程已随 2026-10-18 去 Web 化清退整体删除）

### 3.1 窗口与桥接

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| Swing + JCEF 窗口体系（MainFrame / Canvas 视口、浮层遮挡约束、菜单一律 Swing） | ✅ | ✅ 编辑器日常使用 |
| 纯 Swing 主窗口 + 自研 Dock（FlatLaf 亮色 / 二分布局树 / PanelRegistry / ViewportTabs 单 Canvas / JMenuBar 单源挂载） | ✅ | ✅ 用户实测（2026-10-17，去 Web 化 M1） |
| 项目管理器 ProjectFrame（Swing 版：最近列表 + 新建/打开三模式 + tinyfd 选目录，替换 CEF 页） | ✅ | ✅ 用户实测（2026-10-23；启动链不再依赖 Vite dev server） |
| 项目加载窗 ProjectLoadingFrame（Swing 版：不确定进度条 + 资产导入/引擎启动引导链原样） | ✅ | ✅ 用户实测（2026-10-23） |
| ~~Web 前端基座（Vue 面板体系 / 组件 / 色板单点 style.css :root）~~ | 🪦 已删除 | 2026-10-18 engine-editor-web 整体移除（三窗口+桥清退后无消费方；图标资产随 SvgIcon 体系迁 editor resources） |
| JS↔Java 桥（方法桥协议 + 事件总线双向 + EDT hop / 引用计数退订） | 🪦 已清退 | 2026-10-18 jcef 包整包删除（桥方法/par/vo/EventBridgeForwarder 全量），jcefmaven、jackson 依赖移除；事件体系保留——BridgeEvent/JsEvent/PongEvent 删、五场景事件转纯 EditorEventBus 事件；Inspector 三 VO 迁 inspector 包（M4 数据模型） |
| ~~通用 CEF 模态对话框 Dialog~~ | 🪦 已退役 | 2026-10-17 随去 Web 化删除（唯一消费方打包对话框迁 Swing；原待验收场景作废） |
| 打包对话框 PackDialog（Swing 版：构建形态/启动场景/构建模式/窗口元信息表单 + 实时日志流，构建链 Java 直调） | ✅ | ✅ 用户实测（2026-10-23） |
| 耗时操作指示器 TimeConsumingDialog（`swing/dialog`：静态 `start()/end()/wrap()` 标记后台耗时操作，超 1 s 弹无边框非模态「处理中」指示器——线程名 + 已用时、标记清零自动关；EDT 标记跳过、监视线程按需存活、嵌套按最外层计时；双语键 `time.consuming.*` 随批，Editor_Swing_Design §4.3 v0.2） | ✅（2026-11-08） | ✅ 用户确认验收（2026-11-08；调用点接入 2026-11-12 落地——场景切换 `SceneFileType.openScene` + 焦点扫描 `AssetReloadService.scanAndShow` 两处，待实机确认） |

### 3.2 菜单与命令（menu / selection）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| 菜单/命令体系（MenuCommand 三域 + MenuRegistry 任意嵌套 + Swing 渲染 + SvgIcon 图标 + EditorSelection 单源） | ✅ | ✅ 首批实测（2026-10-04）+ v0.7 批（2026-10-11） |
| file.save / Ctrl+S | ✅ | ✅ 用户实测（2026-10-04） |
| 层级右键域（empty / delete / plane / Unity 结构重排占位） | ✅ | ✅ 随场景树批次（2026-10-04） |
| hierarchy.create.camera（v0.8） | ✅ | ✅ 用户实测（2026-10-23） |
| hierarchy.create.environment 环境设置命令（v0.20，建 `Environment` 节点 + `Environment` 组件（场景唯一），固定挂场景根级、创建后选中；**菜单项恒可用**——已存在/场景未就绪点击弹警告说明原因，不置灰） | ✅（2026-11-08） | ✅ 用户实机验收（2026-11-08） |
| hierarchy.create.cube（v0.14，内置 box.smesh + CreateBoxMenuCommand） | ✅ | ✅ 用户实测（2026-10-24） |
| hierarchy.create.sphere/.capsule/.cylinder 原始体三件套（v0.15，内置三份 .smesh；生成脚本一次性工具不入库） | ✅ | ✅ 用户实测（2026-10-25） |
| project.create.shader 着色器创建命令（v0.16，NewShader.shader 极简前向模板；用户文件不写 guid 头——guid 真值归伴生 .meta 随机分配，配套 MetaManager 缺头 .shader/.smesh 注入收窄为随机 guid） | ✅ 用户实测（2026-10-25） |
| project.create.texture 创建纹理命令（v0.17，texture.texture=空 image+默认采样设置的 Texture2D 文本序列化；创建族第三项、guid 与 meta 同源四处一致） | ✅（2026-10-25） | ✅ 用户实测（2026-10-25） |
| file.open 实做（文件类型注册器分发打开 + 脏场景三键确认） | ✅（2026-10-18） | ✅ 用户实测（2026-10-23） |
| file.preferences 首选项命令（v0.18，文件域第二项——PreferencesDialog 语言设置首批，确定写回 EditorSettings.language 存盘 + 重启生效） | ✅（2026-10-29） | ✅ 用户实测（2026-10-31，随 i18n 全量化批次验收） |
| 语言设置全链（**语言包注册制**：I18n.registerLanguage 支持语言注册表 + registerPack「域+语言+路径」显式注册（PluginContext 收口，`lang/{lang}.properties` 固定路径规范废除——文件布局自定、一文件一域、集中式语言包可翻译其他插件域；editor.core 注册 en_US/zh_CN）+ EditorSettings.language 字段 + 启动链 main setLanguage——未设置按系统语言 tag 解析、**缺键逐键回退该域基线（该域第一个注册的语言包，英文不特殊）**） | ✅（2026-10-29） | ✅ 用户实测（2026-10-31，随 i18n 全量化批次验收） |
| build.compile | 🔄 引擎侧 GradleProject.compile 已备、菜单先禁置灰 | — |
| GPU ID-buffer 拾取（**2026-11-08 起只服务场景物体**——Gizmo 柄拾取改 CPU 碰撞体射线；pass 落 core 运行时也可用；与射线检测共存；**着色器 2026-11-07 改走资产导入链**——`pick.vert/.frag` 源码落 `builtin-asset-core/pick`，`PickPass` 经 `AssetManager` 装载，原 tool 内嵌 spv 路线清退） | ✅（2026-10-23 拍板并实现，Engine_Picking_Design v0.1→v0.2 范围收窄；shader 路线改向 2026-11-07） | ✅ 用户实测（2026-10-23 场景物体路径，清单见该档 §9；**shader 换装 2026-11-07 复验销账**；**v0.2 范围收窄 2026-11-08 复验通过**） |

### 3.3 层级树与场景管理（scene / event）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| 层级树（/scene/tree 帧通道 + scene.changed 增删刷新 + 选中单源 + accent 高亮 + dirty 星标镜像） | 🪦 web 实装已随 2026-10-18 去 Web 化清退 | 历史验收（2026-10-04 / 2026-10-11）；Swing 版见下行 |
| 层级树 Swing 实装（HierarchyPanel：SceneTreeSnapshot submitTask 帧快照→EDT 换树 + scene.changed/dirty/nodeRenamed/select 四事件分工 + 展开态按引用恢复 + 右键 ctx.hierarchy 先落选中） | ✅ | ✅ 用户实测（2026-10-23） |
| 选中/事件链全链引用化（EditorSelection 存 volatile Node + 三事件引用载荷 + Create 命令引用快照 + NodeSnap 引用回查键；ObjectCache 退役、快照拷贝本体保留） | ✅ | ✅ 用户实测（2026-10-23） |
| 场景根行选中=场景文件（根行点击 setSelectedPath 进 project 槽→检查器 .scene 文件链分发零改动；syncSelection 空事件不清根行修回声自灭 + project.select 跨域对齐：选本场景文件高亮根行/选他物熄灭；未存盘场景无文件退清选中） | ✅（2026-10-22） | ✅ 用户实测（2026-10-23） |
| 脏星标行宽修复（scene.dirty 置星改根行 model.nodeChanged 重算节点尺寸——repaint 不重算、旧行宽裁出省略号） | ✅（2026-10-22） | ✅ 用户实测（2026-10-23） |
| Scene/Game 视图切换（sceneModel 双模式 volatile 直写 + Game 页 resize 画布跟随） | ✅ | ✅ 用户实测（2026-10-23） |
| Transform 变更检测（TransformWatchAppState 帧级快照 diff → scene.nodeTransformChanged + 置脏） | ✅ | ✅ 用户实测（2026-10-23，Gizmo 拖拽联动） |
| GAME 模式输入隔离（飞行 / Gizmo 输入仍活） | ⬜ 留白 | — |

### 3.4 Inspector 面板（inspector / Swing）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| v0.1 节点头五件套（name/active/layer/tag）+ Transform 字段行 + Tag/Layer 下拉编辑 | ✅ | ✅ 用户实测（2026-10-11） |
| v0.2 Camera 组件接入 + ENUM/COLOR/RECT/LAYER_MASK 类型通道 + 星标即时化（scene.dirty） | ✅ | ✅ 用户实测（2026-10-23） |
| v0.3 GUID_ASSET 资产引用三态只读 + MeshRenderer 组件接入 | ✅ | ✅ 随 M4 Swing 版面验收销账（2026-10-18） |
| v0.7 .shader 资产只读诊断台（注册器第三键；guid 双源解析 + Library 产物 + 属性/Pass 三段表 + 导入缺失诊断态） | ✅ 用户实测（2026-10-25） |
| v0.8 AssetInput 资产通用输入 + 材质检查器 Shader 行换装（Class 类型参数 + 选择窗 + 右区拖放 + guid 三态 wire + setShader 重置默认值 + .mat 即时写回重导；core 补 AssetManager.guidOfPath 反查口） | ✅ 用户实测（2026-10-25） |
| v0.9 材质参数编辑（类型感知控件 COLOR/VECTOR/FLOAT·RANGE/面型 + 防抖写盘重导 + 材质信息分组固定不可折叠） | ✅ 用户实测（2026-10-25） |
| v0.10 GUID_ASSET 通道升可编辑（MeshRenderer mesh/material 行换装 AssetInput：选择窗/右区拖放/None 清空；VO 新增 assetType 声明类型；回写 guid 经 loadGuid 解实例、未索引拒绝、空串=内存创建拒绝；只读前身 GuidAssetField 退役） | ✅ 用户实测（2026-10-25） |
| v0.11 材质编辑即时联动渲染（编辑载体=loadGuid 缓存共享实例优先——命中且 shader 与盘面一致直接编辑场景同一实例、数值/面型即时联动；shader 分歧守卫防旧实例写盘导回旧 shader；~~Shader 换绑不走共享实例走盘面重解析（MaterialResources 按 shader 首绑烤死）~~→**2026-11-10 v0.19 作废，换绑改落共享实例**；追修 GUID_ASSET 回显漏传/显示名去后缀、选择窗 editor 组内置资产过滤） | ✅（2026-10-25） | ✅ 用户实测（2026-10-25） |
| v0.4 M4 Swing 实装（InspectorPanel——Web 期 v0.1~v0.3 通道面 Java 直调重现：swing.inspector 面板层 + widget 控件七件 + VO 引用化 + markDirty 收口 + NodeTransformChangeEvent 定点刷新 + 编辑保护） | ✅（2026-10-18） | ✅ 用户实测（2026-10-18）——含验收期修正：归属校验/Scrollable 容器/节点头 Web 布局回归/折叠头分层 |
| v0.5 检查器注册器（InspectorRegistry——Node+资产统一接管 + 材质只读首期） | ✅（2026-10-21） | ✅ 用户实测（2026-10-21） |
| v0.6 输入交互增强（数字键入即提交不动显示文本保光标 + 文本提交时机归使用方 onInputChanged + label 拖动调值/数字框滚轮调值步长三级） | ✅（2026-10-22） | ✅ 用户实测（2026-10-22） |
| v0.12 .texture 纹理面板（图=AssetInput 换绑即时写回重导/None 合法 + 采样 filter/wrap 下拉防抖写盘 + ~~编辑载体=文本私有实例拍板~~→**2026-11-10 v0.21 作废，改缓存/产物实例**；AssetInput/AssetPickerDialog 升多后缀（Image=[.png/.jpg/.jpeg]））+ 材质贴图行换装内联（行单源=shader 声明） | ✅（2026-10-25） | ✅ 用户实测（2026-10-25） |
| v0.13 GUID_ASSET_LIST 资产列表通道（MeshRenderer.materials 多材质行：行数跟随子网格数、fieldName 编码序号 materials[i] + applyAssetList 整列表 setter 回写 + 列表 setter 查找放宽 + 资产行提交后补拉重建行数；行控件/回显/回写全复用 GUID_ASSET 面） | ✅（2026-10-29） | ✅ 用户实测（2026-10-30，随多材质渲染实机） |
| v0.15 旋转行跳动根治（用户报「调整旋转时跳动、另两个值也变动」；根因=原 XYZ 欧拉规范域 Y∈(-90°,90°) 越界后帧级回显的等价翻转三元组覆盖用户显示值、与提交互为驱动逐帧振荡）：欧拉口径切 Unity 同款 Z-X-Y（RotationMath 换算单点）+ 面板级自旋回声抑制（近期写入环 + 事件原始四元数同旋转判定；随用户实机复验追修判据归一化——首版点积直比 1 误判否致抑制失灵「x 越 -90」）；回归断言 RotationMathTest | ✅（2026-11-07） | ✅ 用户实测（2026-11-07 复验通过——俯仰越 ±90° 拖动/键入不再跳动、另两值不再变；随验两轮追修：口径切换+回声抑制、判定器归一化） |
| v0.16 .scene 检查器收口（2026-11-08：环境设置改挂节点后，场景根行不再显示环境——原 skybox 行与随后的环境组件节均撤出，只留场景分组文件行 + 非当前场景只读态；编辑入口=节点检查器） | ✅（2026-11-08） | ✅ 用户实机验收（2026-11-08） |
| v0.17 节点检查器「添加组件」（面板底部常驻满宽按钮，不随内容滚动 + 选择窗：搜索过滤/候选列表/唯一冲突灰显不可选；候选面=ReflectiveFactory 注册类枚举「Component 子类 + 非抽象 + 贴 @InsHeader」，core 补 registeredClasses 口；添加链=帧边界 addComponent + 置脏 + 面板自拉 + 新分组展开并滚入可见；Inspector_Design §13） | ✅（2026-11-08） | ✅ 用户实测（2026-11-08） |
| v0.18 组件头右键菜单（右键组件分组头弹菜单，当前项=删除组件；required 组件（Transform）置灰、折叠切换改只认左键；core 补 `Node.removeComponent`+`GameScene.onComponentDetached`——即时 onDisable→onDestroy+退注册表（唯一性槽位释放），口径同节点摘出场景（Engine_Scene_Design §2.2/§2.5 v0.7）；移除链=帧边界删 + 置脏 + 面板自拉；测试 SceneComponentTest 两组断言；Inspector_Design §14） | ✅（2026-11-08） | ✅ 用户实测（2026-11-08） |
| v0.19 材质 Shader 换绑落共享实例（修用户报「材质检查器改 shader 后用该材质的物体不变」：`onShaderCommit` 不再走盘面重解析私有实例——换绑落 loadGuid 缓存共享实例、引擎帧首 `setShader` + `requestReconcile`，渲染侧按 builtFromShader 换代退役重建 set2/按新 shader 身份另建 PSO；面板载体与共享实例分歧时按盘面值补齐再收回共享实例；v0.11「换绑例外」口径作废。顺修 `materialSet` 注释陈旧（贴图槽 live 换绑早已随 textureRevision 即时生效）。外部手改 .mat 自动生效仍挂资产热重载批次） | ✅（2026-11-10） | ✅ 用户实测（2026-11-10，改 shader 场景物体即时换模板） |
| v0.20 材质面板装载只走 Library 产物（用户两轮纠偏「应该从缓存获取」「load 都不应该使用文本源，文本源只用于导入器，否则会出现缓存/内存不一致」：`load` 改「伴生 .meta 取 guid → `loadGuid` 取缓存/Library 产物实例」作载体，未导入/产物缺失/损坏=显性诊断态（新增 `material.inspector.missingProduct` 键）、不再回退文本源解析；诊断态重选同文件可重试（`onSelection` 同文件判据改「已持载体才跳过」）；**分歧守卫与 sameShaderGuid 退役**，`onShaderCommit` 不再重解析源文件做回写基线——直接改内存载体 → 导出源文件 → 重导产物，共享实例取用走新增 `ProjectAssetLibManager.loadCache(guid, type)` 只查缓存口） | ✅（2026-11-10） | ✅ 用户实测（2026-11-11，装载改造复验） |
| v0.21 纹理面板装载只走 Library 产物（AGENTS 红线 17 清账：`load` 由 TextImporter 文本源解析改「伴生 .meta 取 guid → `loadGuid` 取缓存/产物实例」；编辑载体=内存缓存共享实例（v0.12 文本私有实例作废——冻结语义已于 2026-10-30 废除）；产物缺失=诊断态（新增 `texture.inspector.missingProduct` 键）可重选重试；采样两下拉即写即生效（revision → materialSet 重建）；图换绑即时生效——`setImage` 置空 GPU 句柄 + revision 自增 → materialSet 退役重建重传，2026-11-12 实机复核销账） | ✅（2026-11-10） | ✅ 用户实测（2026-11-11 装载改造复验；2026-11-12 换图重传复核） |
| v0.22 纹理面板「预览」行（检查器）——引用的 `Image` 有像素即 8 位 RGBA/BGRA 解码 → 等比缩放进 128px 方框显示（1px 描边分辨透明区）；未选图/无像素/非支持格式不出该行（正常域空态不报错）；缩略图后台线程算、图换绑提交后重装刷新（缩略图逻辑 = `widget/ImagePreview`，v0.23 抽公用件） | ✅（2026-11-11） | ✅ 用户实测（2026-11-11） |
| v0.23 图片检查器（.png/.jpg/.jpeg 公用，只读预览台）——`ImageInspectorProvider`（三后缀同 provider）+ `ImageInspectorContent`：伴生 .meta 取 guid → `loadGuid` 取 Library 产物（红线 17，不解析源文件），EDT 组装预览缩略图 + 文件/尺寸(W×H)/格式/GUID/文件大小(人类可读)；只展示不编辑（派生设置归 Texture2D 引用层）；产物缺失/未导入=诊断态（红线 15）；缩略图共用 `widget/ImagePreview` | ✅（2026-11-11） | ✅ 用户实测（2026-11-11） |
| v0.24 cubemap 检查器（.hdr/.pano 公用，只读十字预览台）——`CubemapInspectorProvider`（两后缀同 provider）+ `CubemapInspectorContent`：伴生 .meta 取 guid → `loadGuid` 取 Library `CubemapImage` 产物（红线 17，不解析源文件），EDT 组装六面十字缩略图（标准立方图 4×3 布局）+ 文件/面尺寸/面数/格式/GUID/文件大小；只展示不编辑；产物缺失/未导入=诊断态（红线 15）；十字拼图归 `ImagePreview.cubemapCross`、字节格式化归 `InsFormat.humanSize` | ✅（2026-11-11） | ✅ 用户实测（2026-11-11） |
| v0.26 Layer/Tag 注册表单点 + STRING_LIST / TagListField 通道（下拉选项不再静态缓存，Layer 读 `Layer` 注册表、Tag 读 `TagSettings` 清单；`listRenamable` 区分数组/List 增删） | ✅（2026-11-15） | ✅ 用户实测（2026-11-15） |
| v0.27 条件子组 `@InsFieldGroup` + `@InsSlider` 滑条行（字段取值命中 keys[i] 才内联显示 value[i] 指定的同宿主嵌套参数容器——容器内部 `@InsField` 字段成为「容器.子字段」行，`hostPath`/`parentField`/`showKeys` 随元数据下发、get/set 经容器实例往返，容器为空或 keys/value 不等长或嵌套超 3 层即构建期抛；`ComponentSection` 按父枚举行 `JeSelect` 选中值成对显隐 label 与控件、GridBag 忽略不可见组件即整行塌缩；`@InsSlider` = 「滑条 + 数字框」`JeSliderField`（按注解 step 换算刻度、拖动即提交、双向同步互相抑制上报），贴非 FLOAT 或无 `@InsFloatRange` 即构建期抛。首例 = `Camera.antialiasing` → `TaaSetting`） | ✅（2026-11-15） | ✅ 用户实测（2026-11-15，随相机级 TAA 面板验收） |
| v0.28 条件子组组头可折叠（Unity 口径）——`@InsFieldGroup` 增 `label()`（组头 i18n 键，空 = 平铺无组头）与 `collapsed()`（初始收起）；组首行上方插整行宽扁平组头按钮（`▾` 展开 / `▸` 收起，点击切换组内行显隐 + revalidate），显隐口径 = 父值命中 **且** 未收起；`InspectorReflector` 按 `parentField` 首次出现下发组头防重复 | ✅（2026-11-15） | ✅ 用户实测（2026-11-15：TAA 设置组可点开/收起） |

### 3.5 视图工具（appstate.gizmo / 相机控制 / 网格）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| 编辑器相机控制（RMB 环视+WASDQE 飞行 Shift×3 / MMB 平移 / 滚轮推拉 / Alt+LMB 环绕 / Alt+RMB 推拉） | ✅ | ✅ 响应性验收（2026-09-27；2026-10-04 水平反向修正） |
| 网格辅助线（EditGridAppState + _CamPos 材质下发） | ✅ | ✅ 实跑通过（2026-09-26）+ 编辑器日常 |
| 变换 Gizmo 工具族（三轴视觉 / **柄拾取 CPU 碰撞体（可见几何与拾取体解耦：轴加粗圆柱 / 环解析带 / 中心胖方块）** / 拖拽三段式：移动=平面相交法、旋转=环平面增量夹角、缩放=沿轴比例；hover 高亮 + 几何语义变灰；**几何程序化生成 `GizmoMeshes`（Babylon 规格，原 axisY.smesh 退役）**） | ✅（移动 2026-10-04；旋转/缩放 2026-11-08） | ✅ 用户实测（2026-10-14 移动拖拽；**2026-11-08 旋转/缩放 + 拾取改道 + 三工具同屏修正全项通过**） |
| 场景视图工具栏（Tools 组三工具全可用 + 局部/世界坐标切换（缩放恒局部）；游戏视图同高占位空条） | ✅（旋转/缩放解禁 2026-11-08） | ✅ 用户实测（2026-10-14 移动/坐标空间；**2026-11-08 三钮全可用复验通过**） |
| 视口聚焦（层级双击节点行 / 视口 F 键 → 编辑器相机平滑滑到框住选中物；有网格走世界包围盒、无网格对准位置；姿态不变、手动输入即打断） | ✅（2026-10-24，Editor_Design §10） | ✅ 用户实测（2026-10-24） |
| DebugDrawLine 调试线（编辑器专属世界空间线框：选中 mesh bounds 世界 AABB / 相机视锥 / BoxCollider 贴合盒——组件绘制器查表分派 + 覆盖制 DebugLinePass 插 Transparent 后深度咬合 + 每帧 clear 重提交跟随选中；**着色器 2026-11-07 改走资产导入链**——`debugline.vert/.frag` 源码落 `builtin-asset-editor/debugline`，Pass 经 `AssetManager` 装载） | ✅（2026-10-23，Editor_DebugLine_Design v0.1；shader 路线改向 2026-11-07） | ✅ 用户实测（2026-10-23，清单见该档 §7；**shader 换装 2026-11-07 复验销账**） |
| G-Buffer 可视化调试视图（dbg-2，2026-11-12 落地，编辑器）：顶部菜单「工具 \| G-Buffer 视图」四项单选（关闭/基色/世界法线/世界位置）+ F4 快捷循环；`GBufferViewPass` 覆盖制全屏贴图（内置 `builtin-asset-editor/debug/gbufferview.vert/.frag` 走 SpvShader 导入链，不带光照注入标记）——push 常量 `int mode` 三选一，自建 set0 三采样器（不依赖 set1/set2），1:1 贴编辑器相机视口；仅 HYBRID 档（FORWARD 档菜单项置灰 + F4 提示，切走自动收起）；Engine_DebugTools_Plan §3.5 | ✅（2026-11-12） | ✅ 用户实测（2026-11-12：HYBRID 档四项切换正常、世界位置负值可辨；FORWARD 档菜单项置灰 + F4 提示行） |

### 3.6 资产导入管线（importer / meta / asset）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| .shader 导入（解析 / 注入 / SPIR-V 编译 / Capsule 产物 + 自包含文件头 GUID） | ✅ | ✅ 用户亲测（2026-09-26） |
| .smesh 网格导入（拓扑 / 法线重算） | ✅ | ✅ 同上 |
| .meta / GUID / Library 资产管线骨架 | ✅ | ✅ 随导入链（2026-09-26） |
| SceneImporter（.scene→Library 二进制 + 保存即异步重导；**编辑器装载改走产物——2026-11-10 `JavelinEditor.loadSceneAsset`：ensureImported 对齐新鲜度 → meta 取 guid → reload 回盘取新实例，文本源只喂导入器（AGENTS 红线 17）**） | ✅ | ✅ 用户实测（2026-10-23；**装载改造待复验**） |
| 内置资源释放→索引收口（releaseAll 末 updateIndex——时序坑修复） | ✅ | ✅ 修复实测（2026-10-17） |
| meta 统一与重导检出（.shader/.smesh 落伴生 .meta、guid=文件头镜像；releaser 内容字节比对；needImport 统一 mtime 判定——gizmo 被盒遮挡旧产物坑根治链） | ✅（2026-10-25） | ✅ 用户实测（2026-10-25） |
| **guid 真值单源=伴生 .meta**（2026-10-29 拍板，推翻「文件头真值+meta 镜像」双源：guid 头只剩 src 下 .java 专属；9 内置资源剥头+伴生 .meta 随包释放（guid 沿用原头值零迁移）；BuiltinAssetReleaser 连 meta 一起释放；pipeline libraryFileFor 非脚本按 meta 解 guid——**焦点扫描无限导入循环根治**，Editor_Design §6.2 / AssetReload 档 §5.1 坑点） | ✅（2026-10-29） | ✅ 用户实测（2026-10-29，死循环根治——原场景改 .mat 颜色+切窗复测通过） |
| 文件类型注册器（FileTypeRegistry：类型→图标 + 双击/命令打开分发） | ✅（2026-10-18） | ✅ 用户实测（2026-10-23） |
| 贴图导入 ImageImporter（.png/.jpg/.jpeg → Image 像素资产；ImageIO 同入口；alpha 通道保留修复；image 文件类型/图标，贴图档 §2） | ✅（2026-10-25） | ✅ 用户实测（2026-10-25） |
| 资产热重载基建（**编辑器对象注册表 Walker**——ObjectId 构造回调 registrar + EditorObjectRegistry 弱引用全量扫描 + setter 优先换指针 + 导入事件总线化（AssetImportPipeline 发 AssetImportEvent，AssetReload 档 v0.5）） | ✅（2026-10-30） | ✅ 用户实测（2026-10-30，改 .shader → reimport → 画面当帧变 + F3 计数不涨） |
| **导入期壳管理器 ShellAssetManager**（首启依赖产物竞态修复——文本协议导入期 `@guid` 引用不加载 Library 产物：MetaManager 登记判引用存在 + ReflectiveFactory 造壳 setGuid；AssetImportPipeline 构造去 AssetManager 仅用壳；Editor_Design §6.3） | ✅（2026-11-08） | ✅ 用户实测（2026-11-08，首启重导不再 FileNotFoundException） |
| 自定义 Layer/Tag 设置管线（设置 → 注册表投影） | ✅（2026-11-15 接线：`JavelinEngine` 构造期 `applyLayers`/`applyTags` 投影 + 设置窗改动即时刷新，原「Layer 下拉空」根因消除） | ✅ 用户实机（2026-11-15） |

### 3.7 项目面板（project / Swing）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| Unity 两栏布局（Swing ProjectPanel：左目录树 JTree + 右内容区 JList + 面包屑 + 双击进入 + JSplitPane 分栏拖拽；原 web 版 2026-10-17 落地、随去 Web 化清退） | ✅ Swing 实装（2026-10-18） | ✅ 用户实测（2026-10-23） |
| ProjectTreeSnapshot 全量树直调（仅 Assets/src 两根；.meta/隐藏项过滤；目录优先+名称序；后台线程纯 IO → EDT） | ✅（2026-10-18） | ✅ 用户实测（2026-10-23） |
| 选中直写 EditorSelection project 通道（Node 直持 File；目录变更即上报含面包屑导航——原桥「相对路径上报+闸门」随直调消亡） | ✅（2026-10-18） | ✅ 用户实测（2026-10-23） |
| ctx.project 右键域首期（showInExplorer / copyPath / reimport 三实做 + Unity 壳占位；面板三入口先落选中再弹菜单） | ✅ 命令侧（2026-10-17）/ 面板接入（2026-10-18） | ✅ 用户实测（2026-10-23） |

### 3.8 插件体系与 i18n（plugin / i18n）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| 插件契约（Plugin：namespace/元数据/setup；PluginContext 注册门面含 i18n()） | ✅（2026-10-20，Editor_Plugin_Design §2） | ✅ 用户实测（2026-10-20） |
| ServiceLoader 发现 + editor.core 即插件（EditorCorePlugin + META-INF/services；三个 Setup 迁 setup 经 ctx 收口，旧直调点摘除） | ✅（2026-10-20） | ✅ 用户实测（2026-10-20） |
| 第三方装载管线（PluginClassLoader parent-first / PluginInstance.load 全程不抛 + 失败关 cl 释放 jar 锁 / 一个 jar 一个插件） | ✅（2026-10-20） | — 静态骨架，第三方 jar 实测随后置装载批 |
| PluginManager 宿主管线（classpath 恒先 fail-fast / jar 段 warn 跳过 + FAILED 账本 / namespace 冲突后来者跳过 / 语言包注册先于 setup） | ✅（2026-10-20） | ✅ 用户实测（2026-10-20） |
| 装载接入（ProjectLoadingFrame Engine Main 线程、GradleProject 后资产初始化前；Plugins/ 目录项目级） | ✅（2026-10-20） | ✅ 用户实测（2026-10-20） |
| 插件装载错误显性化（任何插件报错——本体/第三方、发现/装载/冲突/setup——弹错误框显示 namespace+错误信息，确认后关闭编辑器 System.exit；原「第三方 warn 跳过/降级装载」口径作废，Editor_Plugin_Design §3.4） | ✅（2026-10-29） | ✅ 用户实测（2026-10-31） |
| i18n 基建（I18nKey 自持 namespace + text() / I18nScope + EditorLang 门面 / I18n 注册中心：约定路径装载 UTF-8、!key! 兜底不抛、去重 warn、miss/used 采集、setLanguage 启动期锁定） | ✅（2026-10-20） | ✅ 用户实测（2026-10-20） |
| 菜单 i18n 首批（MenuCommand.label()→I18nKey 全链；key=命令 id 域基类默认；渲染点 .text()；lang/zh_cn.properties 36 条，含 create.material 补注册 2026-10-20） | ✅（2026-10-20） | ✅ 用户实测（2026-10-20） |
| 新功能文案随批 i18n（导入进度框 3 条 / 创建着色器弹框 2 条 / 着色器诊断台状态行 5 条随功能批次接 EditorLang，2026-10-27——不再攒批进第二批） | ✅（2026-10-27） | ✅ 用户实测（2026-10-30，随④焦点扫描批次验收） |
| 默认语言 en_US（`lang/en_US.properties` 全量 50 键英文翻译新建 + `I18n.DEFAULT_LANGUAGE` 切 "en_US"——必备默认文件换位，zh_CN.properties（原 zh_cn 同批大写规范）降为可选本地化包，Editor_Plugin_Design §7.1 拍板） | ✅（2026-10-29） | ✅ 用户实测（2026-10-31，随 i18n 全量化批次验收） |
| **i18n 全量化批次**（编辑模块 ~300 条非日志字面量全迁：异常/弹窗/面板与窗口标题/检查器标签与面板/打包日志行；双语言包 zh_CN·en_US 各 354 键对齐；异常面收 I18nKey——LangException 受检基类 + TipException/ShaderParseException 构造器收键；@InsField/@InsHeader/InsEnumLabel label 改语言包局部键；Editor_Plugin_Design §9） | ✅（2026-10-30） | ✅ 用户实测（2026-10-31） |
| 源码机检（CjkStringLiteralCheckTest：CJK 字面量即红，log 行豁免 + 引导期/数据面白名单） | ✅（2026-10-30，Editor_Plugin_Design §4.5-3） | — 随单测任务（:javelin-editor:test 全绿面） |
| i18n 报告导出命令（Tools 域 miss/used 分桶工单）+ 注解层启动校验（§4.5-2） | ⬜ 后置批次（Editor_Plugin_Design §7.2） | — |

## 4. 构建与发布链（跨模块）

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| project-template 游戏模板（quickBuild / GameMain / Game/ 设置持久化 / -PbuildMode） | ✅ | ✅ 随打包链（2026-10-13） |
| GradleProject 构建链（compile / jarBuild 进程编排） | ✅ | ✅ 用户实测（2026-10-13） |
| jlink 裁剪 JRE 运行时（jdk.unsupported 必含） | ✅ | ✅ 用户实测（2026-10-11） |
| 打包对话框（Swing PackDialog：构建形态/启动场景/构建模式/窗口元信息表单 + 实时日志流回显；原 CEF pack.html + /build 桥于 2026-10-17 迁 Swing，构建链逻辑原样） | ✅ | ✅ 构建链三端实测（2026-10-13）+ Swing 迁移用户实测（2026-10-23） |
| JAR 形态产物（Builds/jar，双击可玩） | ✅ | ✅ 三端实测（2026-10-13）；lib 目录路径错位修复（2026-10-17） |
| AOT 形态（native-image 原生 exe / 外置 DLL lib/ / AotGameMain / reflect-config / resource-config） | ✅ | ✅ 三端实测（2026-10-13，AOT/JAR/编辑器一致） |
| javelin-ast ReflectiveProcessor（编译期生成 reflect-config.json，core/game 分目录） | ✅ | ✅ 随 AOT（2026-10-13） |
| 内置资源索引分模块生成（core / editor 各一份 `builtin-asset.index`，释放器按 `ClassLoader.getResources` 枚举合并释放；引擎级内置资产 `builtin-asset-core` 2026-11-07 迁回 `javelin-core/src/main/resources`，core 测试侧 `testImplementation project(':javelin-editor')` 反向依赖随批摘除） | ✅（2026-11-07） | ✅ 用户实测（2026-11-07，编辑器释放+导入链与 core 测试装载全过） |

## 5. 支撑模块

| 功能 | 完成状态 | 验收状态 |
|------|---------|---------|
| javelin-tool（DebugText 字库光栅化 / shaderc 编译调用） | ✅ | ✅ 字库生成链（2026-09-27） |
| javelin-log（日志实现） | ✅ | — 支撑设施，随全链使用 |
| logback 文件输出启用（info/error 双 rolling appender：单文件 20MB 切分 + info 保留 10 天/512MB、error 仅 ERROR 保留 30 天/256MB + gzip；运行时 logs/ 入 .gitignore） | ✅（2026-10-30） | ✅ 用户实测（2026-10-30，logs/info、logs/error 生成） |

## 6. ⏳ 待验收挂账一览

> 已落地、用户实测未做——验收后翻状态并从本表移除。
>
> **当前挂账：光追 B0~B9 全链（B8 降噪已并）+ DDGI 退役批（2026-11-28 两批更新）；2026-11-29 像素域 RTGI 清场退役（用户拍板「历史代码该删的删」——RTGIPass/rtgi.compute/低分缓存/降噪链两低分模式全删，消费契约面（binding13 槽/rtgiParams/giSkyRadiance）保留待 UE 供给链 U4 回填；RTGI 档清场期 = 间接光黑 + 桥 warn；L3 自发光复验随批回归——emissive 项落 hit lighting 档进 U4+；方案 `Engine_Lumen_Plan.md` v0.13 含 UE 源码审校勘误 §9.7）**——`REND-21-A cutout`、`REND-21-C1 PCSS`、`REND-21-B 逐级联剔除`、`DBG-03 阴影图视图`、`REND-13 光照 gizmo` 已实机通过（2026-11-26），`REND-21-C2 接触阴影`降级为实验项；**P4-05 DDGI 已整体退役（2026-11-27，见下方退役条目）**，光追 B5~B9（阴影/GI/反射主链消费） + **B8 时域降噪**与退役删除批已编译实跑；首轮实机暴露十一个真 bug 已全修（2026-11-28 两批：TLAS 实例 0 / AS usage 位 / 构建屏障 / 降噪链 ping-pong 静默退化 / 反查可见性比对 / GI 分辨率口径 / 实例掩码口径对齐 CSM / 描述符集分代缓存 / **GI 天光断供（`Environment.giSkySetting` 独立来源 + `giSkyRadiance`，RTReflectPass 同修）** / **sunVisible tMax 150**——见 `Engine_RayTracing_Plan.md` §3.15；⑩⑪ 已实机确认生效（RenderDoc push 导出核对 + giSky 0.3 亮度回落），**剩余「换视角 uGi 明暗重排」定性为屏幕反查视角相关设计缺陷非 bug**——根治归 REND-23-D + B8 降噪链修复两前置）；**2026-11-28 第三批：TLAS 实例矩阵转置根因修复（Pitfalls #48，几何全塌原点、唯原点旁物体挡射线）+ rtgi 采样 Cranley–Patterson 抖动（弧带根因）+ RenderDoc 逐 Pass 调试标签基建——RT 阴影 100% 档与 RTGI 用户实机验收通过（盒内/结构/外部投影恢复、GI 墙面渗色出现），主链 B0~B2/B5/B6/B7/B8 随之通过；B3/B4 调试视图与 B9 反射档本批未单独验**；**2026-11-28 第四批：B8 降噪链三坑连修（gUV 少×2 = 时域永不收敛 / 反射可分离抖动条纹 / 历史断档读未定义显存，Pitfalls #49~#51）+ cameraMoved 闸门摘除——GI/反射时域收敛用户实机验收通过（Temporal 静止收敛、反射 raw 雪花化、首开 UNDEFINED 消失、反射平滑），B8 正式生效**；**2026-11-30 B5/B9 退役批**：B5 光追阴影 / B9 RT 反射全链退役删除并用户实机验收（拍板「先删除，等 Lumen 重构」）——主光收敛纯 CSM+PCSS，环境镜面暂空缺、归 Lumen U4 命中采样 `FinalLightingAtlas` 重建；消费契约面保留（`rtParams`@672/`reflectParams`@704 槽、set1 binding12/15、占位图，x 恒 0 零重导），`RTDenoiser`+`rtdenoise.compute` 同日追删（原「留 U5」作废，U5 届时按 UE 源码取证重写）、`RayTracingScene`+材质代理表留 U4 hit lighting 回退（档 `Engine_RayTracing_Plan.md` v2.2）。
>
> - **2026-11-27 光追 B8 时域降噪落码（P4-06 收官批）**：GI（B7）与反射（B9）共用降噪链——`core/rt/rtdenoise.compute`（temporal = 重投影采上帧历史 + 离散度判据 + 年龄自适应 α；atrous = 5×5 十字保边两迭代）+ `RTDenoiser` 共享执行器 + 每视口 ping-pong 历史两代/中转一张（`RenderingSystem.rtDenoise*` 纹理族）；重投影矩阵（`prevJitteredViewProj`）与失效判据（断帧/相机移动）同 TAA 源；着色端消费点与 set1 绑定零改动。`rtdenoise.compute` 已过 glslc，Java 侧待编译；**须导入新资产**（`.shader` 重导并入既有批次，本批不动注入器）。档 `Engine_RayTracing_Plan.md` v1.5 §3.13。
>
> - **2026-11-27 DDGI 整体退役（P4-05，整链删除）**：用户拍板「DDGI 全部退役。该删的都删了」「不用考虑历史数据问题」。删除面 = `render/ddgi` 包（探针网格/atlas/体素场/体素化/探针 Pass/签名门控）+ `MeshVoxelGeometry` + `DdgiSettings`（项目设置组与场景条件子组两处）+ `InsEnumSkip` 注解与检查器支持 + set1 binding8/9/10 + `DDGI_BLOCKS` 注入与光照环境项 DDGI 分支 + `AmbientMode.DDGI` + `Environment.ddgiSetting`/`rtgiPercent` + 编辑器探针视图三件套（F5/菜单/atlas 直显）+ `voxel/`（`voxelize`/`ddgi_trace`/`ddgi_update`）与 `ddgiView.frag` 资产 + `DdgiProbeGridTest`/`DdgiAtlasTest` + i18n 全键 + DebugText 行号收敛（阴影图/光照 gizmo/光追直显各前移一位）。环境光 GI 供给收敛 = `AmbientMode` 三档 `OFF/CONSTANT/RTGI`（RTGI 档派生光追 100/0）。**验收口径**：编辑器启动无 DDGI 相关报错、环境光三档正常切换、F5 已无（阴影图 F6 等菜单仍全）、着色器重导后画面常量/RTGI 两档正确。档 `Engine_DDGI_Design.md` 头部退役横幅。
>
> - **2026-11-25 阴影 L4 + 光追 B0~B3 批次（编译已过、逐项实机验收中）**：①REND-21-A cutout ✅（`_AlphaCutoff=0.5` 时表面与地面影子同形镂空、α 阈值两侧正确、回 0 无残留；`Engine_Shadow_Cutout_Design.md` v0.3 §9.1）；②REND-21-C1 PCSS ✅（软化核由 MJP 4/9 tap 改为黄金角螺旋 16/24 tap，`softness` 梯度带消失，用户「看起来柔和多了」；`Engine_Shadow_PCSS_Design.md` v0.3 §9.1）；③REND-21-C2 接触阴影 **降级为实验项**（默认强度 0 + 4m 近景门控；单帧全分辨率屏幕步进在平地/凸面上的条带随相机游走属路线固有，画质版挂 REND-21 后置重做；`Engine_Shadow_Contact_Design.md` v0.5 §7.3）；④REND-21-B 逐级联剔除 **✅**（纯性能项，无开关恒执行；实机 = 距离 80 末级 `9/9`、临时调 1m 时 `0/9` 证裁剪盒判定生效、回 80 画面无缺块与上一批一致；`Engine_Shadow_CascadeCull_Design.md` v0.2 §7）；⑤DBG-03 阴影图视图（F6）**✅**（三态正常、四象限分色齐全；随修「直显只铺 atlas 左上角」与「push `vec4` 16B 对齐错位致全黑」两处，`Engine_DebugTools_Plan.md` v0.8 §3.6）；REND-13 光照 gizmo **✅**（菜单「工具 \| 光照 gizmo」两态、灯位/朝向线框可见、第 12 行灯数，用户「光照 gizmo 没有问题」；`Engine_DebugTools_Plan.md` v0.10 §3.7）；~~DDGI 探针视图（F5）~~ **随 DDGI 退役（2026-11-27 整件删除；曾于 2026-11-26 实机验收通过）**；⑥光追 B0~B3 **暂不可验**（`TLAS 构建: 实例 0`——`RayTracingScene.build` 的 `renderingSystem.renderers()` 过滤为空；另有两组 VVL：`VUID-vkCmdDispatch-imageLayout-00344`（`RayTraceViewPass` 未对 G-Buffer 世界位置 `addTextureRead`）、`VUID-vkUpdateDescriptorSets-None-03047`（切主光态原地 update 在用 set））。
>
> - ~~DDGI B2 数据面已关账 / B3 消费面已落码待实跑（P4-05，2026-11-21）~~ **⛔ 2026-11-27 随 DDGI 整体退役，本条作废**——整链删除与验收口径见上方退役条目；历史排障实录留档 `Engine_DDGI_Design.md` §13。
>
> - ~~**RHI 格式能力查询与创建期 fail-fast（RHI-15 + RHI-08）**~~ **✅ 2026-11-21 用户实机验收**（`FormatCapabilityTest`：8 格式能力表 + 7 条必支持断言全通过、负例创建期抛 `IllegalStateException`；设备 AMD Radeon 780M。快照要点：`R32_UINT` color=true/blend=false/linear=false，`D32F` depth=true/storage=false）。口径 `RHI_Texture_Types_Design.md` v0.5 §7。
>
> - ~~**SSAO 噪点修复（BUG-12）**~~ **✅ 2026-11-21 用户实机收口**（「看起来比之前好，先这样」）：可分离两遍双边模糊（水平/竖直各 9 tap，支撑 9×9）+ 深度容差 `sigmaZ` 自适应（`max(radius×0.5, 1.5×本轴纹素视 z 步进)`）+ AO 深度偏置自适应（`max(bias, 1.5×邻域视 z 步进)`）+ AO RT `R8_UNORM`→`R16_SFLOAT`；新增第三个半分辨率 AO RT（index 2 = 竖直模糊结果）。口径 = `Engine_SSAO_Design.md` v0.6 §10.3；**未做项已转 `Engine_Backlog.md` REND-22**（采样数可配 16/32/64 + 深度感知上采样）。
>
> - **2026-11-21 验收销账**：①**BUG-11 接触漏光修复**（§2.4 行）——注入段 `javelinCascadeShadow` 的 `refZ` 加固定半纹素外扩 `0.5/(atlasSize/grid)` + `ShadowSettings` 五项缺省重标（`pcfRadius`0.6 / `refDepthOffset`0.02 / `biasSlope`0.6 / 级联 4 / 距离 80）；验收前置 = 重导全部 `.shader` 与内置 `lighting.frag` + 项目设置「阴影」组恢复默认；用户实机「没问题了」。口径 = `Engine_Shadow_Quality_Design.md` v0.7 §9.6。②**体素 AO 退役批**（本表下方退役行）——整链删除（`render/voxel` 包、三个 compute、`VoxelAoSettings`、注入器 `javelinVoxelAO` + set1 binding8/9、`tools.voxelAoRebuild` 命令、项目设置组、i18n 键）；验收 = 编译通过 + 运行无残留引用、环境项回到 `ambient.rgb * ambient.a`、旧档多余键被忽略；用户实机「没问题了」，状态由「待编译验收」转 ⛔ 退役关账。
>
> - ~~**体素化 AO（`render/voxel` 域 + 编辑器设置组，四期 P4-17）**~~ **⛔ 已退役并整链删除（2026-11-20）**：用户拍板「有 SSAO 目前够了」——批 A~D 曾落码（`dc1e9e0`）但批 E 未收，连同 `MeshVoxelGeometry` / `VoxelGrid` / `VoxelizationPass` / `VoxelAoPass` / `VoxelAoDebugReadback` / `VoxelAoSettings` / 三个 compute（`voxelize`、`voxelAO`、`voxelAOBlur`）/ set1 binding8/9 / `javelinVoxelAO` 乘算 / `tools.voxelAoRebuild` 命令 / 项目设置「体素化环境光遮蔽」组 / i18n 键 全部移除。环境遮蔽现由 SSAO 一层承担；DDGI（P4-05）若走体素 DDA 投射线，体素化在其内部按「静态集过滤 + 动态 tile」重建（设计输入见 `Engine_Backlog.md` BUG-13 历史备注）。代码取回：`git show dc1e9e0:<path>`。**2026-11-21 用户编译 + 实机确认「没问题了」→ 退役关账**。
>
> - ~~RHI 纹理种类底座（RHI 域，⑥ P4-05 / P4-17 前置）~~ → **2026-11-18 验收通过**（§1 行已翻 ✅）：`TextureTypesTest` 3D 16³ 逐体素 + 2D 数组逐字节两条读回全一致、3D 采样画面 XOR 图案；编辑器常规画面与 TAA 零视觉差异、`[VVL]` 零 ERROR（无 `oldLayout` 不匹配）；`ComputeSsboTest`/`CubemapTest` 回归正常；补 `TextureDescShapeTest`。**随验收修**：测试件图形段原取 z=0.5 撞上 z=7/z=8 互补层（`v8 = 7 - v7`）被三线性平均成恒 0.5（整屏中灰，非链路缺陷）→ 改取第 7 层体素中心。口径 = `doc/RHI_Texture_Types_Design.md` v0.3 §5.1。
>
> （**2026-11-16 验收销账：常量环境光（四期 ④ P4-04 步骤一）+ 非光照材质语义（⑤ P4-08）**——用户实机「环境光没问题」「非光照材质 看起来也没问题」。④ = `Environment.ambientMode`（`OFF` / `CONSTANT`）+ `AmbientSetting`（颜色 + 强度 0~8）→ `SceneRenderBridge` 每帧推送 → `LightingParamsBlock.ambient`；`OFF`/无环境组件 = 纯黑（与三期基线逐像素等价），步骤二 SH9 已挂后置候选。⑤ = `.shader` 顶层 `LightingModel`（单一封闭轴 `Lambert` 缺省 / `Unlit`）+ `Shader.lightingModel` + `RenderList.unlitOpaque` + 新 `UnlitForwardPass`（HYBRID `…→Skybox→Unlit→Transparent`）+ 注入器按模型取块集（`Unlit` 跳光照段）+ `default.shader` 改 Unlit；`Lit` 资产行为不变。余项（`.shader` 诊断台「光照模型」只读行 / Unlit 示例资产）登记后置。设计 = `Engine_Lighting_Design.md` v0.11 §3.3 / `Engine_Material_LightingModel_Design.md` v0.3。）
>
> （**2026-11-14 验收销账：阴影质量分级 步骤一（一-A 品质档 PCF / 一-B bias 调参面 / 一-D 设置窗口）**（§2.4 行）——四期施工序 ② 首件：`ShadowQuality`（硬影/软影低 4 tap÷16 复现 3×3/软影高 9 tap÷144 复现 5×5）+ `ShadowSettings` 六参数 + `LightingParamsBlock.shadowParams` 扩块（@400，实需 416B ≤ 512 步长）+ 强度/参考深度偏移（`ShadowMath` 回填光空间 z 范围折算）+ `ShadowPass` bias 取设置并整批重建 PSO（旧管线两帧退役）+ 项目设置窗口「阴影」组 + 启动读盘/写盘 + 双语键。**验收口径 = `Engine_Shadow_Quality_Design.md` §9.3**：默认档软影边缘无阶梯、硬影档与三期基线等价；强度 0 = 视觉等同关影；PCF 半径/参考深度偏移即时生效；改 bias 两项画面即刻变化；双视口不串、overlay 不受影响；重启保持；`logs/error` 零 ERROR。用户实机 2026-11-14 验收通过（「看起来没问题，我验收了」）。**随验修**：注入段首版把 Babylon 的标量「1/边长」写成 `vec2` → 5×5 档 `vec3 * vec2` 被 shaderc 拒（3×3 档 `vec2 × vec2` 静默改义）——改标量 `texelSize = 1/texSize.x` 后导入通过（档 §9.2）。**一-C per-object 2026-11-14 同日验收**（§2.4 行）：`castShadow`/`receiveShadow` 补 `@InsField` + `receiveShadow` 双档承载（FORWARD push @68 / HYBRID `albedo.a`）+ 随验两修（坑 #39 `RenderObject` 换代缓存致运行期切换不生效、#40 阴影盒只收 caster 致影子被裁）。**步骤二 CSM 2026-11-14 同日验收（P4-03 关账）**：`ShadowMath.buildCascades`（lambda 切分 + 逐级联球拟合方形盒 + 纹素吸附）+ per-view 阴影资源族（atlas）+ `ShadowPass` 逐视口单 Pass 逐级联切象限 + UBO 扩块（656B/步长 768）+ 注入段级联选择 + atlas 象限 + 相邻级联混合带 + 设置窗口级联三项。**验收口径 = `Engine_Shadow_Quality_Design.md` §9.5**：级联数 1 与步骤一形态一致；2/4 近处更实远处不劣化；边缘不抖、接缝无硬线、超距恒受光；设置即时生效；双视口不串；`logs/error` 零 ERROR。用户实机 2026-11-14 验收通过。余步骤三可选收尾。）
>
> （**2026-11-14 验收销账：SSAO（步骤一 + 步骤二）**（§2.4 行）——四期施工序 ① 首件：`SsaoPass` 三覆盖制 Pass（AO 计算 / 双边模糊 / 合成）、不读深度改读 G-Buffer 世界位置+法线（仅 HYBRID）、半分辨率 `R8_UNORM` AO RT 族、`PostProcessNode.order()` 排序声明、`JavelinSetting.ssao` + `SsaoSettings` 三参数接项目设置窗口、FORWARD 档忽略并 warn。**验收口径 = `Engine_SSAO_Design.md` §9.3**：默认关逐像素不变；开后有接触阴影、平面不脏、天空不暗、**模糊后无可辨噪点**（步骤一无模糊的噪点为设计内，步骤二消除）；三参数即时生效；双视口不串、overlay 不受影响；先开 Bloom 再开 SSAO 时 AO 仍在 Bloom 前；重启保持；`logs/error` 零 ERROR。用户实机 2026-11-14 验收通过。）
>
> （**2026-11-14 验收销账：项目设置窗口 + 后处理参数可配**（§2 行）——非模态「图形\|后处理」设置窗口（`ProjectSettingsWindow`，Edit → Project Settings）；后处理参数常量→push（`PostProcessSettings`）、`BloomPass`/`TonemapPass` push 扩宽、`PostProcessSetup` 参数下发、编辑器启动读项目文件。**验收口径 = `Editor_ProjectSettings_Design.md` §3/§4**：窗口开合、两个开关与各参数即时生效、背景色即时、关窗重开值保持、重启编辑器仍保持、打包运行时一致、`logs/error` 零 ERROR。用户实机 2026-11-14 验收通过。）
>
> （**2026-11-14 验收销账：后处理链（步骤一 HDR + Tonemap / 步骤二 Bloom，独立开关）**（§2 行）——`lightingRT` + `sceneColorTarget` + 链展开 + `TonemapPass`（高光肩部）+ `BloomPass`（4 级降采样/帐篷核/上采样累加）+ `bloomRtFor` + 设置/菜单开关（「工具｜后处理」「工具｜泛光（Bloom）」）。**验收口径 = `Engine_PostProcess_Design.md` §9.4（步骤一）/ §9.6（步骤二）**：步骤一默认关逐像素不变、开后高光肩部压缩不爆白；步骤二两开关四态、亮部发光暗部不受影响、双视口不串、帧率达标；**主口径混合管线**（前向实现先不管）、Scene+Game 双视口不串、Gizmo/调试线/调试视图不被覆盖、`logs/error` 零 ERROR。用户实机 2026-11-14 运行通过。）
>
> （**2026-11-12 验收销账：dbg-2 G-Buffer 可视化调试视图**（§3.5 行，编辑器归属）——顶部菜单「工具 \| G-Buffer 视图」四项单选 / F4 快捷循环，把编辑器相机视口的 G-Buffer（albedo / 世界法线 / 世界位置）贴屏；仅 HYBRID 档（FORWARD 档菜单项置灰 + F4 提示）。**随验修**：世界位置原「xyz 直传」在 UNORM 缓冲把负值钳成 0（负坐标全黑看不见）→ 改带符号线性重映射 `p/(2·RANGE)+0.5`。验收口径 = `Engine_DebugTools_Plan §3.4`；用户实测：HYBRID 档四项切换正常、世界位置负值可辨。）
>
> （**2026-11-12 验收销账：dbg-1 校验层消息回调**（§1 行）——`JavelinSetting.engineDebug` + 无校验层 fail-fast + DebugUtilsMessenger 路由 logback（`[VVL]` 前缀）。验收口径见 `Engine_DebugTools_Plan §2.3`；用户实测：启动正常、`logs/error/error.log` 零 ERROR（仅余退出期对象泄漏 BUG-09，属另笔账）。**「违约现形」能力同日实证**：首次接上即刷出五连报，据此定位坑 #37（backbuffer 起手布局谎报 + `uploadTexture` 未回迁 `SHADER_READ_ONLY`）与坑 #38（LWJGL `VkSubmitInfo.waitSemaphoreCount` 未设 → wait 列表被驱动整条忽略），两条 `vkCmdDraw-None-09600` 与 acquire 三连环全消。残留账（RHI-10/11/12、BUG-09）在待办总账。）
>
> （**2026-11-10 销账**：HYBRID 档 / Deferred 复用（三期批次④-B）——用户实机 HYBRID 光照正常、与 FORWARD 两路一致；随验坑 Pitfalls #35（set0 相机块 stageFlags VERTEX-only，LightingPass fs 读 cam.view 越权读零全黑——修=ALL_GRAPHICS 超集）；遗留口径=非光照材质（default.shader）HYBRID 档 albedo 仍乘光照（无灯=黑，Deferred 物理正确），「直读 albedo」契约归四期材质专档。§2.4 行已翻✅；设计=Engine_RenderPipeline_Design v0.6、Engine_Lighting_Design v0.10。）
>
> （**2026-11-08 三批同日验收销账**：①节点检查器「添加组件」v0.17（§3.4 行翻✅）；②组件头右键菜单 / 组件移除 v0.18（§3.4 行翻✅）；③耗时操作指示器 TimeConsumingDialog（§3.1 行翻✅）——设计=Inspector_Design §13/§14、Editor_Swing_Design §4.3 v0.2、Engine_Scene_Design §2.2 v0.7。**遗留**：耗时指示器的调用点（焦点扫描 / 工程加载链 / 打包构建线程三候选）仍未接入，属后续动作。）
> （**变换 Gizmo 旋转/缩放 + 几何程序化 + 柄拾取改道 2026-11-08 用户实测全项通过、销账**——验收状态见 §3.5 两行；设计=Editor_Design §10、Engine_Picking_Design v0.2。）

（**内置资源归属迁移整批 2026-11-07 用户实测销账**——步骤一：`builtin-asset-core/`
（mesh/shader/shadow/skybox）从 editor 模块整体迁回 `javelin-core/src/main/resources`，
索引生成分模块（core / editor 各一份 `builtin-asset.index`），core 测试侧
`testImplementation project(':javelin-editor')` 反向依赖摘除；步骤二：内嵌 spv 三件全迁
源码导入链——pick（→`builtin-asset-core/pick`）、DebugText（→`builtin-asset-core/debug`，
含**新资产类型 `.chars`** 字库字符集源 + `BitmapFont`/`BitmapFontImporter` 烘焙链）、
DebugLine（→`builtin-asset-editor/debugline`），javelin-tool 三个生成 CLI 全清退、回归纯库。
验收口径 = 编辑器开项目内置资产释放并经导入链出 Library 产物、视口拾取 / F3 调试文本
（含汉字）/ 调试线实机正常、core 测试装载链通过。细则见 Skybox 档 §8 / Picking 档 §5 /
DebugText 档 §4 v0.2 / DebugLine 档 §3.5 / Editor_Design §2。）

（检查器旋转行跳动根治 2026-11-07 用户实机复验销账——俯仰越 ±90° 拖动/键入不再
跳动、另两值不再变；两轮修法（欧拉口径切 Unity 同款 Z-X-Y + 面板级自旋回声抑制，
含随验追修：判定器按模长归一、判定数据源改事件原始四元数）与根因存档
Inspector_Design v0.15。）

（三期批次④-A 主光阴影 ShadowPass 单张硬影 + 两散件 2026-11-01 用户实机验收
销账——主光投影正确/调 castShadow 即时增减投影物/透明物不投影不接影/Scene-Game
双视口不掉影/阴影图分辨率切档即时重建；随批拍板改向：深度比较采样器 LINEAR 换装
NEAREST（实机边缘块状锯齿反馈，PCF 软化归四期）；散件两枚同批验收：project.create.scene
创建场景命令（创建即切换 Unity 口径）+ 启动场景记忆写环（重启恢复上次场景）。细则见
Roadmap 三期条目与光照档 §4.5.1/§9 批次④-A 行 v0.8。）

（三期批次③ cluster 构建 + Forward 着色消费 2026-11-01 用户实测全项
销账——三型灯明暗正确/光圈软化认可（距离窗换 Unity URP 口径）/Scene-Game 双视口各自
光照（批次②首视口挂账销账）/单测全绿（ClusterBuilderTest + ShaderImporterTest）/
**40 盏 HSL 彩色点光压力场景帧率稳**（压力场景随验生成进 test 项目 default.scene，40 灯
网格铺 plane 彩色混光）；随验四坑排障入 Vulkan_Pitfalls #29、ambient 纯黑拍板（Unity
口径）。细则见 Roadmap 三期条目与光照档 §9 批次③行 v0.7。）

（三期批次② 光数据模型 2026-10-31 当日用户实测销账——菜单挂灯（三型）+ 检查器编辑
+ getSun 主光自动裁决换位 + F3 行 8 灯数；单测全绿（LightCollectorTest + GameSceneTest
灯用例）；随验收过程三笔拍板改向：isMain 显式标志推翻改 getSun 自动裁决（对齐 Unity）、
灯族子类化（不支持切换类型）、@InsHeader 子类显式贴法契约 + 图标彩色规则立定——细则见
Roadmap 三期条目与光照档 v0.6。）

**历史注**：二期 ①~⑧ 2026-10-30 全清零；开源前置批 Ⓐ 包名迁移+版本 `0.1.0-SNAPSHOT` 定版 2026-10-31 用户实测销账——test 全绿 + mavenLocal 重发新坐标 + 编辑器新建项目/打包三端实机与改前一致，细则与坑点见 `doc/Engine_Roadmap_Progress.md` §6 构建链归档；三期批次① RHI SSBO/compute 底座 2026-10-31 当日用户实测销账（ComputeSsboTest 全环 + ComputeShaderImporterTest 绿；两坑入 Vulkan_Pitfalls #27/#28）。

**二期挂账历史（①~⑧全销账，保留记录）**：

~~①两个 Demo 回归（SceneRenderDemo·MultiCameraDemo——Texture2D 引用层改造回归；单测面已全销：
ShaderParserTest / Texture2DTest 2026-10-30 跑绿，随绿修复三笔——ShaderParser Range
外层括号漏吞（实现）、float[] 断言须 assertArrayEquals、Blend alpha 通道期望写反；另
GameSceneTest 两用例期望错、MaterialTest setShader 旧口径断言，均为「实现/拍板已改、测试
没跟上」的「写下即未跑绿」——**教训：批次收口必须整套 test task 跑绿，不挑用例跑**）。~~
**2026-10-30 用户实测销账：两 Demo 画面与改造前一致（分屏/旋转/透明混合/贴图正确）——
程序化直构造贴图路径（`new Texture2D(Image)`）引用层回归闭环。**

~~②资产热重载批次①（2026-10-27 落地，Engine_AssetReload_Design v0.3/v0.4——invalidate/reload
+ 反射 Walker（含 Material 补默认值后处理）+ requestReconcile 孤儿回收 + AssetReloadService
手动 reimport 链 + 材质面板 AssetReloadedEvent 最小钩子；**2026-10-29 拍板收窄只 shader**
（.mat/.texture/.smesh/像素源摘出 reload 链「后面再加」，外部手改 .mat 不自动生效——
材质编辑走检查器内存操作即时生效）；验收清单见该档 §9：改 .shader → 选中 reimport →
画面当帧变 / 同名参数用户值保留 / F3 存活计数不涨）~~ **2026-10-30 用户实测验收销账。**

~~③坏 shader stub 产物 + 渲染回退默认 shader（2026-10-27 落地，Engine_Material_Design
v0.3——Shader.isValid 判据 + ShaderImporter 编译失败落 stub + DefaultShader 门面渲染链
回退（bridge.sync/materialSet/pipelineFor）+ 修复后热重载 walker 换代恢复；验收：改坏
.shader → reimport → 画面回退默认紫色 + 诊断台坏态 + 创建命令弹框；修复 → reimport →
画面恢复）~~ **2026-10-30 用户实测验收销账。**

~~④焦点扫描资产刷新 + 导入进度模态框（2026-10-27 落地，Engine_AssetReload_Design §5.1——
主窗口重获焦点 → EditorFocusGainedEvent → AssetReloadService 后台 refresh() 扫描自动导入
（Unity Auto Refresh 口径）→ 有待导入弹 ImportProgressDialog 模态小框（Timer 轮询在途数
自动关）；验收：外部改 .mat/.shader/贴图 → 切回编辑器 → 自动生效（模态进度框闪现），
自身保存不误触发）~~ **2026-10-30 用户实测验收销账。**

~~⑤L1 场景级 raycast（2026-10-28 落地，Engine_Collision_Design v0.2 §10——Physics 静态门面
（raycast 最近命中 + raycastAll 全命中；maxDistance/layerMask 参数，Unity 口径——同日
Ray.limit 方案短暂落地即回退）+ RaycastHit + Scene.getColliders 注册表投影 + 引擎 setScene
接线；随批相机链 Scene.getMainCamera（Unity Camera.main 口径）+ JavelinEngine.mouseRay
（窗口尺寸+鼠标坐标组装））~~ **2026-10-30 销账：PhysicsTest 14 用例 + GameSceneTest
主相机用例全绿（含随批两处期望值修正——首帧即驱动 start/update，设计档 §4 口径）；
mouseRay 归运行时装机验证（后置）。**

~~⑥Mesh 子网格 + MeshRenderer 多材质（2026-10-29 落地，Engine_Assets_Design §2.9 /
Engine_Scene_Design §5.1 v0.5 / Inspector_Design v0.13——SubMesh 区间列表 +
setSubmeshes/getSubmeshCount + 上传校验 + RHI drawIndexed 三参 firstIndex + 每
(renderer, 子网格) 一 RenderObject + 缺失位 DefaultMaterial 兜底（**语义变化：原
material null 不渲染作废**）+ .smesh [SUBMESH_N] 段（与 [INDEX] 互斥）+ 检查器
GUID_ASSET_LIST 多材质行 + getMaterial/setMaterial 兼容门面 + 旧 .scene material 单键兼容）~~
**2026-10-30 销账：MeshSerializationTest + SceneSerializationTest 单测绿 + 编辑器实机
（两子网格各按材质渲染、缺材质位默认材质可见）——验收揪出并修复文本列表 guid 引用
硬编码 Asset.class 崩（TextImporter 走对象头泛型类、TextExporter 写具体类名，同
readSerializable 2026-10-04 坑复发）+ default.scene 5 处文本头手迁 Asset→Material
（用户拍板方案 B：不做代码兼容旧头）。**

⑦guid 真值单源=伴生 .meta（2026-10-29 落地，Editor_Design §6.2——用户拍板：只有
src 下不需要 meta、guid 头只剩 src 下 .java、内置资源生成 meta 一起释放）：9 个内置
源文件剥 guid 头 + 同目录随包伴生 .meta（guid=原头值——既有引用零迁移）；释放器连
meta 一起释放（首次拷 meta+补默认导入设置，包缺 meta 抛错显性化）；管线
libraryFileFor/ShaderImporter/SimpleMeshImporter/AssetInput/ShaderInspectorContent
全部收敛 meta 单源；MetaManager createNewMeta 一律随机 guid + updateIndex 去头兜底
分支。**起因=焦点扫描无限导入循环**（改 .mat 颜色触发：无头 .shader 恒判未导入 +
模态进度框夺焦/还焦反馈环，AssetReload 档 §5.1 坑点存档）；验收 = 实机：首启释放
内置 meta 无报错 / 焦点反复得失不再循环导入 / 场景里内置资产（default/gizmo/
editor-grid）引用不断、画面正常 / ShaderParserTest 回归——**2026-10-29 用户实测
销账（死循环根治，原触发场景复测通过）**。

~~⑧资产热重载注册表流派 + 运行期可变 + Cleaner 重构（2026-10-30 落地：
**① Walker 改对象注册表全量扫描**（ObjectId 构造回调 registrar + EditorObjectRegistry
弱引用收拢 + setter 优先换指针 + Material 保参退回 setShader，AssetReload 档 v0.5）；
**② 导入回调总线化**（AssetImportPipeline 删 ImportListener，改发 AssetImportEvent）；
**③ Texture2D 冻结废除 + revision**（贴图档 v0.3 §8）；**④ Material.setShader Unity 保参
+ textureRevision**（材质档 v0.5 §3.3）；**⑤ Cleaner Registration 合一**（手动/Cleaner 共用
两帧队列 + device.dispose flush + compute layout 补注册，Vulkan_Pitfalls #26 + RHI 进度档）；
**⑥ logback 文件输出启用**）~~ **2026-10-30 销账：改 .shader → reimport → 画面当帧变 +
F3 存活计数不涨 / 运行期 setImage/setFilterMode 即时生效 / Texture2DTest·MaterialTest
回归绿（MaterialTest 旧「重置默认」用例随保参拍板重写为三分支用例）/ 实机 resize 与热刷
无显存增长 + logs/ 生成——单测+实机全过。**

2026-10-25 用户实测销账 2 笔（状态已翻入各模块表）：①贴图导入管线 v0.1（§2.5/§3.6
——Image 像素资产 + Texture2D 三层改造 + ImageImporter + alpha 修复）；②纹理资产
v0.2（§2.5/§3.2/§3.4/§3.6——project.create.texture + TextureImporter + .texture
面板 + AssetInput 多后缀 + 材质贴图行换装内联）。连串追修随批验收：NewShader
_MainTex 属性、ShaderParser 2D 死分支、GuidHeaderManager 二进制读炸 + 拖放 guid
双源反序 + 无 meta 错误弹窗、材质行单源=shader 声明、贴图行回显漏传。

2026-10-25 用户实测批量销账 6 笔（状态已翻入各模块表）：资产管线 meta 统一与重导检出（§3.6）、project.create.shader 创建命令（§3.2）、检查器 v0.7 .shader 诊断台 / v0.8 AssetInput+材质 Shader 行换装（含 v0.9 参数编辑·分组形态）/ v0.10 GUID_ASSET 升可编辑 / v0.11 材质编辑即时联动渲染（§3.4）。

2026-10-23 用户实测批量销账 15 项：去 Web 化收官链七项（ProjectFrame/ProjectLoadingFrame、PackDialog 迁 Swing、jcef 桥包/jcefmaven/jackson 清退、M2 层级面板、全链引用化、M3 项目面板、文件类型注册器+file.open）+ 场景树 10-22 增量两项（根行选中、脏星标行宽）+ 散件六项（Scene/Game 切换、hierarchy.create.camera、SceneImporter、Transform 变更检测、.mat 全链、Material.surfaceType 面型裁决与 Pass 名分桶——状态已翻入各模块表）。

~~通用 CEF 对话框 Dialog~~ 挂账项作废（2026-10-17 类已随去 Web 化删除，验收场景消亡）。

## 7. 已知问题（bug 类，非功能缺口）

> **已并入 [`doc/Engine_Backlog.md`](doc/Engine_Backlog.md) §13「已知问题」**（2026-11-11 收口——「已计划但没做」的单一登记处，bug 类一并收敛，免两处维护）。本节不再逐条维护；历史修法归 `doc/Editor_Design.md` §9 / 各排查记忆档。

---

> （注：部分内容可能由 AI 生成）
