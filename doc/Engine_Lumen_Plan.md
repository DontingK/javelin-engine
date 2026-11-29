# Lumen-lite（世界空间材质缓存 RTGI）推进计划

> 版本：v0.12（2026-11-29，**拍板改走 UE 形态主路径（用户指令「直接按 UE 方案重构」）**——v0.5~v0.11 六轮修噪证明像素域收集到底（1/16 是「能接受的最慢」，再慢即拖影、而 1/16 的样本量压不住方差），lite 探针（§8）也不再是主线，**直接上 UE 的四段供给链 + 探针收集器**：Mesh Cards → Surface Cache（页表 + 物理 atlas）→ 直接光 1/32 / Radiosity 1/64 → FinalLighting + mip 链 → Screen Probe Gather → Radiance Cache。**能力核算已完成（不是猜）**：atlas 子区域渲染（`PassDef.addColorOutput` + `clearRegion` LOAD 保矩形外 + `setViewport/setScissor`）、多颜色附件、`mipLevels` 链、`TextureViewDesc(baseMipLevel)` 按 mip 建视图、`SamplerMipmapMode` 锥选级、`TextureReadbackRing` 反馈回读**全部已有**，RHI 缺口只剩 `dispatchIndirect`（硬件路径不需要压缩分批，可跳）与 **CPU BVH（card 构建必需，见 §9.3）**。批次 U0~U6（§9.4），U1 起与现有 RTGI 两条链并存（`--gi=pixel|surface` 开关），验收后再切默认，**不拆现有管线**。L1~L3 代理表降级为 UE 同款 **Hit Lighting 档**（硬件光追精确档），不废弃。不搬 UE 源码，只按算法重写（§17.4 纪律））

> 版本：v0.11（2026-11-29，**流程重定向：像素域收集 → 探针收集器（对标 UE Lumen 流程与算法）**——用户判断「主要应该还是流程和算法问题」，据此逐条对标 UE 逐帧顺序（参考档 §12）与 Screen Probe Gather 十步（§8）：现状 `rtgi.compute` 把「场景更新（视角无关）」与「收集（视角相关）」压进同一个逐像素 compute，**噪声 / 块噪 / 拖影三症同源**——方差落在像素域，只能靠像素域平均（块噪）与长时域平均（拖影）去压，压噪必拖影，参数永远两头堵。目标流程五段 = 场景更新（预算化）→ 探针收集（16px/探针、16→64 向）→ 探针级方向域滤波（八面体 gather + 探针时域）→ 4 探针逐像素积分 + 像素重投影 → 合成（`uGi` 消费点不变）。数值账：1080p 16px 探针 × 16 向 ≈ 13 万射线/帧，vs 现状 8 spp × 200 万像素 ≈ 1600 万——**射线量降两个数量级，这是探针流程同时更便宜、更干净的原因**。批次 R1~R5（骨架 → 方向密度 → 采样算法（BRDF 重要性采样 + 发光体 NEE）→ 世界空间辐亮度缓存（二 bounce）→ 预算/失效），详见 §8。退役 per-pixel 8 spp 主路径、1/8 屏空间缓存（视角相关的根）、3 迭代 ATrous 主链（降为调试精修）；**保留代理表 L1~L3 全部成果**（真值源、顶点直读、emissive 项、重投影口径）。**v0.10 三修仍待用户复验，复验通过后按 R1 开工**）
> 版本：v0.10（2026-11-29，**L3 三验修噪收官（A/B 断案 + 时域恒地板）**——用户四组 A/B 实测：默认=仅渗色区噪点；`--rtDenoiseBypass` raw 雪花且**移动/旋转零拖影、照明全对**（噪声源与拖影源就此断案：噪声 = emissive 稀疏命中 raw 雪花、拖影 = 时域历史，采样端无罪）；`--giLowCache=false` 更糟；`--rtNoTemporal` 噪点「好了不少」又拖影——**查实开关缺口**：`--rtNoTemporal` 只关 per-pixel 路径，低分累积照跑（`RTGIPass` 低分挂载未查 `temporalEnabled()`）。工况背景 = **用户关方向光（纯 GI 照明）**，GI 噪声从「局部亮度成分」变「全画面亮度」，时域短板全幅放大——前两轮修在直接光打底工况验收的盲区。三修（全 Java 零重导）= ①**时域混合恒地板** `GI_FEEDBACK_FLOOR = 1/16`（`--giFeedback=N` 可调）取代动静分档（移动 1/32、静止 1/33）——慢混合即纯 GI 工况肉眼拖影、emissive 收敛上百帧（NoTemporal 空间面已实测有效，方差压制交格聚合 + 3 迭代 ATrous）；②低分路径挂载补查 `temporalEnabled()`（开关缺口）；③无其他改动（1/8 降档 + 3 迭代 ATrous 维持）。**待用户复验**；残余细噪的下一档 = 变差引导 α（REND-23-I 提前，方差大的格子快速换新）或发光体重要性采样）
> 版本：v0.9（2026-11-29，**L3 二验修噪（emissive 高亮块噪）**——用户复验「点亮✅ 移动✅ 但好多噪点完全看不了」：根因 = **稀疏高亮命中 × 1/16 低分大块**——8 spp 半球采样打小球（立体角 ~0.05 sr）是二值大方差采样（命中 ~30 / miss ~0.5，raw σ≈2.3），1/16 格（半分 8×8）的均值方差固化成 16×16 全分**块噪**，ATrous 1 迭代（step 1/2，支撑 ±4 半分）跨不过块；三修 = ①`rtgiLowFor` **1/16→1/8**（块半分 8×8→4×4；shader ratio 自适应 4、st=1 → 格内 4×4 全采样 16 点聚合**不变**；共享状态尺度 8 全分像素，#63 漂移同步机制保留）②低分路径 ATrous **1→3 迭代**（step 1/2/4，支撑 ±8 半分，跨块平滑；保边权守几何边界）③SPP 已是 8 不再动（射线预算非短板，结构面是）。**待用户复验**；若仍有残余块噪，下一档 = /4 降档或变差引导 α（REND-23-I 提前））
> 版本：v0.8（2026-11-29，**L3 首验两修（发光强度量级 + 物体移动拖尾）**——用户验收反馈「强度 2/8 照亮范围很小、盒子照不亮」「移动时原位置慢慢消失」：①强度 = 辐射亮度，照亮能力 = 亮度×发光面立体角，小球 r0.25@1.5m 仅 ~0.05 sr、8 只剩 ~0.3 与 ambient 同量级——`Emissive.shader` 滑条上限 8→64（非 bug，Unity 同语义 demo 常开几十上百；大发光面功率∝面积天然更亮）；②拖尾根因 = 失效判据只覆盖相机运动、物体自身移动无判据，age 无上限 ⇒ 旧值按 1/age 消散秒级拖尾——`rtdenoise.compute` temporal/lowAccum 两路 α 改 `1/(min(age,32)+1)`（α 地板 1/33，拖尾/爬升压到约半秒；代价 = 静止噪声不再无限下降，低分格聚合上百样本无感；逐物体精准失效归 P4-12）；glslc 已过。**待用户复验**）
> v0.7（2026-11-29，**L3 自发光 GI 落码（待用户编译验收）**——①属性约定 = `_EmissiveColor`（COLOR，缺省白）+ `_EmissiveIntensity`（Range(0,8)，缺省 1），`.shader` Properties 声明即 MaterialBlock 自动打包（零桥接改动）；②**自身发光载体 = 新内置 `Emissive.shader`**（Unlit 直出 `_EmissiveColor×强度`，default.shader 同构单 Forward Pass）——HYBRID 档 GBuffer 无 emissive 通道，给 Standard 加属性会「调了不亮」，发光体自身观感由 Unlit 直出承载（PBR 材质自发光归 REND-23-E 后置）；③代理表行 64→80B：第三列 `vec4 emissive`（rgb = 颜色×强度 CPU 预乘、a 预留；`shading.zw` 仍预留不解冻——两槽装不下 RGB）；④`rtgi.compute`/`rtreflect.compute` 命中亮度加 `+ emissive.rgb`（**不乘 albedo**——Lambert 发光体 radiance 与入射方向无关，只吃接收余弦；加进 hitColor 会被 baseColor 连乘，落码时已纠）；⑤两 .compute 已过 glslc（vulkan1.3）。**待用户编译验收**：两 .compute 重导 SPIR-V、`RayTracingScene` 重编、`Emissive.shader` 经 releaser 释放导入；**发光体须 `castShadow=true`** 才进 GI 射线遮挡集（mask 0x01 口径）；验收 = Cornell 盒内放 Emissive 球/板照亮邻墙 + 反射里发光体直出（清单 5））
> v0.6（2026-11-29，**低分缓存 + 阴影链降噪用户实机验收通过**——①「盒内暗区水流」随 1/16 辐照度缓存（v0.5）**确认消失**（用户："流水没了，看起来正常了"）；②新暴露「阴影边一片噪点、旋转相机时颗粒游动」定性为**上轮为杀半影流动把阴影链 temporal 一并关掉**的副作用：定相位后 8 tap 只有 8 级灰度、逐像素固定相位就成了颗粒（Pitfalls #62 修法③），故 13 修 = `rtshadow.compute` TAPS 8→16（定相位下 tap 数即量化级数）+ `RTShadowPass.SHADOW_TEMPORAL` 默认改 `true`（相位已不随帧变 ⇒ 静止帧 raw 恒定、累积不漂，旋转时才压闪，α 地板 1/32 保跟手）；`rtshadow.compute` 已过 glslc。用户验收：「现在好了不少，看起来正常了耶」。未提交待用户指令（红线 13））
> v0.5（2026-11-28，**GI 低分辨率辐照度缓存落码（L4 前置，Pitfalls #63 根治）**——「盒内暗区水流」第十二轮定位：染色诊断（`--rtDenoiseDebug`）确认 temporal 全屏零拒绝 ⇒ 重投影/矩阵/uv 完全正常，流水是 per-pixel 累积自身的独立漂移；先试入口保边 3×3 平滑（耦合半径 3 像素）压不住几十像素尺度低频，改**时间状态只放 1/16 分辨率格子**：`RenderingSystem.rtgiLowFor` 新增 RGBA16F ping-pong 缓存（一格覆盖 16×16 全分辨率像素），`rtdenoise.compute` 新增 MODE_LOW_ACCUM（块均值 + 格上累积）与 MODE_LOW_UP（双线性上采样），相邻像素读同一格 ⇒ 漂移同步、流动纹理无处生成，顺带每格聚合上百样本压噪点；`RTGIPass` 链改 raw→LowAccum→LowUp→ATrous 单迭代精修，per-pixel 路径保留给 `--giLowCache=false` 与染色诊断；新增排障开关 `--rtNoTemporal`/`--rtNoAtrous`/`--rtDenoiseDebug`/`--giTemporal`/`--giLowCache`/`--rtShadowTemporal`。**待用户编译验收**：`rtdenoise.compute` 需重导 SPIR-V，`RTGIPass`/`RTDenoiser`/`RTReflectPass`/`RTShadowPass`/`RenderingSystem` 需重编；RHI 零改动）
> v0.4（2026-11-28，**L2a 落码待编译验收**——buffer_reference 顶点直读 + 反射同源切换：代理表 32→64B/行（baseColor vec4 + shading vec4（x=粗糙度 y=金属度 zw 预留）+ vertexAddr/indexAddr uvec2 + meta uvec4（stride/NORMAL/UV0 字节偏移/flags，缺属性 = -1 走回退））；Mesh 新增光追代理访问口（vertex/indexBufferDeviceAddress/vertexStride/attributeByteOffset，canonical 序与 layout.attributes 对齐）；`rtgi.compute` 命中法线改重心插值（objToWorld 变换、无 NORMAL 回退 -dir）、SPP 采样加逐像素×逐帧 hash 方位角旋转（B8 时域累积的解相关前提——同相位采样噪点位置恒定、累积无效）；`rtreflect.compute`/`RTReflectPass` 屏幕反查整体删除（projectToScreen/uAlbedo/viewProj 退役、set0 binding5 → STORAGE_BUFFER 代理表、push 144→96B、一级表面粗糙度 lobe 仍取 G-Buffer 材质图）；GL_EXT_buffer_reference_uvec2 选型（SSBO 存 uvec2 规避 int64 扩展）；**随验坑 Pitfalls #56：UINT16 索引缓冲按 uint 直读 → buffer_reference 越界读 → 设备丢失，flags bit0 带位宽 + shader 按 uint 字拆半修复**；两 .compute 已过 glslc（vulkan1.3）编译。**待用户编译验收**：两个 .compute 需重导 SPIR-V；RHI 零改动（bufferDeviceAddress 已随 B1 启用）；多子网格材质错位为已知边界（§6））
> v0.3（2026-11-28，**L1 用户实机验收通过（「看起来没问题」）**——材质代理表数据面全链生效：Cornell 盒命中点材质真值源 = 世界空间代理表，屏幕反查三条先天性病（REND-23-D）随 L1 销账；`rayQueryGetIntersectionInstanceCustomIndexEXT` 经 glslc 编译实锤可用。下一批 = L2 顶点插值 + albedo 合图（§3.2，P4 反射随切））
> v0.2（2026-11-28，**L1 落码待编译验收**——材质代理表数据面全链：`RayTracingScene` 在 `build` 同步刷新 customIndex 对齐 indexTable 的 SSBO（`MaterialProxy` 32B/行 = baseColor vec4 + 预留 vec4（L3 自发光/flags），hostVisibleCoherent 随 build 全量重打包——setColor 无 revision 可比对的稳态口径；容量随 indexTable 幂次扩容、旧缓冲与 TLAS 扩容同口径即弃）；`RTGIPass` set0 binding4 反照率采样器 → STORAGE_BUFFER 代理表、push 128→80B（删 viewProj 加 counts.x=表行数上界防护）；`rtgi.compute` 屏幕反查整体删除（`projectToScreen` 与 uAlbedo 退役），命中按 `rayQueryGetIntersectionInstanceCustomIndexEXT(q,true)` 直查表、越界/无效回退 0.5 灰，命中法线沿用 `-dir` 回退（插值法线归 L2）。拍板点 P1~P6 按档内推荐默认执行（P4=分批：反射 Pass 本批不动、L2 随顶点插值切换）。**待用户编译验收**：`rtgi.compute` 需重导出 SPIR-V；GLSL 命中索引 API `rayQueryGetIntersectionInstanceCustomIndexEXT` 按 GL_EXT_ray_query 规范落码，以 glslc 编译为准）
> v0.1（2026-11-28，立项——用户拍板「换方案，直接上 Lumen」；SVGF-lite 降噪层已于同日先行落码并部分实机见效：阴影 copy 链 + TAA 式 3×3 邻域钳制 + NaN/Inf 保险丝 + ATrous `posTol` 钳上限 0.30 + 重投影改未抖动矩阵 + RT 阴影单帧 8-tap 锥内采样）
> 定位：`Engine_Roadmap.md` §4.1 光追线；`Engine_RayTracing_Plan.md` **REND-23-D 的根治方案**（屏幕反查三条先天性病）；REND-23 其余子项按本档批次重新挂靠。
> 参考口径：UE5 Lumen **公开算法资料**（Epic 官方文档、Siggraph/GDC 技术演讲）——**只参考算法，不搬 UE 源码**：UE 源码为 EULA 授权（可读不可移植），且数万行级团队工程无移植现实性。本档全部设计按公开算法描述在本引擎架构上重新实现。

---

## 1. 动机：屏幕反查的三条先天性病

现状 RTGI（B7）/ 反射（B9）的命中点材质来源 = **屏幕反查**（命中点投影回本帧屏幕，取该像素 G-Buffer 反照率/法线；屏外/背面回退常量 0.5 灰）。这是零显存换来的架构，代价是三条降噪层治不好的病：

| 病 | 表现 | 归档 |
|----|------|------|
| 屏外信息丢失 | 命中点在本帧屏幕外 → 0.5 灰色回退，间接光偏灰 | REND-23-D |
| 视角相关重排 | 换视角 `uGi` 明暗整幅重排（已定性为设计缺陷非 bug） | REND-23-D |
| 背面/遮挡面回退 | 命中盒内天花板内壁、物体背面等屏内不可见面 → 同样灰色回退 | REND-23-D |

**实机锤点**：Cornell 盒是最差劲场景——盒内壁命中点大半不可见于屏幕，红/蓝墙的 color bleeding 根本出不来，盒内间接光整幅偏灰。2026-11-28 SVGF-lite（降噪层）只治收敛，治不了真值源——用户实机验收「亮度恢复但 bleeding 出不来」即此证。

业界答案对照（2026-11-28 拍板）：

| 方案 | 治什么 | 不治什么 | 取舍 |
|------|--------|----------|------|
| **Lumen（世界空间缓存）** | 真值源（命中点材质与相机无关） | —— | **本档方向（最小切片）** |
| ReSTIR GI | 收敛层（reservoir 时空复用，拖影/闪烁原理性免疫） | 真值源（命中点材质仍要屏幕反查） | 后置——只有换了真值源才值得做 |
| DDGI 探针 | 鲁棒性（不漏光、不挑视角） | 低频细节（接触锐利度丢失） | 已于 2026-11-27 退役，不回头 |

**UE 搬不动的部分**：Lumen 完整体是团队年级工程——mesh distance field 软件光追、surface cache card atlas 烘焙、radiance probes 注入、screen probes final gather 四大支柱。本档只取**最必要、本引擎成本最低**的一片：命中点材质真值源世界空间化。

## 2. Lumen 四大支柱 → 本引擎取舍

| Lumen 支柱 | UE 形态 | 本引擎取舍（v0.12） |
|------------|---------|----------------------|
| Mesh Distance Field 软件光追 | 无 RT 硬件的兜底路径（每 mesh SDF 体素） | **仍然砍掉**——本引擎已有硬件 ray query + TLAS（B2），不需要兼容层；card 构建改用自建 CPU BVH 射线（§9.3），不借 SDF |
| Mesh Cards + Surface Cache | 6 轴 card 射线构建 → 虚拟页表 + 物理 atlas（albedo/normal/depth/emissive/coverage + 直接光/间接光/FinalLighting） | **照做**（U1/U2/U3）——这是「缓存辐亮度」的载体，也是 v0.5~v0.11 一直缺的那一层 |
| 直接光 / Radiosity | card tile 灯列表（1/32 刷新）+ 半球探针读上轮 FinalLighting（1/64） | **照做**（U3）——多 bounce 由 radiosity 天然给出，不另造 |
| Final Gather | 屏幕探针（16px、64 向八面体）+ 方向域 gather + 探针级时域 + 4 探针插值 | **照做**（U5）——v0.11 §8 的探针思路被吸收，但收集的输入换成「采样 FinalLightingAtlas」，不是现场着色 |
| Radiance Cache | clipmap 48³ / 100 探针预算 / 八面体 32×32 | **照做**（U6，可后置）——补屏外与远处、粗糙反射 |
| 代理表（L1~L3） | 对应 UE 的 **Hit Lighting** 档（硬件光追精确着色） | **降级保留**——命中 card 缺失/薄板/镂空时回退；反射可选走此档 |

**刻意的裁剪**（不是抄 UE 全部）：Mesh SDF / Global SDF / Far Field / ReSTIR Gather / 半透明体积（U6 之后看需求）。理由同一句话——**我们没有「无 RT 硬件」这个包袱，也不需要 reservoir 才能换来的那点收敛**。

一句话：**v0.12 = 一条「与视角无关的辐亮度供给链」+ 一个「与视角相关的探针收集器」。** 供给链（card → surface cache → 直接光/radiosity → FinalLighting + mip）负责把辐亮度提前算好；收集器只负责打射线、采样、滤波。现有代理表退为 hit lighting 回退档——它解决的是「材质真值源」，而真值源对了不等于辐亮度对了。

## 3. 方案：材质代理表（surface-cache-lite）

### 3.1 数据流

**构建期（BLAS/TLAS，已有基建）**：

- B2a 已有 `Buffer.deviceAddress()` + 每 `Mesh` 一条 BLAS；顶点/索引缓冲地址天然可得
- `RayTracingScene.build` 组装实例时 `instanceCustomIndex` = mesh 序号（现已有口径）
- **新增材质代理表**：per-mesh 一条记录（SSBO，`MaterialProxy` 数组），字段：
  - `baseColor` 常量反照率（材质 `_MainColor` 或等价；贴图缺失时的默认）
  - `albedoRect`：贴图在 albedo 合图中的 UV 矩形（L2 启用；无贴图材质 = 零矩形，走常量）
  - `emissive`：自发光颜色×强度（L3 启用；材质无自发光 = 0）
  - `vertexAddr/indexAddr/stride/uvOffset/normalOffset`：buffer_reference 直读顶点/索引缓冲用
  - `flags`：alpha cutout / 双面 / 回退标志
- **数据来源红线**：表从 `AssetManager` 缓存的 Material/Mesh 实例建——**只读 Library 产物面（内存实例），不读源文件**（红线 17 合规）。材质编辑改内存实例后触发表重建（监听材质 revision 或随 TLAS 重建刷新）

**命中后求值（`rtgi.compute` / `rtreflect.compute` 同源）**：

1. `rayQueryGetIntersectionInstanceCustomIndexEXT(q, true)` → mesh 序号 → 查 `MaterialProxy` 记录
2. `rayQueryGetIntersectionPrimitiveIdEXT(q, true)` → 三角形序号 → `indexAddr`（buffer_reference 读索引）→ 三顶点索引
3. `rayQueryGetIntersectionBarycentricsEXT(q, true)` → 重心坐标 → 插值 UV / 法线
4. 采样 albedo（L2：合图 UV 矩形内采贴图；L1：常量）→ 命中点反照率
5. 命中点亮度 = `albedo ×（GI 天光 + sunRad × ndl × sunVisible）+ emissive`（L3 加 emissive 项；`sunVisible` 二次可见性射线沿用现状 REND-23-B 首步）

**查表失败的回退**：mesh 未注册进表（动态物体/壳资源缺失）→ 回退现有 0.5 灰常量。**屏幕反查路径整体删除**（`projectToScreen` 与 G-Buffer albedo/normal 反查绑定点退役；世界位置/法线绑定保留——自身像素仍读 G-Buffer 起点）。

### 3.2 批次划分

| 批 | 内容 | 产出 | 依赖 |
|----|------|------|------|
| **L1** | 材质代理表数据面：SSBO 表（常量反照率先行）+ TLAS 实例索引对齐 + `rtgi.compute` 命中改查表；屏幕反查删除 | Cornell 盒红/蓝墙 color bleeding 出现 | 现有 B2/B7 |
| **L2** | 顶点插值（UV/法线，buffer_reference 直读）+ albedo 合图采样 | 有贴图材质的真反照率；反射 Pass 同源切换 | L1 + P1/P2 拍板 |
| **L3** | 自发光进 GI（emissive 属性 + 命中点亮度加项；**2026-11-29 落码待验收**，自身发光载体 = 新内置 `Emissive.shader`，见头部 v0.7） | 发光物体照亮场景（REND-23-E 销账） | L1 |
| **L4 → R4**（后置） | 多 bounce 改由 §8 R4「世界空间辐亮度缓存」承载（原「屏幕探针注入」设想作废——探针收集层由 R1 独立承担） | Lumen 形态完整 | R1~R3 验收后 |

**刻意的顺序**：L1 常量反照率先行——Cornell 盒墙体就是纯色材质，常量反照率已足够验证「真值源换完没有」；L2 的顶点直读 + 合图是工程大头，放在数据面验收之后，避免一次背两类风险（与 B3「先可视化再接入」同一方法论）。

### 3.3 开工前 API 确认项（红线 4：不确定即查，查不到问用户）

- `GL_EXT_ray_query` 命中信息三件套：`rayQueryGetIntersectionBarycentricsEXT` / `rayQueryGetIntersectionPrimitiveIndexEXT` / `rayQueryGetIntersectionInstanceCustomIndexEXT`——`raytrace.compute`/`rtgi.compute` 已用 GL_EXT_ray_query，glslc 编译验证即可
- `GL_EXT_buffer_reference`：shader 内 buffer_reference 直读顶点/索引缓冲——`bufferDeviceAddress` 特性 B1 已启用；需验证 glslc 支持 + LWJGL `Buffer.deviceAddress()` 值正确（B2a 已验证用于 AS 构建，同路径）
- 合图方案（P1）：现有 `DescriptorType.COMBINED_IMAGE_SAMPLER` 即可承载，零 RHI 新能力
- 若 P2 改走 bindless storage array 则需 descriptor indexing 能力——**本档默认 buffer_reference 直读，不引入 descriptor indexing**

### 3.4 与反射 Pass 的关系（同源受益）

`RTReflectPass` 命中点着色同换查表：屏外命中（反射射线打到屏外物体）不再偏灰。L1 阶段反射仍走屏幕反查还是同步切换——**拍板点 P4**：建议 L1 只换 GI，L2 阶段反射随顶点插值一起切（反射对法线精度更敏感，等插值法线就位观感才完整）。

## 4. 验收清单（逐批对应）

1. **L1**：Cornell 盒红/蓝墙 color bleeding 可见（盒内地面/物体表面带上邻墙颜色）；盒内壁（屏内不可见面）间接光 = 真实反照率不再偏灰
2. **L1**：换视角 `uGi` 不再整幅明暗重排（REND-23-D 销账）
3. **L1**：旋转相机无拖影/闪烁/跳动回归（SVGF-lite 不退化）
4. **L2**：带贴图材质命中点反照率 = 贴图值（RenderDoc 导出 GI raw 对照）；反射 Pass 屏外命中不再偏灰
5. **L3**：发光物体照亮周边表面（自发光 GI 实机可见）——Cornell 盒内放 Emissive 球/板（`castShadow=true`）：邻墙/地面带发光体颜色；反射档里发光体直出色；发光体自身 = Unlit 直出不参与受光
6. **全程**：`[VVL]` 零 ERROR（dbg-1）；F9/RenderDoc 可复核命中索引与表记录一致

## 5. 拍板点

| 号 | 问题 | 候选 | 建议 |
|----|------|------|------|
| **P1** | albedo 贴图组织（L2） | A. 场景 albedo 合图（atlas，零 RHI 新能力）；B. bindless sampled image array（需 descriptor indexing） | **A 合图**——现有描述符类型即可承载；bindless 留待纹理规模失控时再升 |
| **P2** | 顶点/索引访问 | A. buffer_reference 直读（GL_EXT_buffer_reference）；B. bindless storage buffer array | **A 直读**——B1 特性已启用，零新特性 |
| **P3** | 命中点天光项 | A. 保留 GI 天光常量（现状 `giSkyRadiance`）；B. 天光 SH9（REND-23-A） | **A 保留**——SH9 另批，不与真值源切换同批背风险 |
| **P4** | 屏幕反查退役口径 | A. L1 只换 GI、反射 L2 随切；B. 同批全切 | **A 分批**（理由见 §3.4） |
| **P5** | 动态物体 | A. 命中回退 0.5 灰（现状口径延续）；B. 动态 BLAS（REND-23-J）同做 | **A 回退**——动态 BLAS 仍归 REND-23-J 独立批 |
| **P6** | alpha cutout 镂空（REND-23-G） | A. 查表命中按实心（同 DDGI 时口径）；B. 镂空同做 | **A 实心**——镂空归 REND-23-G 独立批 |

## 6. 风险与已知边界

- **手动插值成本**：无 hit shader，三顶点读 + 重心插值由 shader 手动做——半分辨率 4 spp 下每像素 ~4 次插值，量可控；L2 验收时看帧耗时曲线（RenderStats F3）
- **顶点布局耦合**：`VertexLayout`（`Engine_Assets_Design.md`）的 stride/offset 须由代理表携带——顶点布局变体多时 shader 侧按 stride/offset 参数化读，不为每种布局硬编码
- **索引缓冲 4 字节对齐**：体素化批已加 4 字节补零对齐，buffer_reference 按 u32 读可直接复用该口径
- **反射观感差**：插值法线（平滑）vs 屏幕法线（G-Buffer 逐面）的反射观感差异——L2 验收时与现状对照截图存档
- **多子网格材质错位**：BLAS 按整网格（全部子网格索引缓冲）建，而代理表行按（renderer, 子网格）实例——多材质网格命中别个子网格的几何时 albedo 取错（法线不受影响）；demo 网格单子网格，先记边界（L2a 落码 2026-11-28）
- **镂空/动态/多 bounce** 均不在本档范围（P5/P6/§2 L4），REND-23 相应子项保持独立批

## 7. 与既有文档的关系

- `Engine_RayTracing_Plan.md`：REND-23-D（屏外真材质）由本档 L1/L2 销账；REND-23-E（自发光）由 L3 销账；REND-23-H（二 bounce）候选落点 = 本档 §2 L4；REND-23-B（二次可见性）首步已落、完整形态随本档命中点亮度公式定稿
- `Vulkan_Pitfalls.md`：本档实装排障坑点继续归档（buffer_reference 坑位预留）
- `Engine_Material_Design.md`：材质代理表字段与 Material 数据面的映射关系，落码时回流该档 §4 桥接节

## 8. 流程与算法对标（v0.11 稿；**2026-11-29 冻结——v0.12 主路径改 §9**，本节留作降级备选与算法索引）

> 对标只取算法与流程，不搬源码（`Ue_Lumen_Reference.md` §17.4 纪律）。UE 侧机制与常量见该档 §8/§12/§13；本档只写「我们改成什么、为什么、验收怎么判」。

### 8.0 现状诊断：一个 compute 干了两件事

现状 `rtgi.compute` = 每像素 8 spp 半球 → 命中点现场求光照（这是 UE 的 **Hit Lighting** 档，不是它的默认档）→ 像素域降噪（`rtgiLowFor` 1/8 屏空间累积 → 双线性上采样 → 3 迭代 ATrous）。

三个症状同源，都在这一步：

| 症状 | 出处 | 真实成因 |
|------|------|----------|
| raw 雪花（`--rtDenoiseBypass`） | v0.10 断案 | 8 条射线就是 8 条射线的方差，碰稀疏发光体是二值采样（命中 ~30 / 未命中 ~0.5） |
| 块噪（16×16 硬块） | v0.9 二验 | 方差在像素域，只能靠块平均去压 → 块本身固化成噪声结构 |
| 拖影（旧位置慢慢消失） | v0.8 / v0.10 | 要压噪只能长时域平均 → `GI_FEEDBACK_FLOOR=1/16` 这类地板本质是「用拖影换干净」 |

UE 的流程不同：射线打在**探针**上（16×16 像素共享一套探针），滤波发生在**方向域**（八面体图，gather / 时域 / mip 全部退化成 2D 图像操作）。所以它滤的是「辐亮度函数」，我们滤的是「图像」——这是流程差异，不是参数差异。参数调不动根因，v0.5~v0.10 六轮修在同一个捷径里打转，即此证。

另有一条 UE 默认档值得注意：**UE 不在命中点现算光**，它读 `FinalLightingAtlas` 的 mip；hit lighting 是硬件光追的「精确档」。我们 L3 的现场求值公式没错（真值源已对），但它把「供给」和「收集」合成了一次，代价就是每像素都要付一次方差。

### 8.1 目标流程（五段）

| 段 | 做什么 | 视角相关？ | 预算 |
|----|--------|-----------|------|
| ① 场景更新 | 材质代理表（已有）+ 辐亮度缓存（R4） | 否 | 每帧只刷一部分（R5） |
| ② 收集 | 探针降采样（16×16 px / 探针，tile 内 Halton 抖动位置）→ 每探针 N 方向追踪 → 命中查代理表着色（L1~L3 公式）+ 发光体显式采样（R3） | 是 | 固定 N 射线/探针 |
| ③ 探针级滤波 | 散乱轨迹插回八面体 → 探针时域累积（按重投影）→ 八面体 3×3 gather → 转辐照度 SH | 是 | 与探针数成正比 |
| ④ 逐像素积分 | 取 4 个最近探针（双线性 + 深度/法线权重）→ 像素级时域重投影（距离阈值判失效） | 是 | 与像素数成正比、极便宜 |
| ⑤ 合成 | 写 `uGi`，光照 Pass 消费**不变** | 是 | 零 |

**数值账**（这是流程选择的核心依据）：1080p、16 px 探针 ≈ 8160 个 × 16 向 ≈ **13 万射线/帧**；现状 8 spp × 200 万像素 ≈ **1600 万射线/帧**。降两个数量级，才有余量去开方向密度（R2 的 64 向仍是 52 万，依然便宜）。

### 8.2 算法决策（逐条给我们的档，不抄 UE 数值）

| 项 | UE 口径 | 我们的档 | 为什么 |
|----|---------|----------|--------|
| 收集粒度 | 屏幕探针 16 px | 16 px（质量档可到 8） | 与 UE 同档，探针数由屏幕决定 |
| 方向表示 | 八面体 8×8（64 向） | **R1 用 4×4=16 向，R2 升 8×8=64** | 先跑通流程；16 向已能看出方向域 gather 是否成立 |
| 方向存储 | per-probe 八面体 atlas | per-probe 4×4/8×8 RGBA16F（1080p 下约 4~8 MB） | gather/时域/mip 退化成 2D |
| 探针时域 | 探针级累积 + 距离阈值失效 | 同（累积在探针，不在像素） | 拖影只在像素级被放大 |
| 空间滤波 | 八面体 gather（`GatherNumMips=1`） | 3×3 gather 单迭代（R2 视观感加到 2） | 方向域低通不会糊画面边缘 |
| 输出维度 | 转 SH 辐照度 | 转 SH（RGB 各 4 系数，L1 阶） | 4 探针插值要方向，也给 bent normal 留口 |
| 逐像素 | 4 探针双线性 + 深度权重 + 重投影 | 同；`InterpolationDepthWeight=1`（植被 0.25），`HistoryDistanceThreshold=0.01` | 边缘保锐、失效即重置 |
| 采样方向 | BRDF 重要性采样（默认开） | **R3 开**：按粗糙度生成 PDF | 粗糙面省射线，是 R2 不加方向的替代 |
| 发光体 | 光源进 tile 灯列表（逐 tile 8 盏） | **R3 发光体 NEE**：代理表 emissive 行构光源列表 + 立体角权重 | 治「碰运气命中」的二值方差，v0.9 病根 |
| 失效判据 | 距离阈值，失效即重算（不做假累积） | 同，替代「运动帧一律关」 | v0.10 的恒地板是对这条缺失的妥协 |
| 更新预算 | 直接光 1/32、radiosity 1/64、反馈优先级 | R5 按帧预算表 + 反馈 | 防「要么不更新、要么全帧尖峰」 |

**刻意不抄**：mesh SDF / global SDF / far field（本引擎有 TLAS，全场景可见，不存在「屏外回退」）；card 6 轴投影（代理表 + 顶点插值更精确）；ReSTIR gather（复杂度是探针层的三倍，收益要有 reservoir 历史管理才兑现）。

### 8.3 批次与验收

| 批 | 内容 | 验收判据（可断案） |
|----|------|--------------------|
| **R1 流程骨架** | 探针降采样（深度/法线低分图）+ 16 向追踪 + 探针级时域 + 3×3 gather + SH + 4 探针积分 + 像素重投影；退役 1/8 屏缓存与 3 迭代 ATrous 主链（留调试路径） | **关掉一切时域、纯 GI 无方向光工况，画面可看**——方向域 gather 自身就够样本量，这是流程是否成立的第一判据；开时域后旋转/移动零拖影 |
| **R2 方向密度** | 16→64 向 + gather 迭代 + 自适应探针（深度/法线断裂 tile 追加探针） | 64 向下 raw 无块状结构；小物体边缘不糊、深度断裂不串色 |
| **R3 采样算法** | BRDF 重要性采样 + 发光体 NEE（代理表 emissive 行 → 光源列表 + 立体角权重 + MIS） | 纯 GI 下 Emissive 球照亮邻墙**无噪点**（v0.9 的病根消除，且不靠时域） |
| **R4 辐亮度缓存** | 世界空间 hash/clipmap 辐射探针，预算更新；命中点读上轮辐照度 → 二 bounce | Cornell 盒内二次弹射可见（REND-23-H 销账）；粗糙反射读缓存不噪 |
| **R5 预算/失效** | per-tile 有效性 + 距离阈值重置 + 每帧预算调度 + 反馈优先级 | 移动光源延迟可控（不出现整帧尖峰）；静止不糊化、移动不拖尾 |

**保留 / 退役 / 不动**：

- 保留：代理表 L1~L3 全部（真值源、顶点直读、emissive 项、`_AlphaCutoff` 口径）、重投影矩阵口径、`--rtDenoiseDebug` 一类开关（改成探针/八面体视图）
- 退役：per-pixel 8 spp 主路径、`rtgiLowFor` 1/8 **屏空间**缓存（它本身就是视角相关的根，`Pitfalls #63` 的「格上累积」只是把漂移同步，不解决视角依赖）、3 迭代 ATrous（降为可选精修）
- 不动：RHI 零改动（全 compute + 现有 RT 能力）；`uGi` 消费点与光照 Pass 不动；`rtgi.compute` 从一个「逐像素大 shader」拆成一串小分派，`RTGIPass` 内部分派改序

### 8.4 风险与红线

- **薄几何 / 深度断裂插值串色**：靠 tile 分类 + 深度权重 + 自适应探针压（R2），**不要靠加大 gather 半径**——那是走回像素域老路
- **16 向方向分辨率不足**：高光/发光小体的方向细节由 R3 的 NEE 补，不加方向数
- **屏空间探针是视角相关存储**：必然要重投影，这是 UE 也付的成本。世界空间缓存只做「命中供给（二 bounce / 粗糙反射）」，**不要拿它替代收集层**
- **顺序红线**：R1 先跑通 16 向证明「方向域滤波成立」，再上密度与采样算法；一次背三类风险会重演 v0.5~v0.10 的六轮来回

## 9. UE 形态重构（v0.12 主路径，U0~U6）

> 用户 2026-11-29 拍板：不再在像素域做增量修补，直接按 UE 的形态重构。本节只写算法与流程（不搬源码，`Ue_Lumen_Reference.md` §17.4），并给出本引擎的能力核算与阶段验收。

### 9.0 改判依据与保留物

**为什么改判**：v0.5~v0.11 六轮的共同结论是「像素域的方差只能靠像素域平均压，压噪必拖影」。UE 的质量不来自「更好的采样」，而来自**辐亮度在收集之前就已经算好并带 mip 存在世界空间**——收集器只是采样。这条链我们一直缺。

**保留**：L1~L3 代理表（降级为 hit lighting 档，见 9.6）、重投影矩阵口径、VVL/dbg 体系、`uGi` 消费点。
**不抄**：Mesh SDF / Global SDF / Far Field（无 RT 硬件兼容层，我们不需要）、ReSTIR Gather（复杂度不划算）、Mesh Cards 的 6 轴**投影近似**（要的是 6 轴**射线构建**，见 9.3）。

### 9.1 目标形态（两段，各自独立可验收）

```
[供给链 · 与视角无关 · 预算化]
Mesh Cards（离线构建）
  → 虚拟页表 + 物理 atlas 分配
  → Card Capture（每帧 300 页：albedo/normal/depth/emissive/coverage）
  → 直接光（card tile 灯列表，1/32 页/帧）
  → Radiosity（4 texel 半球探针，读**上一轮** FinalLighting mip，1/64 页/帧）
  → FinalLighting = 直接 + 间接，出 mip 链（锥半角选级）

[收集器 · 与视角相关]
Screen Probe（16 px/探针，64 向八面体）
  → 硬件 RT 求交 → 命中采样 FinalLightingAtlas（越界丢弃 / 锥选级 / 投影角权重 / 深度拒绝）
  → 探针时域累积（距离阈值失效即重置）
  → 八面体 3×3 gather → 转 SH
  → 4 探针双线性 + 深度权重 → 像素级重投影 → `uGi`
```

关键分工：**噪声的方差在「card texel 的刷新频率」上，不在「射线数」上**。这是与现状最根本的差别——现状每像素付一次方差，UE 每 card texel 每 32 帧付一次，然后被 16 px 探针 + 方向域 gather 摊平。

### 9.2 能力核算（已逐项查代码，不是猜）

| 需求 | 现状 | 结论 |
|------|------|------|
| atlas 子区域渲染（card capture 画进页） | `PassDef.addColorOutput` + `clearRegion`（CLEAR 只清矩形、LOAD 保其余）+ `CommandBuffer.setViewport/setScissor` | **零 RHI 改动**（`VulkanCommandBuffer:216` 注释即此口径） |
| 多颜色附件（5 张捕获图） | `beginRenderPass(List<colorAttachments>)`；GBuffer 已跑 3 张 MRT | 零改动 |
| mip 链存储 | `TextureDesc.mipLevels` | 有 |
| 按 mip 建视图（写 mip1..n） | `TextureViewDesc.baseMipLevel/levelCount` | 有底座，U0 需接 downsample pass |
| 锥选级采样 | `SamplerDesc.mipmapMode` = `SamplerMipmapMode` + shader `textureLod` | 有 |
| 硬件光追 | ray query + TLAS/BLAS（B2） | 有 |
| GPU 反馈回读（本帧采样了哪些页） | `TextureReadbackRing`（Picking 已用，非阻塞） | 有 |
| `dispatchIndirect` | **无** | 缺口，但硬件路径不需要压缩分批（`Ue_Lumen_Reference.md` §8 第 6 步），**可跳** |
| card 构建用射线求交 | 无 Embree | **缺口 → 自建 CPU BVH**（9.3） |

结论：**不需要新增任何 RHI 特性**，只有两处工程件（CPU BVH、mip downsample pass）。

### 9.3 Mesh Cards 构建（离线 CPU，自建 BVH）

UE 的做法是 6 轴投影 + 每体素 32 条抖动射线（Embree）+ 聚类。我们没有 Embree，但**不能退化成 AABB 投影**——原因很具体：Cornell 盒的内壁是几何内侧，从外侧做 AABB 投影拿不到内表面，card 里就没有内壁，盒内 GI 又会变灰（正是你实测的那个病）。所以必须用射线。

- 构建：每 mesh 建一次 CPU BVH（三角形，JOML 求交）→ 6 个轴对齐方向各建一张 card 网格（texel 密度 0.2/世界单位，上限 512²，最小 8²）→ 每 texel 中心沿轴法线打 1 条射线（±抖动 4 条取覆盖平均）→ 命中记覆盖/深度/法线，未命中记空洞；覆盖率低于阈值的 card 丢弃。
- 落地：结果随 mesh 资产导出（**新资产类型 `.cards`，走导入器 → Library 产物**，红线 17：运行期只读产物，不读源）。
- 预算：卡片数按 mesh 复杂度定上限（UE 默认 12/mesh，我们起步同档），大网格按子网格切。
- 已知边界：薄板/植被/镂空覆盖率低 → 该 mesh 的命中回退 hit lighting（9.6）。

### 9.4 阶段与验收

| 阶段 | 内容 | 验收判据 |
|------|------|----------|
| **U0 底座** | CPU BVH + 射线测试件；mip downsample pass 骨架（per-mip 视图写入）；`TextureReadbackRing` 反馈接线 | 单测：BVH 与暴力求交结果一致；mip 各级内容正确；回读不卡帧 |
| **U1 卡片** | `.cards` 资产 + 导入链；虚拟页表 + 物理 atlas 分配器（CPU 分配、距离 bucket 淘汰） | 直显：Cornell 盒**六面 + 内壁**都有 card；无空洞、无错位 |
| **U2 捕获** | Card Capture（正交投影 5 张 → 重采样/边距膨胀 → 物理页）；300 页/帧 + 12.5% 刷新配额 + 反馈优先级 | 直显 atlas：albedo/normal/depth/emissive 与场景一致；页无空洞；改材质后 12.5% 配额能刷到 |
| **U3 供给光照** | 直接光（tile 8 灯 + 阴影 + wave 全同短路）；Radiosity（4 texel 探针 + 读上轮 FinalLighting mip）；FinalLighting + mip 链 | **直显 FinalLightingAtlas：红/蓝墙 bleeding 已存在缓存里**（此时还没接收集器——这条验收最关键，证明供给链自洽） |
| **U4 命中改采样** | 命中 → 采样 FinalLightingAtlas（四件套：越界/锥选级/投影角/深度拒绝）；GI 与反射同源；代理表退为 hit lighting 档 | 现有 Cornell 场景 GI **无雪花**（不靠时域）；反射正确；RenderDoc 可查 mip 级别 |
| **U5 收集器** | Screen Probe Gather（16px 降采样/抖动 → 64 向追踪 → 探针时域 → 八面体 gather → SH → 4 探针积分 → 像素重投影） | 纯 GI 无方向光：关时域可看；开时域旋转零拖影 |
| **U6 余量** | Radiance Cache（clipmap、100 探针/帧预算、八面体 32×32）→ 屏外/远处/粗糙反射；半透明体积后置 | 大场景屏外 GI 稳定；二 bounce 可见；粗糙反射不噪 |

**并行策略**：U1 起新链与现有 RTGI **两条并存**（`--gi=pixel|surface`），U4 验收后才把 surface 设默认。任何一阶段失败都能退回 pixel 链，不影响你现在的可用状态。

### 9.5 现实成本与风险（不修饰）

- 体量：U1+U2（几何 + 资产链）≈ 最重，U3 是一组光照 pass，U5 是收集体。按单人节奏是**月级**，不是几天；这也是 v0.2 当初选择「最小切片」的原因。既然拍板全上，就按阶段推进，每阶段独立验收，不追求一次成型。
- 显存：5 张 4096² RGBA8 + mip ≈ 120 MB 量级；起步用 **2048²**，按场景规模再升。
- card 覆盖不全（薄板/植被/镂空）→ hit lighting 回退，属设计内状态，不弹错（红线 15 的正常域缺失态）。
- Radiosity 是全链最贵的一块（探针数 = card texel/16），1/64 刷新是必需而非可调。

### 9.6 与 L1~L3 的关系（不废弃）

UE 本身就有 **Hit Lighting 档**（硬件光追命中后现场取材质、算直接光与阴影，`Ue_Lumen_Reference.md` §9.2）。你的代理表 + 顶点直读 + emissive 项正好是这个档的实现，只是过去把它当成了唯一路径。v0.12 起它变成两个用途：

1. **回退**：card 缺失/覆盖率不足/镂空/动态物体命中时，走 hit lighting，而不是回退 0.5 灰；
2. **质量档**：反射可选用它（边缘更精确），默认仍走 surface cache（便宜）。

所以 L1~L3 的代码不删，只改「谁是默认」。这也是这轮重构里最省的部分。
