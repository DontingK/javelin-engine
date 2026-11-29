# UE Lumen 实现参考（源码级梳理）

> 版本基准：`D:\Workspaces\java\UnrealEngine-release`（UE 5.8.4）。
> 用途：为本引擎 Lumen-lite（`Engine_Lumen_Plan.md`）提供算法与工程口径的对照基准——只讲 UE 怎么做的、为什么这么做、哪些做法值得抄，不做「Lumen 好不好」的评价。
> **勘误记录（2026-11-29，4 路源码复审）**：初稿四处硬伤已修——①构建算法是「体素化 + surfel 聚类」（§3.1/§3.2，非 AABB 六面投影）；②FinalLighting **单 mip、无 downsample pass**，选级走虚拟页 ResLevel（§4.1/§6.2）；③捕获 = 3 MRT + 硬件深度，无 coverage 图（§4.2）；④card 直接光阴影 = 光衰减 mask + 离屏追线位图，不采 CSM（§6.1）；另有探针时域默认关、辐照度默认八面体非 SH 等口径修正（§12 第 7 步）。对照表 §14 的 mip 相关行同步勘误。
> **许可口径**：本档是「只读参照 + 算法理解」，不搬运 UE 源码（EULA 不开放给「自研引擎分发」这条路，逐条依据见 §17）；复刻任何细节须按本引擎实现方式重写，不得整段复制 `.cpp/.usf`。
> 阅读约定：`R/` = `Engine/Source/Runtime/Renderer/Private/`，`L/` = `R/Lumen/`，`S/` = `Engine/Shaders/Private/Lumen/`，`M/` = `Engine/Source/Developer/MeshUtilities/Private/`。行号为 5.8.4 的实际行号，随版本会漂。

---

## 1. 一句话结构

Lumen 不是「一个 GI Pass」，而是**一套与屏幕无关的世界空间辐照度数据库 + 一个屏幕空间收集器**：

- **数据面**（缓存，跨帧存活）：Mesh Cards → Surface Cache（每个物体表面 texel 存 albedo/法线/深度/**直接光**/**间接光**）→ 全局 SDF（软件光追的粗几何）→ Radiance Cache（世界空间探针的辐亮度）→ Translucency Volume（体积辐照度）。
- **追踪面**（每帧）：屏幕空间追踪 →（命中则）Surface Cache 取辐亮度 → 未命中落 Radiance Cache / SDF / 远景 → 全丢时回退天光。
- **收集面**（每帧）：Screen Probe（16×16 像素一个探针，每探针 64 条射线）→ 八面体滤波 → 双边上采样 + 时域重投影 → 像素间接光；反射走同一套追踪栈的另一条实例。

关键认知：**GI 的「真值」存在 Surface Cache 里，收集器只负责按需求值**。这跟「每次着色都现场追一条射线再算光照」的路线（本引擎现状）是两种根本不同的成本模型，后者必然带噪，前者把噪声转移到「缓存刷新频率」上。

---

## 2. 阅读地图（谁负责什么）

| 文件 | 职责 |
|------|------|
| `L/LumenSceneRendering.cpp` | 每帧场景更新总入口：`UpdateLumenScene`、card 捕获调度、atlas 分配与回收、surface cache 反馈闭环、参数装配 |
| `L/LumenScene.cpp` | Lumen 场景全局参数（全局 SDF 分辨率/clipmap）、view origin 推进、远景开关 |
| `L/LumenSceneData.h` | 全部数据面定义：atlas、页分配器、card 元数据、更新队列、feedback |
| `L/LumenSceneCardCapture.cpp` | 捕获 Pass：card 的 page 渲染 → 捕获 atlas → 重采样（写 Surface Cache） |
| `L/LumenMeshCards.cpp` | 运行期把 mesh 的 card 数据实例化并按距离/重要性剔除、合并 |
| `M/MeshCardRepresentationUtilities.cpp` | **构建期**：mesh → surfel 聚类 → card OBB + 分辨率（离线 DDC） |
| `L/LumenSurfaceCacheFeedback.cpp` | GPU 采样反馈（哪些 page 被真正用到）压缩后回读 CPU |
| `L/LumenSceneGPUDrivenUpdate.cpp` | 5.8 新：场景增删在 GPU 侧判定、回读只拿 op 列表 |
| `L/LumenSceneLighting.cpp` | Surface Cache 光照调度：直接光 texel 预算/32、辐照度（radiosity）/64（16 桶距离优先级直方图） |
| `L/LumenSceneDirectLighting.cpp` + `S/LumenSceneDirectLighting.usf` + `S/LumenSceneDirectLighting.ush` + `S/SurfaceCache/` | card tile 灯光列表 + 逐 texel 阴影（距离场/硬件光追），随机版支持海量灯 |
| `L/LumenRadiosity.cpp` + `S/Radiosity/*` | 多次弹射：在 card texel 上放半球探针，追射线，写 IndirectLightingAtlas |
| `L/LumenRadianceCache.cpp/.h` | 世界空间探针 clipmap：mark / allocate / trace(预算) / filter / irradiance / mip / interpolate |
| `L/LumenScreenProbeGather.cpp` | Final Gather 主路径：降采样→自适应探针→分类→追踪→滤波→插值→时域 |
| `L/LumenScreenProbeTracing.cpp` | 探针追踪：屏幕 HZB → 压缩未命中 → 近场 SDF → 全局 SDF |
| `L/LumenScreenProbeFiltering.cpp` | 探针滤波：散乱轨迹合成、探针级时域、八面体 gather、转辐照度、边界/mip |
| `L/LumenScreenSpaceBentNormal.cpp` + `S/LumenScreenSpaceBentNormal.usf` | 短程 AO 与屏幕弯曲法线（合成阶段的遮挡/方向修正） |
| `L/LumenRadianceCache.cpp` 尾部 + `S/LumenRadianceCacheInterpolation.ush` | Radiance Cache 的双/三线性插值（含概率采样） |
| `L/LumenReSTIRGather.cpp` + `S/LumenReSTIRGather.usf` | 5.8 新增终集：逐像素 reservoir + 时空重采样（取代 screen probe，限硬件光追） |
| `L/LumenTracingUtils.h`、`L/LumenHardwareRayTracingCommon.h/.cpp` | 追踪上下文（bShareTraces、FarField、HitLighting）与硬件光追公共实现（inline/RGS 双入口） |
| `L/LumenReflections.cpp` / `L/LumenReflectionTracing.cpp` | 反射：tile 分类、屏幕追踪、硬件/SDF 追踪、重建、时域降噪、合成 |
| `L/LumenTranslucencyVolumeLighting.cpp` | 半透明体积 GI（froxel 网格） |
| `L/LumenDiffuseIndirect.cpp` | GI 追踪参数装配（半径/偏置/距离）、`SetupLumenDiffuseTracingParameters` |
| `R/IndirectLightRendering.cpp:1073` | `RenderDiffuseIndirectAndAmbientOcclusion`：Lumen/SSGI/Plugin 三选一 + 合成（含短程 AO/弯曲法线） |
| `R/DeferredShadingRenderer.cpp` | 帧级顺序（见 §12） |

---

## 3. 场景表示 A：Mesh Cards（构建期离线）

### 3.1 为什么是 card

Lumen 要在「不知道相机、不知道着色点」的前提下存物体表面的辐照度，就必须先把**任意三角网格**压缩成一个**规则二维参数化**——因为 atlas 里只能存矩形图。card 就是「沿 6 个轴对齐方向把网格表面压扁成矩形贴图」的产物：每张 card 是一个带旋转的 OBB + 一个 2D 分辨率。

代价（必须明说的先天缺陷）：card 面数有限（每 mesh 默认 12 张），复杂内腔/斜切面/薄片/镂空只能近似表达；card 之间的缝隙由深度测试 + 法线权重遮盖。**注意**：构建算法是体素化 + surfel 聚类（见 3.2），不是「AABB 六面投影」——后者只是植被类双面网格的退化路径。

### 3.2 构建算法（`M/MeshCardRepresentationUtilities.cpp`）

1. **体素化 + 每体素 32 条平行射线**（`GenerateSurfelsForDirection:350`）：对每个体素沿该方向发 **32 条抖动平行射线**（Embree CPU 求交，`NumSurfelSamples = 32`），命中即生成 surfel（位置/法线/覆盖率，法线夹角超阈值剔除背面）；
2. **6 个轴对齐方向各跑一遍**（`NumAxisAlignedDirections = 6`），每个方向独立聚类；
3. **贪心矩形聚类**：在方向的 2D 平面上把 surfel 聚成 `FSurfelCluster`，再反复合并（`while (NumClusters > MaxLumenMeshCards)`，`MeshCardRepresentationUtilities.cpp:879`）直到不超过每 mesh 的卡上限（默认 **12**，`EngineTypes.h:3059`）；
4. 每张 card 记录：OBB（`PackedMeshCardsAxes` + origin + extent）、`Resolution`（2 的幂，含 `ResLevelToResLevelXYBias` 处理非方形）、`bOpaque/bAlphaMasked`、`bFarField`、`bEmissiveLightSource`；
5. 结果进 DDC，运行期通过 `FLumenMeshCards` 实例化。

### 3.3 运行期实例化与剔除（`L/LumenMeshCards.cpp`）

`FLumenSceneData::AddMeshCards` → 依据 mesh card 数据生成 `SurfaceCacheMeshCards` 条目；`RemoveMeshCards` 反向。剔除口径（`FLumenPrimitiveGroup::bVisible` + `UpdateLumenScene`）：

- 到相机距离 > `LumenSceneViewDistance`（默认 200 m 级）或 card 分辨率低于 `MinCardResolution`（= 8 texel）就不生成 card（**除非 `bEmissiveLightSource`**——自发光小物体即使分辨率不足也保留，这是「远处灯箱」的关键特例，`S/LumenScene.usf:LumenSceneUpdateCS`）；
- `bFarField` 组用恒定 texel 密度 + `FarFieldCardMaxDistanceSq`（远景 card 独立预算）；
- 有 card 的物体，在同一 mesh 的多实例间还能共享 card（`FLumenMeshCards` 实例化按 `SurfaceCacheMeshCardsIndex`）；
- 距离分 16 个 bucket（`Lumen::NumDistanceBuckets = 16`，`Lumen.h:55`），作为 page 分配/优先级的量化键。

---

## 4. 场景表示 B：Surface Cache（运行期核心）

### 4.1 两层图：虚拟页表 + 物理 atlas

（`LumenSceneData.h`、`LumenCardCommon.ush`）

- **Card** → 切成 **page**（`PhysicalPageSize = 128` 物理 texel，`VirtualPageSize = 127`，外圈 0.5 texel 是过滤边——`Lumen.h:45`）；
- **虚拟地址**：每个 card 有一张 `PageTableOffset` 指向自己的页表块（`FPageTableEntry`，5 float4 打包：物理页坐标、ResLevel、层级/来源标志等）；
- **物理地址**：`FLumenSurfaceCacheAllocator` 把页从物理 atlas 池分配出来（albedo / normal / depth / 光照类各自池），池满时按距离 bucket 淘汰最远的未采样页；
- **精度分级**：`MinResLevel = 3`（= `MinCardResolution` 8 texel）～ `MaxResLevel = 11`（2048），`NumResLevels = 9`；`SubAllocationResLevel = 7`（= 128 texel，正好是物理页边长）是「同一 card 在不同距离用不同分辨率」的锚点——近处 card 分配高一级、远处降级回收，`SurfaceCacheForceInvalidateAction` 负责整 card 失效。

数据面核心 atlas（`LumenSceneData.h:1160 FLumenFinalLightingAtlas`）：

| Atlas | 内容 | 用途 |
|-------|------|------|
| `AlbedoAtlas` / `NormalAtlas` / `EmissiveAtlas` / `DepthAtlas` | 捕获重采样后的材质 G-Buffer（另有 SrgbAlbedoAtlas / AlphaMaskAtlas） | 追踪命中后取材质、法线校正、深度遮挡测试、自发光 |
| `DirectLightingAtlas` | 光源直接光（含阴影） | 最终光 = 直接 + 间接 |
| `IndirectLightingAtlas` | radiosity 注入的辐照度（含天光） | 同上（`RadiosityNumFramesAccumulatedAtlas` 记录累积帧数） |
| `FinalLightingAtlas` | (直接 + 间接)×albedo/π + emissive（`CombineFinalLighting`，`S/SurfaceCache/LumenSurfaceCache.ush:50`），**单 mip 持久图**（`LumenSurfaceCache.cpp:253` 创建未设 NumMips） | **追踪命中直接采样这一张**；「选级」= 虚拟页 ResLevel（feedback 按锥宽 SampleRadius 算 `DesiredResLevel` 查页表，`LumenSurfaceCacheSampling.ush:160`），**不是纹理 mip 链 textureLod**——不存在 downsample pass，粗级 = 同 card 更低 ResLevel 的页 |
| `DiffuseLightingAndSecondMomentHistoryAtlas` | 5.8：直接光的时域去噪历史（一阶 + 二阶矩） | 随机直接光（MegaLights）降噪 |

另有两套并行的「高精度 surface cache」池（`HiResPageTable` / `HiResPageTableBuffer`），供近距离二次弹射/反射高精度使用；`bUseHiResSurfaceCache`。

### 4.2 捕获（capture）管线（`L/LumenSceneCardCapture.cpp`）

每帧只捕获有限量 page（`GLumenSceneCardCapturesPerFrame = 300`，`r.LumenScene.SurfaceCache.CardCapturesPerFrame`），流程：

1. **选目标 page**：`FLumenSurfaceCacheRequest` 队列（`Allocate / Remove / Update` 三类），按距离 bucket + 反馈优先级排序；
2. **绘制进捕获图**：每 page 一个 viewport，把该 card 覆盖的 mesh 用**材质自身的 shader**（`LumenCardVS/PS`，即 `LumenCardVertexShader.usf` / `LumenCardPixelShader.usf`）正交投影画进 `CardCaptureAtlas`——**3 张 MRT + 硬件 DepthStencil**（`LumenSceneCardCapture.cpp:486`：albedo RGBA8（alpha=不透明度，无独立 coverage 图）、normal RGBA8（card 局部空间，进 atlas 压 BC5 成 RG8）、emissive R11G11B10F；深度由捕获 DepthStencil 转 G16 进 atlas）；
3. **copy 进物理页**：先渲进中间捕获 atlas（尺寸 = 物理 atlas/√`CardCaptureFactor`），再 copy 写进 Surface Cache 物理页（`UpdateLumenSurfaceCacheAtlas`；可选 1-texel dilation，`DilationMode` 默认 0 = 关）——这一步才是材质数据真正落地；Nanite 网格走 compute（`LumenCardCS`）同输出；
4. **预算**：每帧可捕获 texel 上限 = `SurfaceCacheTexels / CardCaptureFactor(64)`；其中 **12.5%**（`CardCaptureRefreshFraction`）留给「已存在的页重捕获」以刷新材质变化；
5. **反馈驱动**：`LumenSurfaceCacheFeedback` 把 GPU 侧「本帧实际采样了哪些 page」压缩成 8 位 key + page 计数，回读后进 `FLumenSurfaceCacheFeedback::NumPageFrameRequested`，作为下一帧的捕获优先级——**这就是「看不见也照样有 GI」得以低成本维持的原因**。

### 4.3 光照刷新预算（`L/LumenSceneLighting.cpp:216`）

| 任务 | 每帧比例 | 排序 |
|------|----------|------|
| 直接光 `RenderLumenSceneDirectLighting` | 1/32 页（`DirectLightingUpdateFactor = 32`） | 距离直方图（`Lumen::NumDistanceBuckets = 16`）分桶计数 |
| 间接光 radiosity `RenderLumenSceneRadiosity` | 1/64 页 | 同上 + 探针收容优先级 |
| （**无 mip 下采样任务**——FinalLighting 单 mip，粗级走页表 ResLevel，见 §4.1） | — | — |

含义：一张远离相机/不被采样的 card，其直接光可能 30+ 帧才刷新一次。光源移动时看到的「延迟」来自这里，不是追踪。

### 4.4 GPU 驱动更新（5.8，`L/LumenSceneGPUDrivenUpdate.cpp` + `S/LumenScene.usf`）

`LumenSceneUpdateCS` 在 GPU 上逐 `FLumenPrimitiveGroup` 算距离与目标分辨率，用 `InterlockedAdd` 往 `RWSceneAddOps` / `RWSceneRemoveOps` 打 op，CPU 只回读 op 列表（`FLumenSceneGPUDrivenUpdate::Update`）→ 再做 `AddMeshCards/RemoveMeshCards`。这替代了旧版「CPU 遍历所有 primitive group 判可见」，是大规模场景的必要工程化。

### 4.5 采样口径（`S/SurfaceCache/LumenSurfaceCacheSampling.ush`）

`SampleLumenCard` 是追踪命中后取辐亮度的唯一入口，注意四个细节（都是防漏光/防串色的关键）：

1. 把世界点变换到 card 局部，**越界就丢弃**（`abs(CardSpacePosition) <= LocalExtent + 0.5*Bias`）；
2. `ResLevelXY` 选级（按 `SampleRadius` 与 `TexelSize` 的比例，锥形采样）；
3. **深度拒绝**：`DepthAtlas.Gather` 的 4 个 texel 与该点归一化深度比较，超出 `BiasTreshold` 的 texel 权重置 0——防止「斜投影把背面/前景的辐亮度漏到当前点」；
4. **投影角权重**：按 card 的 `AxisAlignedDirection` 取 `AxisWeights` 分量乘权重——6 张 card 的重叠区按夹角混合，避免硬接缝；
5. 多 card 结果进 `FCardSampleAccumulator` 加权平均（`MaxSampleWeight` 保留最强分量做回退）。

---

## 5. 场景表示 C：距离场（软件光追几何）

三层（都服务于「无硬件光追时的求交」）：

1. **Mesh SDF（对象空间）**：每 mesh 一张 SDF，**brick 8³、内部 unique 7³（1 体素边距供梯度）**、`BandSizeInVoxels = 4`（`Engine/Public/DistanceFieldAtlas.h`），默认每 mesh 最高 128³（`r.DistanceFields.MaxPerMeshResolution`），3 级 mip（低 mip 供远距粗查）。存 `DistanceFieldBrickDistanceTexture`，按 mesh 间接索引。
2. **Global SDF（世界空间 clipmap）**：`r.LumenScene.GlobalSDF.Resolution = 252`（252³ per clipmap），首 clipmap extent **2500** 世界单位（`r.LumenScene.GlobalSDF.ClipmapExtent`），逐级翻倍（`GetGlobalDFClipmapExtent = 2500 * 2^i`）；每 clipmap 分页为 7³ 数据页（atlas 占 8³，含 0.5 texel 边距）+ 3³ coverage 页（atlas 占 4³，`GlobalDistanceField.cpp:461`），**覆盖率驱动的膨胀**（`SimpleCoverageBasedExpand`）让远距 clipmap 不必全量重算；相机移动时按 `CameraVelocityOffset` 平移（最多 0.75 clipmap extent）以减少重算。
3. **Heightfield SDF**：landscape 单独一路（`GlobalDistanceFieldHeightfields.h`），支持 RVT 世界高度。

软件追踪顺序（`LumenScreenProbeTracing.usf`）：**屏幕空间 → 近场 mesh SDF（可选，`r.Lumen.TraceMeshSDFs`）→ 全局 SDF → 远景（默认关，`r.LumenScene.FarField = 0`）**。mesh SDF 一旦开启，重叠密集场景的求交成本会显著上升——这是 UE 默认关它的原因。

---

## 6. Surface Cache 光照：直接光 / 间接光 / mip

### 6.1 直接光（`L/LumenSceneDirectLighting.cpp` + `S/LumenSceneDirectLighting.usf` + `S/LumenSceneDirectLightingSoftware/HardwareRayTracing.usf`）

- **card tile = 8×8 texel**（`LumenCardCommon.ush:LUMEN_CARD_TILE_SIZE 8`），逐 tile 构建灯光列表：`r.LumenScene.DirectLighting.MaxLightsPerTile`（默认 **8**，可选 4/8/16/32），按强度×衰减排序取前 N；
- 每 texel 求 `GetIrradianceForLight`（含矩形光支持），阴影来自：**光衰减 mask（距离衰减/light function/IES/体积云影，`LumenSceneDirectLightingShadowMask.usf`）标 incomplete → 离屏 SDF/HWRT 追线写 `ShadowMaskTiles` 位图（8bit/texel）**——card 路径**不采样 CSM/逐物体 shadow map**；另有 tile-灯一致可见性位图（`LumenCardTileShadowDownsampleFactor`：上轮整 tile 全同可见/全遮蔽则本轮每 2×2 quad 只追 1 线，`WaveActiveBitAnd`）；
- **重要优化**：tile 内先做 wave 级 `WaveActiveAllTrue` 判「全可见」或「全遮蔽」，整 tile 短路（`TileHasUniformVisibilityToLight`，wave64 走 wave 原语、其余平台 groupshared 归约）——绝大多数贴近表面的 tile 走这一条；
- **随机版**（`LumenSceneDirectLightingStochastic.inl`）：海量灯（MegaLights）时每 texel 随机取样 1 盏 + 权重估计，配合时域累积，避免 N 线性膨胀。

### 6.2 间接光 = Radiosity（多次弹射）（`L/LumenRadiosity.cpp`）

这是 Lumen 「有多次弹射」的全部秘密：

1. 在 card texel 上按 **4 texel 间距**放半球探针（`HemisphereProbeResolution = 4` → 每探针 4×4=16 方向，hemi-octahedral 布局）；
2. 追射线（软件/硬件同栈），**射线命中的颜色来自 FinalLightingAtlas**（即上一轮的直接光 + 上一轮间接光，**单 mip bilinear gather**——粗级由页表 ResLevel 承担）→ 天然多 bounce，无需显式迭代计数；
3. 探针辐亮度 → 可选空间滤波 → 转 **2-band SH（辐照度）**（RGB 三张 FloatRGBA 图）→ 4 邻近探针 SH 双线性插值写回逐 texel `IndirectLightingAtlas`；
4. 以 **最多 4 帧** 的时域累积（`r.LumenScene.Radiosity.UpdateFactor` 控节奏，`r.LumenScene.Radiosity.Temporal.MaxFramesAccumulated = 4`）；
5. `FinalLighting = (Direct + Indirect) × albedo/π + emissive`（emissive 只在合成时显式相加——直接光/radiosity 均不单独读 emissive 图，多 bounce 里的 emissive 随上一轮 FinalLighting 进来）。

代价：这是 GPU 上最贵的一块之一（探针数量 = card texel/16），所以更新频率被压到 1/64。

### 6.3 天光

天光不进 radiosity 追踪，而是通过 `Environment` 的天空立方图 + `SkyLight` 的 SH 直接以环境项加入 `IndirectLightingAtlas` 的初始值（`LumenSceneLighting.usf` 的 `AmbientOcclusion` 项），以及追踪**未命中**时的回退（`SkyLight` 立方图/SH）。本引擎当前用 `AmbientMode` 三档 + 环境常量，对应到 UE 就是「OFF / SkyLight SH / RTGI」的简化。

---

## 7. Radiance Cache（世界空间探针层）

（`L/LumenRadianceCache.h/.cpp`，默认参数见 `LumenRadianceCache.cpp` cvar 块）

- **结构**：clipmap 网格，`GridResolution = 48³`/clipmap，`NumClipmaps = 4`，`ClipmapWorldExtent = 2500`，`DistributionBase = 2`（逐级翻倍，`DistributionLog2` 可调）；
- **探针内容**：每个探针一张 `32×32` 八面体 radiance atlas（`ProbeResolution` 可调）+ 1 个 irradiance SH + 1 个 occlusion（天光可见度）+ `SkyBentNormal`；
- **标记（mark）**：Screen Probe 每条射线未命中/远处命中时，在命中点周围标记需要该探针（`FRadianceCacheMarkParameters`，写 indirection 纹理 + probe 状态位 `Occluded/Valid`）；
- **分配**：`UpdateCacheForUsedProbesCS`（本帧被用到的探针）→ `AllocateUsedProbesCS`（从 free list 取，`ClearProbeFreeListCS`/`ClearProbeIndirectionCS` 先清）→ `AllocateProbeTracesCS`；预算是 `NumProbesToTraceBudget`（默认 **100** 探针/帧，`r.Lumen.ScreenProbeGather.RadianceCache.NumProbesToTraceBudget`），优先级用**距离直方图 + `SelectMaxPriorityBucketCS`** 分桶选取；
- **生成 trace tile**：`GenerateUniformProbeTraceTilesCS` / `GenerateAdaptiveProbeTraceTilesCS`（按 BRDF 决定 tile 分辨率，近处可超采样）→ `SortProbeTraceTilesCS`（按方向排序换相干性，`r.Lumen.RadianceCache.SortTraceTiles`）；
- **追踪**：`TraceFromProbesCS`，每探针 `ProbeResolution² = 1024` 个方向，走同一追踪栈（可命中 Surface Cache）；
- **滤波与产出**：`FilterProbeRadianceWithGatherCS`（八面体 gather，`SpatialFilterProbes` 可切邻居混合）→ `CalculateProbeIrradianceCS`（转 SH）→ `PrepareProbeOcclusionCS`（天光可见度/SkyBentNormal）→ `FixupBordersAndGenerateMipsCS`；
- **插值**：`LumenRadianceCacheInterpolation.ush` 取 2×2×2 网格（8 探针）、按距离/角度权重混合（indirection 决定每像素用哪 8 个）；另有 `IrradianceProbeOffsetMode`（用 GBuffer 或全局 SDF 偏移探针位置，防探针「埋进墙里」）。

它解决的是「屏幕外、远处、粗糙表面」的辐亮度供给——本引擎目前的「命中点现场重算」缺的正是这一层。

---

## 8. Final Gather：Screen Probe Gather（默认路径）

（`L/LumenScreenProbeGather.cpp:2060 RenderLumenScreenProbeGather`）完整 Pass 序：

1. **降采样**（`ScreenProbeDownsampleDepthUniformCS`）：每 **16×16 像素**一个屏幕探针（`r.Lumen.ScreenProbeGather.DownsampleFactor = 16`；质量 ≥6 时变 8）。探针位置**在 tile 内滑动抖动**（Halton 序列），保证时域累积覆盖不同像素；同时产 depth/normal/speed 的低分版本；
2. **自适应探针**（`ScreenProbeAdaptivePlacementMarkCS` + `SpawnCS`）：按「法线/深度不连续」把 tile 重新分类，争议 tile 额外开探针池（`AdaptiveProbeAllocationFraction = 0.5` 上限），探针总数最多到屏幕 tile 数的 1.5 倍；
3. **tile 分类**（`ScreenProbeTileClassificationBuildListsCS`）：每 tile 判定处理方式（探针插值 / 屏幕追踪直接算 / radiance cache / 跳过），输出 `TileType` + `bHistoryValid`（依上一帧相机/法线/深度跳变判失效）；
4. **重要性采样**（`S/LumenScreenProbeImportanceSampling.usf`，可关）：依 GBuffer 粗糙度生成 BRDF-PDF 方向（LUT/buffer），`UseImportanceSampling` 默认开启；
5. **Radiance Cache 标记**（`MarkRadianceProbesUsedByScreenProbesCS` + `UpdateCacheForUsedProbesCS` + `AllocateUsedProbesCS` + `TraceFromProbesCS`）：见 §7；
6. **追踪**——**软件与硬件是两套形状不同的实现**：
   - **软件路径**（`LumenScreenProbeTracing.cpp`，分级落空、不是逐射线分支）：`ScreenProbeTraceScreenTexturesCS`（屏幕空间 HZB，只能取上一帧已着色场景色，必须靠时域补偿）→ `ScreenProbeCompactTracesCS`（把未命中探针**压缩到 buffer 尾部**，`SetupCompactedTracesIndirectArgsCS` 生成 indirect args，后续昂贵 SDF 只跑剩下的）→ `ScreenProbeTraceMeshSDFsCS`（近场 mesh SDF，可选）→ `ScreenProbeTraceVoxelsCS`（全局 SDF）→ 仍未命中落 radiance cache / 远场 / 天光；
   - **硬件路径**（`LumenScreenProbeHardwareRayTracing.cpp` + `S/LumenScreenProbeHardwareRayTracing.usf`）：单 Pass `LumenScreenProbeGatherHardwareRayTracingCS/RGS` 内跑完整栈——屏幕追踪 → TLAS 求交（inline 或 RGS）→ 未命中 radiance cache / 远景；**没有压缩分批**（硬件求交一次到底，靠 SER 收敛相干性）。
   探针方向是**八面体 8×8 = 64 条**（`TracingOctahedronResolution = 8`，质量档 4/8/16）；
7. **探针滤波**（`LumenScreenProbeFiltering.cpp`）：`ScreenProbeCompositeTracesWithScatterCS`（散乱轨迹插回八面体）→ `ScreenProbeFilterGatherTracesCS`（**探针网格 ±1 十字 gather**、disocclusion 扩 8 邻域，权重 = 深度位置 + 命中角 10° 截止 + contact shadow 距离钳制）→ `ScreenProbeConvertToIrradianceCS`（**默认转 6×6 八面体辐照度**（`IrradianceFormat=1`）；SH3 仅 format=0 或 BentNormal+ApplyDuringIntegration 组合）→ `ScreenProbeFixupBordersCS` / `ScreenProbeGenerateMipLevelCS`；**探针级时域累积**（`ScreenProbeTemporallyAccumulateTraceRadianceCS`）存在但**默认关**（`TemporalFilterProbes=0`）——默认时域在像素级（第 11 步）+ 逐帧蓝噪声换射线方向（8 相位环）；
8. **短程 AO / 屏幕弯曲法线**（`ScreenSpaceShortRangeAOCS`，`LumenScreenSpaceBentNormal.cpp` + `LumenShortRangeAOHardwareRayTracing.usf`）：全分辨率屏空间 AO，输出 `ScreenBentNormal`，用于**合成阶段**把近场遮挡叠到 GI；口径是「方向修正 + 乘法遮挡」，不是简单 `1-AO`；
9. **插值与积分**（`ScreenProbeIntegrateCS`）：每像素取 4 个最近探针（双线性 + 深度/法线权重，`InterpolationDepthWeight = 1.0`，foliage 0.25），输出 irradiance；
10. **像素级时域重投影**（`ScreenProbeTemporalReprojectionCS`）：按速度图重投影上一帧结果，`HistoryDistanceThreshold = 0.01`（foliage 0.03），破了就丢弃历史；末尾 `ScreenProbeIntegrateClearUnusedTileDataCS` 清未用 tile 数据。

几个「为什么」值得抄：

- **探针而非逐像素**：探针密度（16×16 像素）低于像素，天然降噪，且插值权重随深度调整 → 小物体边缘仍清晰；
- **八面体**：方向域用 2D 图存，gather/mip/时域全部退化成标准 2D 操作，硬件友好；
- **重要性采样开关**：默认关时按均匀方向；开时按 BRDF，粗糙面省射线；
- **失效即重置**：`bHistoryValid` 失效时直接重算，不做「假累积」——本引擎 `historyValid` 的口径与此一致，但 UE 额外用「距离阈值」而不是「运动帧一律关」。

### 8.1 终集的三条路径与开关

`ELumenFinalGatherMethod`（`Lumen.cpp:199 GetFinalGatherMethod`）由 `r.Lumen.FinalGatherMethod` 决定：

- **0 = Irradiance Field Gather**（`L/LumenIrradianceFieldGather.cpp`）：用稀疏辐照度场（八面体探针 + 自适应放置）替代 screen probe，帧率友好、细节差，给中端 PC / Switch 2 档；
- **1 = Screen Probe Gather**（默认）：上面这一整套；
- **2 = ReSTIR Gather**（5.8 新增，`L/LumenReSTIRGather.cpp` + `S/LumenReSTIRGather.usf`）：**逐像素 reservoir**，降采样 2×（`r.Lumen.ReSTIRGather.DownsampleFactor`）追射线，做「时域重采样（reproject + Jacobian）→ 空间重采样（邻域 reservoir + 阴影射线验证）→ 上采样积分 → 时域累积 → 双边滤波」。启用条件很窄：`IsRayTracingEnabled() && Lumen::UseHardwareRayTracing && FinalGatherMethod == 2 && DoesPlatformSupportLumenReSTIRGather(Platform)`，而 `DoesPlatformSupportLumenReSTIRGather` 只认 **`SP_PCD3D_SM6`**（源码注释自称 prototype）。它把「screen probe 的方向域滤波」换成「像素域 reservoir 重采样」，代价是重采样历史管理复杂，且离了硬件光追跑不动。

---

## 9. 追踪栈与硬件光追（`L/LumenTracingUtils.h`、`L/LumenHardwareRayTracingCommon.h/.ush`）

### 9.1 追踪上下文

`FLumenTracingContext`（每线程栈式创建）核心字段：

- `NumSteps`、`MinTraceDistanceToSampleSurfaceCache`、`bSampleSurfaceCache`、`SurfaceCacheSamplingMode`；
- `bIsFarFieldRay`、`MaxTraceDistance`、`RaySelfIntersectionMode`、`InstanceMask`；
- `bTraceHardwareRayTracing`、`bTraceMeshSDFs`、`bTraceHeightfields`、`bTraceGlobalSDF`。

追踪函数是**模板化管线**：`TraceRay` 先屏幕空间 → 硬件/软件分支 → 命中后进 `SampleLumenMinimalRayHit`（`LumenHardwareRayTracingCommon.ush:681`，采样 card）或 `TraceDeferredMaterialRay` + `CalculateDirectLighting` / `CalculateLightingAtHit`（hit lighting，`:716` 起）。

### 9.2 Surface Cache 命中 vs Hit Lighting（三档）

| 模式 | 命中后做什么 | 成本/画质 |
|------|--------------|-----------|
| **Surface Cache**（默认，软硬件追踪都走） | `SampleLumenMinimalRayHit`：变换到 card 局部 → 采样 `FinalLightingAtlas`（mip 选级） | 最便宜，零材质重算；缺点是 card 近似的漏光/接缝 |
| **Hit Lighting**（`r.Lumen.HardwareRayTracing.HitLighting*`，仅硬件光追） | `TraceDeferredMaterialRay` 取**光追延迟材质数据**（bindless `RayTracingDeferredMaterials.ush`）→ `CalculateDirectLighting`/`CalculateLightingAtHit` 现场求材质 + 直接光 + 阴影 | 贵（每命中一次相当于一次延迟着色），但边缘/镂空/自发光精确；反射常用 hit lighting for reflections |
| **Far Field**（默认关） | 只做遮挡，返回常量天光 | 最省，仅用于超远距离 |

硬件光追的入口是双形态：`LUMEN_HARDWARE_INLINE_RAYTRACING` 开 → `TraceRayInline`（CS + 回调，能拿命中三角形法线），关 → RayGen + `TraceRay` + anyhit/closesthit（`RAY_TRACING_ENTRY_RAYGEN`）。5.8 还引入 `ShaderExecutionReordering`（`ShaderExecutionReordering.ush`）把同材质命中收敛。

---

## 10. 反射（`L/LumenReflections.cpp`、`L/LumenReflectionTracing.cpp`）

- **tile 分类**（`ReflectionTileClassification`，`LumenReflections.cpp:784` + `ReflectionTileClassificationBuildListsCS`）：按粗糙度/法线，把像素分成「镜面（走追踪）/ 粗糙（走 radiance cache）/ 跳过」；
- **追踪**：每像素 1~N 条（射线数在 `FLumenReflectionsConfig` 里配），栈序 = **屏幕空间（HZB 追踪）→ 硬件光追 / mesh SDF → 全局 SDF → radiance cache 回退**（`TraceReflections`，`LumenReflectionTracing.cpp:1149`）；
- **重建（resolve）**：半/全分辨率命中 → `ReflectionsResolve` pass（`LumenReflections.usf`）做屏空间重建，带 BRDF 权重与各向异性；
- **时域降噪**：`FLumenReflectionDenoiserTemporalCS` + `FLumenReflectionDenoiserSpatialCS`（重投影 + 邻域钳制）；
- **合成**：`LumenReflections.usf` 与 SSR 结果按 tile 混合；无 Lumen Reflections 时用 `LumenRoughReflections`（radiance cache 采样）兜底。

---

## 11. 半透明 GI（`L/LumenTranslucencyVolumeLighting.cpp`）

- **froxel 网格**：`GridPixelSize = 32`（像素），Z 用 log 分布（`GridDistributionLogZScale = 0.01`，`EndDistanceFromCamera = 8000`）；
- 每 voxel **八面体 3×3 = 9 条射线**（`TracingOctahedronResolution = 3`）追 GI，命中走 radiance cache（`TranslucencyVolume.RadianceCache`）或直接追；
- 空间滤波（可分离高斯，`SampleCount = 3` → 7 tap）+ **时域重投影**（`HistoryWeight = 0.9`）+ 每帧抖动方向（`MaxRayDirections = 8`）；
- 另有 `RayTracedTranslucency`（单层水/玻璃的逐像素光追）作为高档补充。

---

## 12. 逐帧顺序（`R/DeferredShadingRenderer.cpp`，5.8）

| 序 | 步骤 | 说明 |
|---|------|------|
| 1 | 阴影/VSM 页分配、深度预通道 | — |
| 2 | `ExternalAccessQueue.Submit` → **`UpdateLumenScene`**（`:2895`） | 需要 SkyAtmosphere LUT；内部：GPU 场景更新回读 → card 增删 → page 分配/回收 → **card 捕获** → **scene lighting（1/32 直接光 + 1/64 radiosity）** → mip · 注意 capture 与 lighting 都在 base pass **之前** |
| 3 | base pass（不透明几何 G-Buffer + 阴影投影） | Lumen 不参与着色 |
| 4 | `DispatchAsyncLumenIndirectLightingWork` | 异步：Screen Probe gather / radiance cache update |
| 5 | `RenderDiffuseIndirectAndAmbientOcclusion`（`IndirectLightRendering.cpp:1073`） | **同步合成**：SSGI 或 Lumen → `FDiffuseIndirectCompositePS`（含弯曲法线/短程 AO 上采样）；反射同批（若 `ReflectionsMethod == Lumen`） |
| 6 | 反射合成、半透明、后处理 | 半透明 GI 用 froxel volume（在步骤 1~4 之间预算） |

要点：**Lumen 的 GI 是在光照 Pass 之前把「间接光贴图」准备好，然后一次像素合成**；不是延迟光照里逐光求值。

---

## 13. 关键常量与 CVar 速查

| 项 | 默认 | CVar |
|----|------|------|
| Surface Cache atlas 尺寸 | 4096² | `r.LumenScene.SurfaceCache.AtlasSize` |
| 物理页边长 | 128（虚拟 127） | 硬编码 `LumenSceneData.h` |
| Card 最高分辨率 | 512 | `r.LumenScene.SurfaceCache.CardMaxResolution` |
| Card texel 密度 | 0.2 texel/世界单位 | `r.LumenScene.SurfaceCache.CardMaxTexelDensity` |
| 每帧捕获 page | 300 | `CardCapturesPerFrame` |
| 捕获 texel 预算 | SurfaceCacheTexels/64 | `CardCaptureFactor` |
| 重捕刷新占比 | 12.5% | `CardCaptureRefreshFraction` |
| 未用页保留 | 256 帧 | `NumFramesToKeepUnusedPages` |
| 每 tile 灯上限 | 8 | `r.LumenScene.DirectLighting.MaxLightsPerTile` |
| 全局 SDF | 252³ / 2500 起步 | `r.LumenScene.GlobalSDF.*` |
| 远景 | 关 | `r.LumenScene.FarField` |
| 屏幕探针降采样 | 16 | `r.Lumen.ScreenProbeGather.DownsampleFactor` |
| 探针追踪方向 | 8×8 | `TracingOctahedronResolution` |
| 探针滤波 mip | 1 | `GatherNumMips` |
| Radiance cache | 4 clipmap × 48³ / 2500 | `r.Lumen.ScreenProbeGather.RadianceCache.*` |
| Radiance cache 预算 | 100 探针/帧 | `NumProbesToTraceBudget` |
| Radiance cache 探针分辨率 | 32×32（1024 方向） | `ProbeResolution` |
| Radiance cache mip | 1 级 | `NumMipmaps` |
| 终集方法 | 1 = Screen Probe | `r.Lumen.FinalGatherMethod` |
| ReSTIR 降采样 | 2×（仅 SM6 硬件光追） | `r.Lumen.ReSTIRGather.DownsampleFactor` |
| 半透明体积网格 | 32 px / 9 向 | `TranslucencyVolume.*` |

---

## 14. 与本引擎 Lumen-lite 的对照（`Engine_Lumen_Plan.md`）

### 14.1 结构映射

| UE | 本引擎 | 差距判定 |
|----|--------|----------|
| Mesh Cards + Surface Cache（albedo/normal/depth + 直接光 + 间接光，atlas 分页） | L1/L2 世界空间材质代理表（albedo 常量/顶点插值 + 反照率合图） | **只有材质，没有辐亮度**：命中后现场求直接光 + 环境项 = UE 的 Hit Lighting 路线，而 UE 默认是取缓存辐亮度 |
| `FinalLightingAtlas` 单 mip + 虚拟页 ResLevel 选级（**勘误 2026-11-29：无纹理 mip 链**） | 无 | L4 的「辐亮度多级」需求在 UE 由页表 ResLevel 承担（同 card 多分辨率页共存）——本引擎 RHI 已有 mip 链/按 mip 视图，可走 atlas mip 自建（P-A 拍板 B，见 `Engine_Lumen_Plan.md` §9.7） |
| Radiosity（半球探针 + 上轮 FinalLighting 作为颜色 → 多 bounce） | 尚无（当前只有单次可见性 + 环境项） | 二次弹射的唯一实现路径；本引擎天光常量档可直接当 radiosity 的输入光源 |
| Radiance Cache（世界探针 clipmap + mark/预算/插值） | 无 | 屏幕外/远处辐亮度的缺失层，它的「预算化更新」比「每帧全量」现实 |
| Screen Probe Gather（16 px 探针 + 64 射线 + 八面体滤波 + 时域） | 猜「换视角 uGi 明暗重排」源自屏幕反查 + 逐像素半球采样 | 探针化的核心收益是**方向域降噪**与**跨帧复用**，能根治本引擎「8 spp 噪声靠屏幕区域平均」的结构性问题 |
| Screen-space bent normal + 短程 AO 乘到 GI | SSAO | UE 口径是「方向修正 + 乘法遮挡」，不是 `1-AO` 全局乘 |
| Far field / Global SDF | 无（纯硬件光追） | 本引擎有 TLAS，可直接跳过 SDF 层，但要注意「TLAS miss 回退」 |
| Translucency Volume | 无 | 后置项，不必进 Lumen-lite 首版 |

### 14.2 可直接抄的工程点（按性价比排序）

1. **辐亮度缓存多级**（对应 `FinalLightingAtlas` 的 ResLevel 选级；**勘误 2026-11-29：UE 无纹理 mip 链**，粗级 = 更低 ResLevel 的页）：粗糙面/远处按锥半角选级，一行采样就能同时解决「噪声」与「粗糙反射」。本引擎可走 atlas mip 链自建（P-A 拍板 B）。
2. **命中采样三件套**：越界丢弃 + 锥形选级 + 投影角/法线权重。注意**深度拒绝只适用于「近似面」**（UE 用 card 压扁网格，必须靠深度比较挡住背面/前景）；本引擎命中是 TLAS 精确三角形 + 插值 UV/法线，材质侧**不需要**深度拒绝——它只在「低分辨率辐亮度缓存上采样」时才需要，用来防止跨物体/跨面插值漏光。
3. **探针化 + 八面体**：把 `屏幕 16×16 像素 → 64 方向八面体图` 这一层做出来，滤波/时域/mip 全部退化成 2D 图操作，实现成本远低于「逐像素 reservoir」。
4. **预算化更新 + 反馈闭环**：page 捕获 300/帧、直接光 1/32、radiosity 1/64、反馈驱动优先级。本引擎若一次全量重算，必然卡在「要么不更新、要么全帧尖峰」。
5. **tile 短路**（wave 全可见/全遮蔽）：直接光阴影的最大成本节省点，本引擎 `SSAO/阴影` 已有类似形态，可平移到代理表光照。
6. **importance sampling 开关**：低端关、`TraceMeshSDFs` 式质量档；比「固定方向」省一半射线。
7. **`bEmissiveLightSource` 特例**：自发光小物体永远保留 card（不受分辨率/距离剔除）——本引擎 L3 自发光若被距离剔除，就会复现「远处霓虹灯突然消失」。

### 14.3 不该抄的

- **Mesh SDF / Global SDF / Far Field 整层**：本引擎已有硬件光追 + TLAS，SDF 只是「无 RT 硬件的兼容层」，抄它等于引入两套追踪实现与两套场景几何（brick/mip/coverage 膨胀），收益为负。
- **Mesh Cards 的 6 轴投影**：本引擎的「材质代理表 + 顶点插值」已经是更宽松的表示（不要求轴对齐矩形），card 的投影近似反而更差；要抄的是「规则 2D 参数化 + atlas 分页」这个**承载形式**，不是 6 轴。
- **ReSTIR Gather 首版**：reservoir 的时域/空间重采样需要 Jacobian、阴影射线验证、历史管理，是 screen probe 之上的第二层复杂度；先做探针层更稳。
- **Radiosity 的 1/64 全 card 扫描**：本引擎场景规模/代理表结构不同，先做「按可见 card 优先」的局部 radiosity。

### 14.4 与本引擎「屏幕反查」三条先天病的对应

| 病症 | UE 的对策 | 本引擎落点 |
|------|-----------|------------|
| 换视角明暗重排（屏幕反查视角相关） | 辐亮度在 Surface Cache 里与视角无关；收集器只插值 | L4 缓存升级为辐亮度 mip 图 + L2 代理表采样去视角化 |
| 降噪链退化（`historyValid` 运动帧一律关） | 探针级 `bHistoryValid` + 距离阈值（0.01）+ 失效即重置而非全关 | 降噪按 probe 判失效，运动帧只关「重投影」不关「累积」 |
| 屏幕外材质不可见 | Radiance Cache + FarField/SDF 回退 | 硬件光追 miss → 1/16 辐亮度缓存 → 天光，三层回退 |

---

## 15. 排障备忘（Lumen 特有）

1. **一片黑**：先确认 `FinalLightingAtlas` 是否被写——打开间接光可视化（`GLumenVisualizeIndirectDiffuse`，见 `IndirectLightRendering.cpp:1084`）看缓存内容；card 没捕获 → 查 `bValidMeshCards` / `bVisible` / `MinCardResolution` / `bEmissiveLightSource` 是否被漏判。
2. **接缝/漏光**：八成因 `SampleLumenCard` 的深度拒绝阈值（`SurfaceCacheBias`）或 `AxisWeights`；其次 card 捕获 CS 的边距膨胀不足（`LumenCardComputeShader.usf`）。
3. **光源移动有延迟**：正常，1/32 直接光更新节奏；用 `r.LumenScene.SurfaceCache.RecaptureEveryFrame=1` 验证是不是这个原因。
4. **远处突然变亮/变黑**：`LumenSceneViewDistance` 或 `bFarField` 预算切换；`FarField.OcclusionOnly` 打开时只有遮挡。
5. **时域拖影**：`ScreenProbeGather.Temporal.DistanceThreshold` 太小（0.01）在薄物体附近会丢弃历史 → 闪烁；太大 → 拖影。
6. **Radiance cache 漏光**：`UpdateCacheForUsedProbesCS` 的标记半径过大 / 插值概率抖动的方向不对；先关 `r.Lumen.RadianceCache.SpatialFilterProbes` 用纯三线性看基线。

---

## 16. 结论（给 Lumen-lite 的三条判断）

1. **UE 的 GI 质量来自「缓存辐亮度」而不是「更好的采样」**：Surface Cache 让每条射线只做一次 atlas 采样，噪声被转移到「捕获/光照刷新频率」；本引擎要治「闪烁 + 明暗重排」，应先补齐「世界空间辐亮度 mip 图 + 深度拒绝采样」，再谈采样数。
2. **屏幕探针是性价比最高的收集器**：16 px 密度 + 64 方向 + 八面体 gather + 时域，实现量约为 ReSTIR 的 1/3，且与硬件光追解耦（只换追踪后端）。
3. **Radiosity 是唯一现成的多 bounce**：它的输入是「上一轮 FinalLighting」，输出是 SH 辐照度；本引擎只要把「天光常量 + 1/16 辐亮度缓存」接成输入/输出，就能在不引入 SDF 的前提下得到二次弹射。

---

## 17. 许可与使用边界（UE EULA 口径，2026-11-29 核对）

> 依据：官方中文 EULA `https://www.unrealengine.com/zh-CN/eula/unreal`（§1~§7 + 特许权使用费附录）。以下为条款摘录与对本项目的结论，不构成法律意见；正式发布前须让法务看原文。

### 17.1 关键条款（原文口径）

| 条款 | 内容 | 对「搬代码进 Javelin」的影响 |
|------|------|--------------------------|
| §1 | 许可技术 = 引擎代码（源码与目标码）+ 示例 + 初学者内容 **+「您根据许可做出的任何修改版本」** | 移植/改写后的版本仍是「许可技术」，不因改写而变成自己的代码 |
| §2 | 授予非排他、**不可转让、不可再授权**许可，仅供**个人用途**使用/复制/修改 | 引擎的本质是「授权给使用者」，与「不可再授权」直接冲突 |
| §4 | 分发含许可技术的产品：**只能以目标代码**包含，且**只能作为产品不可分割的一部分**；终端用户不得把许可技术并入自己的项目 | 不能随 Javelin 分发源码；Javelin 的使用者会变成「使用许可技术的人」，须各自具备 Epic 许可 |
| §5-i | 产品之外分发引擎代码（源码/目标码）：**只能发给「被 Epic 单独许可使用同一版本引擎代码」的第三方** | 公开仓库 / 开源发布 Javelin（含 UE 代码）不在允许范围 |
| §5-末 | 分发**非 C++ 语言**的许可技术集合（即移植版/绑定），必须**免费以源码**提供给所有 UE 被许可方，且允许其**在所有平台、所有产品免费再分发** | 把 UE 逻辑移植成 Java/Vulkan 版并商业分发，私有化路径被这条堵死 |
| §6(c) | 不得与 GPL / LGPL（除动态链接）/ CC-BY-SA 代码组合分发 | Javelin 若含此类许可组件或以 GPL 发布，则不得混入 |
| §6(e) | 不得以 §4/§5 以外方式分发；**不得把许可技术作为生成式 AI 的训练/提示输入** | 「把 UE 源码贴进 AI 让它照抄实现」也在字面禁止范围内 |
| §7(a) | 须保留 Epic 版权/商标声明；产品含源码时须署名 "uses Unreal® Engine" | 若真走 UE 路线，署名义务是硬性的 |

### 17.2 结论：分场景

- **A. 用 UE 做游戏 / 应用 / 内部工具 / 为客户定制** → 可以复制、修改 UE 代码。约束：只能以目标码作为产品不可分割的一部分分发；游戏类产品终身总收入超 100 万美元付 5%（或符合 Launch Everywhere 时 3.5%）；非游戏类走席位订阅（公司年收入 > 100 万美元时每个开发者一个席位）。
- **B. 把 UE 代码搬进 Javelin Engine 5（自研引擎，向他人分发/开源）** → **不可行**。卡点三条：§2 不可再授权、§4 源码不可分发、§5 非 C++ 集合须免费源码开放并允许再分发；外加 §1「修改版仍属许可技术」使「改写即自有」不成立。
- **C. 只读算法、自己重写实现**（本档现行做法） → 可行。版权保护的是**具体表达**，不保护算法思想/流程/数学；据此写出的独立实现不构成许可技术。红线是：不逐行照搬、不整段翻译源码、不把源码当 AI 输入、「变量改名式复刻」也不算独立实现。

### 17.3 本项目的执行口径

1. 本档只留「算法与数据流描述 + 本引擎自己的落点」，**不贴 UE 源码片段**；引用行号仅为定位，便于日后回查原文。
2. 实现时按本引擎的 Java/Vulkan/无反射约束重写，数据结构与 Pass 划分按本引擎 RHI 能力取舍，不复刻 UE 的函数结构。
3. 若将来确实想「合法使用 UE 代码」，唯一干净路径是**整个产品换成 UE 生态内的产品**（场景 A），而不是把代码抽出来喂给自研引擎。

### 17.4 研究与学习（Epic FAQ 口径 + 落地纪律）

Epic 官方 FAQ 的答复是「**可以，只要不复制任何代码**——代码受版权保护，知识是免费的」。这与本档 §17.2-C 一致，也是本项目一直在走的路。落地时守以下纪律，避免「学习」滑成「复制」：

1. **写作时不要开着 UE 源码**：只用本档这类「自己话写的算法笔记 + 数据流图 + 参数表」实现；参数值（48³、1/32 刷新、128² 页）是事实，不是表达，可自由使用；但**标识符集合 + 函数分解 + 调用图 + 注释**成套照搬即为表达复制。
2. **改分解，不改名字**或**改名字，不改分解**都算抄；正确做法是**按本引擎能力重新分解**（例：UE 的 `ScreenProbeTracing/Tracing/Filtering` 三文件切分不必沿用，本引擎按 Pass 与 RHI 资源归属切）。
3. **不翻译**：逐句翻译源码（含 GLSL→Vulkan GLSL 的句式照搬）在法律上属演绎，不是「独立实现」。
4. **资产不免费**：§1 把示例与初学者内容也算「许可技术」，StarterContent / Mannequin / 示例关卡不能拿进本项目；Fab 资产另有各自的许可。
5. **第三方组件各自许可**：UE 内 `Engine/Source/ThirdParty/*` 与 `Engine/Extras/ThirdPartyNotUE/*` 各带自己的许可证（如 Recast 为 BSD、部分为专有），「UE 代码」不是铁板一块，要单独看。
6. **AI 环节是合同限制、与版权无关**：§6(e) 禁止把许可技术作为生成式 AI 的训练或提示输入——所以「把源码读给模型让它复述实现」即使产出不构成版权侵权，也可能违约。做法上是让模型读**本档（我方自撰的算法笔记）**，而不是让它读 UE 源码；若要核对某个细节，只回查「该机制叫什么、参数是多少」，不搬运实现文本。

