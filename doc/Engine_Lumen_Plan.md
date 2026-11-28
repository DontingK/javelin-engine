# Lumen-lite（世界空间材质缓存 RTGI）推进计划

> 版本：v0.1（2026-11-28，立项——用户拍板「换方案，直接上 Lumen」；SVGF-lite 降噪层已于同日先行落码并部分实机见效：阴影 copy 链 + TAA 式 3×3 邻域钳制 + NaN/Inf 保险丝 + ATrous `posTol` 钳上限 0.30 + 重投影改未抖动矩阵 + RT 阴影单帧 8-tap 锥内采样）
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

| Lumen 支柱 | UE 形态 | 本引擎取舍 |
|------------|---------|------------|
| Mesh Distance Field 软件光追 | 无 RT 硬件的兜底路径（每 mesh SDF 体素） | **整个砍掉**——本引擎已有硬件 ray query + TLAS（B2），验收卡为 RTX，不需要兼容兜底 |
| Surface Cache | mesh card atlas 烘焙反照率/法线/发光 | **精简版 = 材质代理表**：不烘 card atlas，GPU 侧 per-mesh 查表（反照率常量/贴图 + emissive + 顶点数据地址） |
| Final Gather | 屏幕探针 + 辐射度注入 | **保留现状**：逐像素半球采样 + SVGF-lite 降噪链（2026-11-28 已修）——命中点亮度来源换真值源即可 |
| Radiance 缓存 / 多 bounce | 探针体注入 | **后置**（本档不含，见 §6 L4） |

一句话：**Lumen-lite = 现有逐像素光追管线不动，命中点着色从「屏幕反查」换成「世界空间材质代理表」**。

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
| **L3** | 自发光进 GI（emissive 字段 + 命中点亮度加项） | 发光物体照亮场景（REND-23-E 销账） | L1 |
| **L4**（可选后置） | 辐射度缓存：屏幕探针/世界探针注入，二 bounce 近似（REND-23-H 候选） | Lumen 形态完整 | L1~L3 验收后另立项 |

**刻意的顺序**：L1 常量反照率先行——Cornell 盒墙体就是纯色材质，常量反照率已足够验证「真值源换完没有」；L2 的顶点直读 + 合图是工程大头，放在数据面验收之后，避免一次背两类风险（与 B3「先可视化再接入」同一方法论）。

### 3.3 开工前 API 确认项（红线 4：不确定即查，查不到问用户）

- `GL_EXT_ray_query` 命中信息三件套：`rayQueryGetIntersectionBarycentricsEXT` / `rayQueryGetIntersectionPrimitiveIdEXT` / `rayQueryGetIntersectionInstanceCustomIndexEXT`——`raytrace.compute`/`rtgi.compute` 已用 GL_EXT_ray_query，glslc 编译验证即可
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
5. **L3**：发光物体照亮周边表面（自发光 GI 实机可见）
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
- **镂空/动态/多 bounce** 均不在本档范围（P5/P6/§2 L4），REND-23 相应子项保持独立批

## 7. 与既有文档的关系

- `Engine_RayTracing_Plan.md`：REND-23-D（屏外真材质）由本档 L1/L2 销账；REND-23-E（自发光）由 L3 销账；REND-23-H（二 bounce）候选落点 = 本档 §2 L4；REND-23-B（二次可见性）首步已落、完整形态随本档命中点亮度公式定稿
- `Vulkan_Pitfalls.md`：本档实装排障坑点继续归档（buffer_reference 坑位预留）
- `Engine_Material_Design.md`：材质代理表字段与 Material 数据面的映射关系，落码时回流该档 §4 桥接节
