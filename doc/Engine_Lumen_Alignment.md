# Lumen 对齐度对照表（UE 5.8.4 ↔ 本引擎）

> 版本：v0.1（2026-11-30 建档）
>
> 定位：**只做「对齐度」对照**——逐项列 UE 做法 / 本引擎做法 / 判定 / 批次 / 风险，供每批开工与验收时逐条销账。
> 算法细节归 `Ue_Lumen_Reference.md`（源码级梳理，只读参照）；阶段划分与验收判据归 `Engine_Lumen_Plan.md` §9.4；本节 §9.7/§9.8 的拍板点（P-A~P-J）在本档展开为偏离登记。
>
> 判定图例：**✅ 对齐**（形式与能力同向）｜**◐ 简化**（形式不同、能力同向，代价已量化）｜**✗ 偏离**（能力不同，需复评条件）｜**⊘ 不抄**（明确不做，理由成立）｜**⌛ 未开工**

---

## 1. 三条形态判据（先看这个，再看表）

判断「是不是 Lumen 形态」不看代码像不像，看三条：

1. **辐亮度在收集之前就算好，并带 mip 存在世界空间**——收集器只采样，不算光照；
2. **噪声方差落在 card texel 的刷新频率上**，不在每像素射线数上（UE 每 card texel 每 32 帧付一次方差，被 16px 探针 + 方向域 gather 摊平）；
3. **收集器与供给链解耦**——`uGi` 消费点不变，供给换实现不影响着色端。

当前状态：① 的载体（cards + atlas + 页表）已在 U1/U2 验收；② 的预算口径写进 U3 设计、未落码；③ 由 binding13/`rtgiParams` 契约持有，U4 回填。

**结论：形态在，光照侧还是空的。** U0~U2 只搬了「几何 + 材质真值 + 捕获」，没有一条光照 pass。

---

## 2. 已落地部分（U0/U1/U2）

| # | 环节 | UE 5.8.4 | 本引擎 | 判定 |
|---|---|---|---|---|
| 1 | Card 构建 | 每轴体素化 + surfel 聚类，每 XY 单元 **32 条** van der Corput 抖动射线沿轴逐层推进（体素目标 10 世界单位、上限 64³）；WeightedCoverage 裁到每 mesh 12 card；植被双面才退化盒投影 | `MeshCardBuilder`：每轴一张、逐层推进、**5 条**射线（1 主 + 4 抖动）；12 card/mesh；薄板/镂空覆盖率低 → warn + hit lighting 回退 | ◐ 简化（精度低一档，验收后按覆盖率追加射线条数） |
| 2 | Card 载体 | 内嵌 mesh 数据（非独立资产） | `Mesh.cards` 字段 + 导入期算好随 Library 序列化 + `Mesh.recalculateCards()`（P-E=C）；序列化面 ~KB 级 | ✅ 对齐 |
| 3 | Card 分辨率 | 运行期 LOD：100 texels/unit × 距离 1/√D 衰减，上限 cap 0.2；单 card 上限 512 texel；同 card 多分辨率页共存 | 按 mesh 最大轴 extents 定**一次**分辨率（上限 512），永不换代（P-F=A）；粗级全靠 atlas mip 链 | ✗ 偏离 **D2** |
| 4 | 页表 | CPU 稀疏数组 + GPU ByteAddressBuffer + 页内 sub-page bin（8×8~128×64）；非 AVT | `SurfacePageAllocator` + `CardPageTable`：128² 页、sub-page bin、距离 bucket 整页淘汰、per-page 世代判废 | ✅ 对齐（缺 feedback 驱动，见 D3） |
| 5 | 物理 atlas | 4096² 档，百 MB 量级 | 2048²（16×16 页阵），4 层 | ◐ 简化（按场景规模升；demo 尺度足够） |
| 6 | 捕获图张数 | 3 MRT（albedo RGBA8 a=不透明度 / normal RG8 card 局部 / emissive R11G11B10F）+ 硬件 D32→G16；**无 coverage 图** | 同四层：albedo RGBA8 / normal RG8_SNORM / emissive R11G11B10F / depth R16_SFLOAT + D32 暂存（P-I） | ✅ 对齐 |
| 7 | 捕获流程 | 两步：先捕获（atlas/√64 大小）再 copy 进页；dilation 1 texel 且默认关 | 两步（P-J）：`CardCapturePass` 覆盖制正交投影 + 四层 MRT 捕获图（2048²、整图 CLEAR、槽紧凑）→ `lumencopy.compute` 逐槽 copy；atlas 永不作渲染目标 | ✅ 对齐 |
| 8 | 捕获 shader | 专设 `LumenCardVS/PS`（不消费材质 Pass 声明） | 内置 `lumencapture.vert/.frag`，按 MaterialBlock 约定属性求值（P-H）；Unlit 特例并入同套 | ✅ 对齐 |
| 9 | 捕获节奏 | 300 页/帧 + 材质刷新配额 | 300 页/帧 + 12.5% 材质重捕 | ✅ 对齐（12.5% 配额重捕未单验，U3 随验） |
| 10 | 反馈流送 | feedback 驱动页分配（GPU 驱动更新，5.8） | **整链推迟**（P-G=A）：全驻留 + 距离 bucket 淘汰；`TextureReadbackRing` 已备未接 | ✗ 偏离 **D3** |
| 11 | 几何追踪 | Mesh SDF / Global SDF / Far Field 软件层 + 硬件 RT 双栈 | 只有硬件 ray query（TLAS/BLAS）；CPU BVH 仅供 card 构建（U0） | ⊘ 不抄 **N1** |
| 12 | mip 链 | FinalLighting **单 mip 持久图**，粗级靠页表 ResLevel | `MipDownsampler` + `mipdown.compute`（13-tap 三角核）+ 按 mip 建视图（U0 已落码，GPU 验收归 U3） | ◐ 简化 **D1**（预期差异，见 §4） |

---

## 3. 未落地部分（U3~U6）

### U3 供给光照

| # | 环节 | UE 5.8.4 | 本引擎（设计） | 判定 |
|---|---|---|---|---|
| 13 | card tile | 8×8 texel；`MaxLightsPerTile` 默认 8（可选 4/8/16/32），按强度×衰减排序取前 N | 同：tile 8 灯两级列表（per-tile top-N → 重排 per-card-tile 数组，24bit offset + 8bit num） | ⌛ 对齐 |
| 14 | 直接光预算 | texel 预算 = 总量/32 + 16 桶 log₂ 距离优先级直方图 + update speed 缩放 | 同（texel 预算/32 + 16 桶优先级） | ⌛ 对齐 |
| 15 | texel 阴影 | 光衰减 mask（距离/light function/IES/体积云）标 incomplete → 离屏 SDF **或** HWRT 追线 → `ShadowMaskTiles`（8bit/texel）；tile-灯一致位图：上轮全同则本轮 2×2 quad 追 1 线（`WaveActiveBitAnd`）；wave 级 `WaveActiveAllTrue` 整 tile 短路 | 同构（**只走 HWRT**，无 SDF 备路）：光衰减 mask + 追线 → `ShadowMaskTiles` + tile-灯一致位图 + wave 全同短路 | ⌛ 对齐（实现面缺 SDF，见 N1） |
| 16 | 海量灯 | stochastic 随机版（每 texel 随机 1 盏 + 权重 + 时域） | 不做 | ⊘ 不抄 **N2** |
| 17 | Radiosity 探针 | 4 texel 间距、每探针 4×4=16 方向（hemi-octahedral）、读**上一轮** FinalLighting（单 mip bilinear）→ 天然多 bounce | 同：4 texel、半球 16 线、读上轮 FinalLighting、2-band SH、texel 预算/64 | ⌛ 对齐 |
| 18 | Radiosity 时域 | 最多 **4 帧**累积（`MaxFramesAccumulated=4`，`UpdateFactor` 控节奏） | **未写**（设计档只写"读上轮 FinalLighting"） | ⌛ **开口 R4** |
| 19 | 天光 | SkyLight SH 进 IndirectLightingAtlas 初值 + 追踪 miss 回退（立方图/SH，带 SkylightLeaking 按命中距离渐显） | 首版 miss 落 `giSkySetting` **常量**（无方向）；SH9 归 REND-23-A 独立批 | ✗ 偏离 **D4** |
| 20 | 合成 | `FinalLighting = (Direct + Indirect) × albedo/π + emissive`；emissive 只在合成时加（不进单张图，多 bounce 靠上轮 FinalLighting 带入） | 同式 | ⌛ 对齐 |
| 21 | 选级 | 虚拟页 ResLevel（3~11），feedback 按锥宽 `SampleRadius` 算 DesiredResLevel 查页表 | 自身 atlas mip 链 `textureLod`（128² 页对齐，mip 各级页边界完整）（P-A=B） | ✗ 偏离 **D1** |

### U4 命中改采样

| # | 环节 | UE 5.8.4 | 本引擎（设计） | 判定 |
|---|---|---|---|---|
| 22 | 采样四件套 | 越界丢弃 / 锥宽选级 / 投影角权重（轴投影平方）/ 深度拒绝 | 同四件 | ⌛ 对齐 |
| 23 | 深度拒绝的必要性 | 必需（card 把网格压扁成近似面，得靠深度比较挡背面/前景） | 我们命中是 TLAS **精确三角形** + 插值 UV/法线，材质侧不需要；**只在低分辐亮度缓存上采样时**用来防跨面漏光 | ⌛ 对齐（口径收窄，见 N5 注） |
| 24 | GI 与反射同源 | 反射默认也读 Surface Cache（hit lighting 为可选质量档） | 同源；代理表降为 hit lighting 档 | ⌛ 对齐（反射 Pass 已删，U4 重建） |
| 25 | Hit Lighting 档 | 三档（Surface Cache / Hit Lighting / 混合） | 代理表 L1~L3 降级为回退 + 可选质量档（§9.6） | ⌛ 对齐 |

### U5 收集器

| # | 环节 | UE 5.8.4 | 本引擎（设计） | 判定 |
|---|---|---|---|---|
| 26 | 探针密度 | 16×16 像素（质量≥6 变 8）；探针位置 tile 内 Halton 抖动 | 16px（P-B 无质量档） | ⌛ 对齐 |
| 27 | 自适应探针 | 深度/法线断裂 tile 额外开探针池（`AdaptiveProbeAllocationFraction=0.5`，总数 ≤1.5 倍） | 未写 | ⌛ **开口 R7** |
| 28 | 方向数 | 八面体 8×8 = 64 向（质量档 4/8/16）；逐帧蓝噪声换向（8 相位环） | 64 向八面体 + 8 相位环蓝噪声 | ⌛ 对齐 |
| 29 | 重要性采样 | 默认开（按 GBuffer 粗糙度生成 BRDF-PDF 方向） | 未写 | ⌛ **开口 R8** |
| 30 | 探针滤波 | ±1 十字 gather（disocclusion 扩 8 邻域），权重 = 深度位置 + 命中角 10° 截止 + 无效剔除 + contact shadow 距离钳制 | 同十字 gather | ⌛ 对齐 |
| 31 | 转辐照度 | 6×6 八面体辐照度（`IrradianceFormat=1`）；SH3 仅特定组合 | 6×6 八面体（P-C=A） | ⌛ 对齐 |
| 32 | 探针级时域 | 存在但**默认关**（`TemporalFilterProbes=0`） | 同：像素级时域为主（P-B=A）；原「共用 `RTDenoiser` prevViewProj/jitter 基建」已随 B8 降噪链删除（2026-11-30），U5 按同口径对 UE 源码取证重建 | ⌛ 对齐 |
| 33 | ShortRangeAO / bent normal | 默认开：horizon-based 全分辨率屏空间（HZB、2 slice×3 step）；bent normal 混进积分 lighting normal + multi-bounce AO 恒应用；口径是「方向修正 + 乘法遮挡」不是 `1-AO` | 进 U5 范围（P-D=A） | ⌛ 对齐 |
| 34 | 4 探针积分 | 4 最近探针双线性 + 深度权重（`InterpolationDepthWeight=1.0`，foliage 0.25）+ 末尾清未用 tile | 同 + 随机单探针插值 | ⌛ 对齐 |
| 35 | 像素级时域 | 速度图重投影，`HistoryDistanceThreshold=0.01`（foliage 0.03），破了丢历史 | 同口径（未抖动 viewProj 重投影 + 3×3 min/max 钳制 + NaN 保险丝；原 `rtPrevViewProjFor` 实现已随 B8 降噪链删除，U5 按 UE 源码取证重写） | ⌛ 对齐 |
| 36 | 终集路径 | 三条：Irradiance Field（低端）/ Screen Probe（默认）/ ReSTIR（SM6 限定 prototype） | 只有 Screen Probe 一条 | ⊘ 不抄 **N3** |
| 37 | 追踪形状 | 硬件路径单 Pass 内跑完整栈（屏幕追踪 → TLAS → miss 回退），无压缩分批，靠 SER | 同（HWRT 一次到底） | ⌛ 对齐 |

### U6 余量

| # | 环节 | UE 5.8.4 | 本引擎（设计） | 判定 |
|---|---|---|---|---|
| 38 | Radiance Cache 结构 | 4 clipmap × 48³，extent 2500，DistributionBase 2；每探针 32×32 八面体 radiance + irradiance SH + occlusion + SkyBentNormal | 4 层 clipmap 48³、八面体 32×32 | ⌛ 对齐 |
| 39 | RC 预算 | 100 探针/帧（会被 update speed 缩放、按 trace cost 1/4/16 计权），距离直方图分桶选取，探针保留 8 帧 | 100 探针/帧 | ⌛ 对齐（缩放/计权/保留帧数**未写**，开口 R9） |
| 40 | RC 定位 | FinalGather 超距/miss 默认读；粗糙**反射**读 RC 默认关（仅 roughness 0.2~0.35 区间可选） | FinalGather 超距/未命中回退；反射读 RC 不做 | ⌛ 对齐 |
| 41 | 半透明 GI | Translucency Volume | 后置 | ⊘ 暂不做 **N4** |
| 42 | 组件合并控页 | `MeshCardsMergeComponents` 默认开（按 RayTracingGroupId） | 暂不抄 | ⊘ **N6**（大场景再看） |

---

## 4. 偏离登记（逐条带复评条件）

| 编号 | 偏离点 | 影响面（用户能看到什么） | 复评条件 |
|---|---|---|---|
| **D1** | 采样选级走自身 atlas mip 链，不走虚拟页 ResLevel（P-A=B，§9.7 已标「已知刻意偏离」） | 粗级是「同页降采样」，不是「更粗一档的 card 页」。远处/粗糙反射的模糊是各向同性 mip，不像 UE 那样每级都对齐到完整 card。极端掠射角下 mip 与页边界对齐可能露边 | atlas 破 16×16 页阵（页 >256）时重新评估 ResLevel |
| **D2** | 捕获分辨率一刀切、页永不换代（P-F=A） | 近处小物体 card 偏糊 / 远处大物体 card 浪费 texel，二者不能同时最优 | 页 >32×32（atlas 破 4096²）或实测近景明显糊时 |
| **D3** | 反馈流送整链推迟（P-G=A） | 场景超过 2048² 全驻留能力时，靠距离 bucket 淘汰 → 可能出现页抖动（进出视野时反复捕获） | 页满实测发生抖动，或进大场景阶段 |
| **D4** | 天光 miss 回退用常量 `giSkySetting`，无方向性 | 室内天光偏平：天花板与地面收到同样天光；阴影区「漏天光」的方向不明显 | REND-23-A（SH9）或 U6 之后 |
| **D5** | card 构建 5 条射线 vs UE 32 条 | 薄壁、镂空、植被的 card 覆盖不全 → 落 hit lighting 回退（不是错，是退化） | U3 验收后按覆盖率追加 |
| **D6** | 无 `dispatchIndirect`（§9.2 判定可跳） | U3 的 texel 预算调度走主机侧计数截断，而非 GPU 驱动式分批 | 预算调度成为帧时间尖峰来源时 |
| **D7** | Radiosity 时域累积帧数未定（UE = 4 帧） | 间接光刷新有延迟；帧数越大越平滑越滞后 | **U3 开工前必须定**（R4） |
| **D8** | 无 SDF，texel 阴影只有 HWRT 一条路 | 非 ray query 设备完全跑不了 Lumen（UE 有软件层可降级） | 明确放弃软件兼容层，本项长期成立 |

> **D1/D2/D3 是同一条链上的三个简化**，共同的根因是「页表只有 card→页 一层映射」。三者叠加后与 UE 的差距集中在**大场景 + 近景细节**，不在中小场景的中景。Cornell 盒这类 demo 尺度看不出差异。

---

## 5. 明确不抄（理由成立，不再讨论）

| 编号 | 不抄项 | 理由 |
|---|---|---|
| **N1** | Mesh SDF / Global SDF / Far Field | 已有硬件光追 + TLAS，SDF 只是「无 RT 硬件兼容层」，抄它等于两套追踪实现 + 两套场景几何（brick/mip/coverage 膨胀），收益为负 |
| **N2** | stochastic 随机版直接光（MegaLights） | 单场景灯数量远低于触发阈值；引入随机化要配时域，成本不划算 |
| **N3** | ReSTIR Gather / Irradiance Field 两条备选终集 | reservoir 需 Jacobian + 阴影射线验证 + 历史管理，是 screen probe 之上第二层复杂度；Irradiance Field 是低端档，我们没有该目标平台 |
| **N4** | Translucency Volume（半透明 GI） | card 只覆盖不透明几何，先做主干 |
| **N5** | 深度拒绝的「全程开启」 | 我们命中精确三角形，材质侧不需要；只在低分缓存上采样时用（防跨面漏光） |
| **N6** | `MeshCardsMergeComponents` | demo 尺度页数不紧张 |
| **N7** | 6 轴投影近似 card 构建 | Cornell 盒内壁是几何内侧，AABB 投影拿不到内表面 → 盒内 GI 又变灰（已实测过的病） |

---

## 6. U3 开工前必须先定的开口

| 编号 | 开口 | 现状 | 为什么现在定 |
|---|---|---|---|
| **R1** | atlas 多 mip 默认视图当 storage 绑 | U2 留观（VVL 未报备查） | U3 要写多张光照图 + mip，绑定口径不一致会在第一批就炸 |
| **R2** | `cardMin` 深度基准 = 世界 AABB min 而非 OBB 近面 | U2 留观 | radiosity 射线起点与 depth 层比较都依赖它 |
| **R3** | texel 预算调度的主机侧实现（无 `dispatchIndirect`） | 未定 | 决定 U3 的 Pass 拆分粒度 |
| **R4** | Radiosity 时域累积帧数（UE=4） | 未写 | 直接决定间接光延迟与平滑度（D7） |
| **R5** | 光照图格式与 mip 页对齐（Direct/Indirect/Final × R11G11B10F + 128² 页对齐） | 部分定 | 与 D1 的 mip 链口径绑定，改一次要动三个 pass |
| **R6** | `ShadowMaskTiles` 位图格式（8bit/texel）与 RHI storage 支持 | 未定 | 决定 tile 一致位图能否按 2×2 quad 降采样 |
| **R7** | 自适应探针是否进 U5 首版（UE 有，占位率 0.5 上限） | 未写 | 决定探针缓冲是否要留额外容量 |
| **R8** | 重要性采样开关是否进 U5 首版（UE 默认开） | 未写 | 影响 U5 的射线预算账 |
| **R9** | Radiance Cache 的 update speed 缩放 / trace cost 计权 / 探针保留帧数 | 未写 | U6 实装时才需要，但结构要预留 |

---

## 7. 验收与销账方式

- 每批收工时，把本档对应行改判为 ✅ 并把「实际做法」替换掉「设计」列；
- 出现新偏离 → 在 §4 追加编号（D10、D11…），写清影响面与复评条件，不写进代码注释；
- 与 `Engine_Lumen_Plan.md` §9.4 的关系：§9.4 管「这一批做什么、怎么算过」，本档管「和 UE 差多少、差在哪、为什么」；
- **算法口径（2026-11-30 用户拍板）**：实现面算法**默认从 UE 源码取证照抄结构**（读思想、按 EULA 自己重写，不搬源码——`Ue_Lumen_Reference.md` §17；源码在本机 5.6-release 检出），**不自创**；无 UE 对应件的自创仅限 §4 登记偏离的伴生件（如 D1 的 mip 滤波）；§6 开口优先取 UE 缺省值（R4=4 帧等），UE 没有对应答案才自行设计并回 §4 登记。
