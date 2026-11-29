# Vulkan / LWJGL 陷阱记录

> 版本：v1.5
> 日期：2026-11-28
> 范围：Javelin Engine 5 RHI 实现过程中实踩的 Vulkan 规范、LWJGL 绑定、GLFW 窗口、Java NIO 陷阱，
> 以及沉淀下来的 GPU 排障方法论。每条含：症状 → 根因 → 修法 → 出处。
> 实现进度与排障过程详见 `RHI_Implementation_Progress.md`。

---

## 一、Java NIO / 内存

### 1. `ByteBuffer.allocateDirect()` 默认大端，GPU 期望小端 ★最阴险

- **症状**：顶点/索引数据上传"成功"（无报错），GPU 读到的却是垃圾值——三角形退化、花屏、
  采样乱码，一切"画不出来"类症状皆可能。回读显存可见一堆非规格化小数
  （如 `2.68E-43`、`4.6006E-41`——这是 float 字节整体错位的特征指纹）。
- **根因**：Java NIO 的 ByteBuffer 默认 **BIG_ENDIAN**；x86/GPU 数据是 **小端**。
  `putFloat(-0.5f)` 写出 `BF 00 00 00`，GPU 按小端解读成 `0x000000BF`（非规格化数 ≈ 2.68E-43）。
- **修法**：所有喂给 `UploadData` / 显存的上传缓冲，必须显式
  `.order(ByteOrder.LITTLE_ENDIAN)` 后再写数据。回读诊断同理按小端解读。
- **出处**：2026-09-23 三角形首跑不可见的真正根因（排查四步记录见进度文档"阶段⑥ 第二步"）。

### 2. `mapped.put(data)` 会消耗源 buffer 的 position

- **症状**：同一个 `UploadData`/`ByteBuffer` 第二次使用时长度为 0，写入静默变空操作。
- **修法**：`update()` 入口先取 `int bytes = data.remaining()` 备用，别在写入后再读 `remaining()`。

---

## 二、LWJGL 绑定

### 3. `VkWin32SurfaceCreateInfoKHR.validate()` 对 hinstance/hwnd 均做非空检查

- **症状**：NPE @ `Checks.check`（创建 surface 时）。
- **根因**：LWJGL 3.4 生成代码要求 `hinstance`/`hwnd` 均非 0；Vulkan 规范里 hinstance 本可选。
- **修法**：`hinstance(WinBase.GetModuleHandle(null, (CharSequence) null))`
  （lwjgl core 的 `org.lwjgl.system.windows.WinBase`；两个重载使 `null, null` 有歧义，必须转型）。
- **出处**：2026-09-22 清屏排障第二障。

### 4. LWJGL core 的 `User32` 是部分绑定

- `IsIconic` / `IsWindowVisible` 签名：`(long hwnd) → boolean`；
- **没有** `GetClientRect` / `GetWindowThreadProcessId` / `IsWindow`，需要时得自己写 JNA/FFM 绑定；
- Win32 常量：`GWL_STYLE = -16`、`WS_VISIBLE = 0x10000000`。

### 5. VkResult 错误码：-6 与 -7 别看混

- `-6` = `VK_ERROR_LAYER_NOT_PRESENT`（**层**缺失，如未装 Vulkan SDK 校验层）；
- `-7` = `VK_ERROR_EXTENSION_NOT_PRESENT`（**扩展**缺失）。

### 6. `vkCmd*` 系列第一个参数是 `VkCommandBuffer` 对象，不是 `long`

- 需 `new VkCommandBuffer(address, device)` 构造（`vkBeginCommandBuffer`/`vkEndCommandBuffer`/所有 `vkCmd*`）。

### 7. `VkSubmitInfo.pCommandBuffers` 是 `PointerBuffer` 不是 `LongBuffer`

- 用 `stack.mallocPointer(1)` + `.put(0, address)`；
- `signalSemaphoreCount(int)` 等 count setter **不存在**，由 `pXxx.remaining()` 自动推断——
  LWJGL 的 `pXxx(Buffer)` setter 一律自动带 count（设备队列创建依赖此行为，可佐证），无需手动设。

### 8. `vkCreateGraphicsPipelines` / `vkCreateComputePipelines` 需要 `Buffer`

- 单个对象也要 `VkGraphicsPipelineCreateInfo.calloc(1, stack)` 创建单元素 Buffer。

### 9. 常量类归属

- `VK_API_VERSION_1_3` 在 `VK13` 类（`import static VK13.VK_API_VERSION_1_3`）；
- `VK_SAMPLER_ADDRESS_MODE_MIRROR_CLAMP_TO_EDGE` 在 `VK12` 类。

### 10. `Fence.wait()` 覆盖 `Object.wait()`

- RHI 的 `Fence.wait()` 与 `Object.wait()` 冲突，本项目决策改名 `await()`。

### 11. `vkAllocateDescriptorSets` 输出参数是 `LongBuffer`/`long[]`，不是 `PointerBuffer`

- **症状**：`vkAllocateDescriptorSets(device, allocInfo, pointerBuffer)` 编译错误：
  找不到合适的方法（`PointerBuffer` 无法转换为 `long[]`/`LongBuffer`）。
- **根因**：VkDescriptorSet 是**非调度句柄**，LWJGL 输出参数用 `LongBuffer`/`long[]`；
  只有**调度句柄**（VkCommandBuffer / VkQueue / VkDevice 等）才用 `PointerBuffer`。
- **修法**：`LongBuffer setBuf = stack.mallocLong(1); vkAllocateDescriptorSets(device, allocInfo, setBuf);`
- **出处**：2026-09-24 描述符池落地首编译报错（签名以编译器错误提示为准）。

---

## 三、Vulkan 规范

### 12. `calloc` 结构体漏设字段：sType / descriptorCount 零初始化 ★静默失败

- **症状 A（sType）**：顶点输入声明（binding/stride/attribute）不生效，**无任何报错**（无校验层时），
  顶点 fetch 到垃圾数据，图形静默不可见。
- **根因 A**：`calloc` 零初始化后 sType = 0，不是合法的
  `VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO`，驱动解析行为未定义。
- **症状 B（descriptorCount，2026-09-24 纹理黑屏根因）**：`VkWriteDescriptorSet` 只设了
  dstSet/dstBinding/descriptorType/pImageInfo，漏 `descriptorCount` → calloc 后为 0 →
  `vkUpdateDescriptorSets` 按 **0 条**写入 = **静默不写**，描述符集保持空，
  shader 采样返回黑色，无任何报错。
- **修法**：`calloc` 结构体凡是有 count 的字段（descriptorCount / stageCount 等）都要显式设置；
  只有 `pXxx(Buffer)` 数组指针 setter 会自动带 count（见第 7 条）。sType 则靠
  同方法内其他结构体都设了、唯独漏一个的对比排查。
- **出处**：A = 2026-09-23 三角形排查中发现的规范违反（非根因，但保留修复）；
  B = 2026-09-24 纹理测试黑屏根因。

### 13. dynamic rendering 必须挂 `VkPipelineRenderingCreateInfo`（2026-09-24 已修）

- `renderPass(VK_NULL_HANDLE)` 走 dynamic rendering 时，必须经 pNext 挂
  `VkPipelineRenderingCreateInfo` 声明 `colorAttachmentCount` / `pColorAttachmentFormats` /
  `depthAttachmentFormat`，否则管线创建信息不完整（修复前靠驱动宽容工作，属规范违反）。
- **修法**：从 `GraphicsPipelineDesc.colorAttachmentFormats/depthAttachmentFormat` 构建该结构体，
  `pipelineInfo.pNext(renderingInfo)`（LWJGL 类型化重载会保留既有 pNext 链）；
  深度模板混合格式（D24S8/D32S8/S8）须把同一格式同时填进 `stencilAttachmentFormat`。
- **出处**：2026-09-23 三角形阶段发现、2026-09-24 修复（VulkanGraphicsPipeline）。

### 14. Y 翻转与绕序（实测结论，2026-09-23）

- Vulkan NDC **Y 向下**、深度 **[0, 1]**（完整约定见 `RHI_Design_Core.md` 161-168 节）；
- **不翻转**时，CCW 资产（Y 向上书写）在 framebuffer（Y 向下）中即 **CW** 绕序
  （frontFace=CW 可见、CCW 被剔）；
- **翻转后**（负高度视口或投影矩阵翻转，二者镜像等价）变为 **CCW** 绕序，
  **须配 `frontFace = CCW`**；
- 引擎最终约定：**投影矩阵翻转 + frontFace=CCW**（用户拍板：翻转放投影矩阵，视口透传）。

### 15. 视口 y 与高度符号必须配对

- `RHIViewport(0, h, w, h)`（y=h 且正高度）把 NDC 映射到 y ∈ [h, 2h]，
  几何整体被推出屏幕裁剪掉，与绕序/剔除无关；
- 不翻转的正确写法是 `(0, 0, w, h)`（此时三角形顶点朝下）；
- Y 翻转写法是 `(0, h, w, -h)`（负高度，此时顶点朝上）。

---

### 16. loadOp 清屏无视 scissor：区域清屏必须 `vkCmdClearAttachments` ★设计级

- **症状**：多视口/分屏场景给每个 pass 设不同 `setScissor` + `CLEAR` loadOp，
  预期各区域不同清屏色，实际只有最后声明的颜色全屏生效（前一个区域被后一个清掉）；
- **根因**：Vulkan 规定 render pass loadOp 的 CLEAR **忽略 scissor，始终清整个附件**。
  scissor 只影响光栅化阶段的绘制，不影响附件加载/清屏；
- **修法**：分区域清屏用 `vkCmdClearAttachments`（rect 在命令里显式给，同样不受管线
  scissor 影响），且必须在渲染通道实例内调用。dynamic rendering
  （`vkCmdBeginRendering`）开启的也是渲染通道实例，该命令合法；
  底层为 LOAD loadOp 保住矩形外内容 + 通道开始后按附件索引批量清；
- **注意**：rect 用 framebuffer 坐标（左上原点）且须在 renderArea 内；
  `VkClearAttachment.colorAttachment` 是 pColorAttachments 的索引，不是 attachment 序号；
  整附件清屏仍优先 CLEAR loadOp（零额外命令）；
- **出处**：Vulkan 规范 VkRenderingAttachmentInfo/loadOp 语义；javelin-engine4
  `VkRenderBackend.clearViewAttachments` 同款做法（多 View 各自区域清屏，已生产验证）；
  engine5 阶段⑥ RHI 已封装：`PassDef.addColorOutput(4 参重载, clearRegion)` +
  `CommandBuffer.clearColor`，验收测试 ViewportQuadTest。

### 17. 着色器模块生命周期：销毁必须晚于「管线创建完成」★启动闪退

- **症状**：渲染统计打点改造后引擎启动闪退——`EXCEPTION_ACCESS_VIOLATION (0xc0000005)`
  原生层崩溃，无 Java 侧异常；日志停在 `InputSubsystem initialized` 之后
  （即 DebugDrawTextSubsystem.init 建首个管线处）。Driver 无校验层拦截，直接崩
  在 `vkCreateGraphicsPipelines` 内部解引用已销毁的模块句柄。
- **根因**：管线内部临时 `VulkanShaderModule` 被"new 完立即 dispose"——dispose 落在
  `vkCreateGraphicsPipelines` **消费句柄之前**，模块先行 `vkDestroyShaderModule`。
  规范语义是「**管线创建完成后**模块才可销毁」（vkCreate*Pipelines 返回即消费完
  SPIR-V）——「创建时消费」≠「参数填完就能销」。
- **修法**：模块引用在 try(MemoryStack) 块外用局部变量留存，
  **`vkCreateGraphicsPipelines` 成功返回之后**再 `dispose()`（Graphics/Compute 两处同修）。
- **教训**：生命周期结论的措辞必须精确到调用时序——「创建完成后可销」与
  「传入创建参数后即可销」在原生层是生与死的差别；此类改动必须对照调用链核对。
- **出处**：2026-09-27 渲染统计打点首跑闪退（SceneRenderDemo，用户回报；
  `Engine_RenderStats_Design.md` §2.3 修正记录）。

---

## 四、GLFW / 窗口

### 18. `glfwCreateWindow` 返回的是 GLFW 内部结构体指针，不是 HWND ★

- **症状**：手写 `vkCreateWin32SurfaceKHR` 后，`vkGetPhysicalDeviceSurfaceCapabilitiesKHR`
  报 `VK_ERROR_SURFACE_LOST_KHR`（-1000000000）；但 surface 创建、formats/present 查询
  对野指针 HWND 全部"成功"（该驱动不校验），极具误导性。
- **根因**：`RenderSurface.nativeHandle()` 语义错位——设计写"GLFW window 指针"，
  RHI 却当 HWND 用。（旧引擎走 `glfwCreateWindowSurface`，GLFW 内部自己换 HWND，所以从没踩过。）
- **修法**：`GLFWRenderSurface.nativeHandle()` 在 WINDOWS 下经
  `GLFWNativeWin32.glfwGetWin32Window(glfwHandle)` 翻译为真 HWND（core 侧做，RHI 不依赖 GLFW）。
- **排障误导留念**：曾误判为"窗口 show 后闪现即被销毁"——GWL_STYLE=0、IsWindowVisible=false
  等 win32 探测拿 GLFW 结构体指针自然全 false；实际是句柄根本不是 HWND。
  `glfwGetWindowAttrib(handle, GLFW_VISIBLE = 0x20004)` 可核对 GLFW 侧可见性。
- **出处**：2026-09-22 清屏排障第三障。

### 19. 校验层缺失降级

- debug 模式请求 `VK_LAYER_KHRONOS_validation` 而本机未装 Vulkan SDK 时，
  `VulkanInstance` 先 `vkEnumerateInstanceLayerProperties` 存在性检查，缺失则 warn 降级继续
  （不再硬失败）；装了 SDK 的机器自动启用。

---

## 五、RHI 命令序约束

### 20. `bindDescriptorSet` 之前必须先 `bindPipeline`（RHI 布局句柄缓存约束）★

- **症状**：运行期 `IllegalStateException: No pipeline bound before bindDescriptorSet`
  （`VulkanCommandBuffer.bindDescriptorSet`）——Pass 回调里第一行就绑描述符集（如 set0 帧级 UBO）时触发；
- **根因**：javelin-rhi 的管线布局句柄在 `bindPipeline` 时缓存（`VulkanCommandBuffer`），
  `bindDescriptorSet` 靠它填 `vkCmdBindDescriptorSets` 的 layout 参数；没绑过 PSO 就没有布局可用。
  注意这是 **RHI 实现层的约束**，不是 Vulkan 规范本身（Vulkan 只要求 layout 兼容）；
- **修法**：Pass 回调入口先 `bindPipeline` 再绑描述符集。Pass 声明期不定 PSO、
  PSO 按物体顶点布局在回调内切换（RHI 12.5-1 模式）时：空绘制列表直接 return
  （Pass 仍声明，loadOp 清屏不受影响）；非空用首个物体 PSO 建立布局——
  同一 Pass 内各 PSO 的 set 布局一致时，后续切 PSO 不影响已绑描述符；
- **出处**：2026-09-25 MultiCameraDemo 首跑，已修（DefaultHybridRenderPipeline 两 Pass 回调）。

---

## 五·五、呈现与帧节律

### 21. FIFO 窗口模式顿挫——DWM 合成节拍「踩线/错过」双稳 ★终局

- **症状**：vsync 开（FIFO）下移动/环视/自动旋转顿挫，观感「轻微回退/卡顿」；
  **刷新率越低越严重**（180Hz 轻微、144Hz 更差、60Hz 最重——连自旋都明显卡）；
  编辑器与纯引擎 demo（InputCameraDemo）皆复现。帧率维度数据全干净：
  dt avg≈1/刷新率、无超期帧、无 GC/逻辑/录制尖刺（帧节奏日志佐证）。
- **根因**（推断，与全部观察自洽；2026-09-27 初判「dt 抖动→步伐不匀」已被
  2026-10-06 实验否决）：FIFO 呈现走 DWM 窗口合成路径，present 落地时刻贴
  合成节拍呈「踩线/错过」双稳——错过一次该帧再等一个完整刷新周期（显示
  2×周期时长）；**错过代价 = 刷新周期长度**，故刷新率越低越严重（60Hz 一次
  错过 = 16.7ms，观感等效掉半帧率）。vsync 关（IMMEDIATE）与 MAILBOX 顺滑
  同源：显示端每节拍取最新完整帧，无「排下一班」语义。
- **排除链**（2026-10-06 四轮单变量）：帧内数据链静态审查（UBO1 帧槽双缓冲/
  Transform 惰性重算/图缓存每帧重绑回调）无时间倒挂；交换链图像数 min+1→+2
  无效（驱动按刷新节奏释放图像，图像数不改变释放节奏）；dt EMA 平滑无效
  （且右键拖拽同样卡——dt 假设双重否决）；MAILBOX 立愈（180/60Hz 双验证）。
- **修法**：vsync 映射改 MAILBOX（`JavelinEngine.createSwapChainDesc`；表面
  不支持时 `VulkanSwapChain` 自动回退 FIFO，`presentMode()` 返回实际生效值
  可观测）。正式形态拍板中：MAILBOX + 引擎限帧器，**限帧目标必须高于刷新率
  留余量（如 ×1.1）**——限在刷新率会重新制造「vblank 无新帧→旧帧重复显示」
  把 FIFO 的病请回来；限速需粗睡+末段精自旋（Windows sleep 精度毫秒级不够）。
  FIFO 保留显式档位（低刷屏/独占全屏场景）。
- **观测工具**：排查期临时仪表（帧节奏聚合/丢帧单帧/FrameLoop 帧阶段计时）已按
  用户指令摘除（2026-10-07）；常驻保留 `FrameLoop` 启动行
  `swapchain: images=N, present=X`（presentMode 为实际生效值——vsync→MAILBOX
  回退 FIFO 只有此处可见）与 demo 每秒 `[perf]`。读法——avg ≈ 1/刷新率 =
  FIFO 宽帧；worst « 2×avg = 节律问题而非掉帧。
- **限帧器使用边界（2026-10-07 实测）**：`maxFps` 限在刷新率之下（180Hz 屏限 60）
  → 每帧显示节拍数（3:1）被 ±1ms 级产出抖动扰成 2/3/4 拍——轻微不匀（单次上限
  1 节拍 ≈ 5.6ms，远轻于 FIFO@60 的 16.7ms）。正确用法：maxFps = 刷新率 × ~1.1
  （每节拍有新帧、显示均匀）或 0（不限）；要真 60fps 观感动显示器刷新率、别动 maxFps。
- **出处**：2026-09-27 InputCameraDemo 首查（vsync off 顺滑 A/B 实锤呈现层，
  初判 dt 抖动）；2026-10-06 终局——编辑器/demo 双复现、四轮单变量实验、
  刷新率梯度（144/60Hz 加重）、60Hz 最恶劣工况 MAILBOX 顺滑，用户逐轮实测
  确认。
- **跨机器复发实录（2026-10-17）**：另一台机器编辑器网格线 + DebugText 持续闪烁
  （相机移动时明显），移动工具/Plane 等大实心物体不可见；4060 机器无此现象。
  启动行 `swapchain: images=4, present=FIFO` 实锤——该机驱动窗口模式不暴露
  MAILBOX，vsync 请求静默回退 FIFO，本坑复发。细内容选择性可见是排障指纹：
  1px 细线/16px 点阵字对帧节律最敏感，实心大块同病但肉眼检不出——「大块不闪
  ≠ 节律没问题」，细内容即观测哨。`setVsync(false)` → IMMEDIATE 立愈（实测）。
  **拍板（2026-10-17）**：编辑器恒 vsync=false（IMMEDIATE）+ `maxFps` 引擎限帧
  兜底（`ProjectLoadingFrame` 落点）；FIFO 仅留显式档位，不再作 vsync 开的回退终点。

### 22. frontFace 绕序推理漏算第二次镜像：投影 Y 翻转 + Vulkan 窗口 y 向下相互抵消 ★推理链级

- **症状**：编辑器 plane（XZ 地面）始终只从下方可见；反转顶点索引后现象不变
  （产物 hexdump 实证确为新索引）。两次观察互相矛盾——任何依赖绕序的剔除
  不可能对两种绕序给出同一可见侧，矛盾本身即推理链有漏。
- **根因**：推理链只数了一次镜像——「投影 m11 取负（GL NDC → Vulkan NDC）后
  CCW 资产呈 CW，故 frontFace 应取 CW」。漏算：Vulkan 窗口映射
  y_w=(y_ndc+1)/2·H 且 y 轴**向下**，相对 GL 的 y-up 放置又是一次垂直镜像——
  **两次镜像抵消，整条管线与 OpenGL 等效**：frontFace=CCW + Cull Back ⇒
  可见面 = 几何法向侧（RenderingSystem 实传 CCW 一直正确；FrontFace.java
  误注「引擎约定 CW」即此漏算，2026-10-04 已更正）。
- **修法/验证**：资产按 CCW 授权（法向侧可见；MultiCameraDemo quad 同口径
  自证——0,1,2 绕序几何法向 +Z、从 +Z 可见）。附带坑：源反转后产物 stale
  不重导（import 只补缺失产物、不检测源变更）会让人误判「索引翻转无效」——
  改 .smesh 源后必须删 Library 产物强制重导。
- **出处**：2026-10-04 编辑器 plane 朝向全天排查（CreatePlaneMenuCommand 落地
  日起）；两次矛盾观察点破推理链，VulkanCommandBuffer 正高度视口 + 投影翻转
  双证据定案。

### 23. `MemoryStack` 上的 struct 被实例字段长期持有：栈帧弹出后读全是覆写垃圾 ★生命周期级

- **症状**：设备能力/属性**后期**读取结果离谱——如 `supportedColorSampleCounts()`
  恒返回 `[COUNT_1]`（MSAA 档位被误判降级 OFF），桌面 GPU 明显不可能；而 GPUInfo
  （构造时早读）显示完全正常，极具迷惑性。
- **根因**：`VulkanPhysicalDevice.evaluate` 里 `VkPhysicalDeviceProperties.malloc(stack)` /
  `VkPhysicalDeviceFeatures.malloc(stack)` **栈上分配**，引用却被 `VulkanPhysicalDevice`
  实例字段带出方法。`select` 栈帧弹出后，该内存区被后续 `stackPush`（设备创建/交换链
  创建）复用覆写：构造期早读（GPUInfo 快照）侥幸踩在覆写前；初始化后期读
  （limits、`features.samplerAnisotropy()`——后者一直是静默垃圾数据）读到的全是覆写后的
  内容（本次实测为全零）。
- **修法**：跨栈帧长期持有的 struct 一律**无栈参堆分配**（`calloc()`/`malloc()`，
  生命周期随 Java 引用走 GC）；`MemoryStack` 只给「帧内即用即弃」的数据。排查指纹：
  同一来源某处读数恒为零/恒默认、另一处早读却正确 = 栈帧生命周期嫌疑。
- **出处**：2026-10-06 MSAA 抗锯齿首验收——日志 `antialiasing 降档: 设备
  color=[COUNT_1] depth=[COUNT_1]` 实锤（同日修复：props/feats 改无栈参 `calloc()`
  堆分配；全库排查确认其余 `Vk*` 实例字段均为 handle 包装器无自有内存）。

### 24. Cleaner 兜底销毁漏 free 配套显存：GC 回收的资源逐块泄漏设备内存 ★生命周期级

- **症状**：连续拖动窗口 resize 后设备内存耗尽（OOM）——对象销毁链路看不出异常
  （句柄都在正常 `vkDestroy`），显存却只涨不跌；凡走 GC 兜底的纹理/缓冲同样中招。
- **根因**：`VkImage` / `VkBuffer` 是「对象句柄 + 独占 `VkDeviceMemory`」**两个**句柄；
  `CleanerRegistry` 注册时只传了对象句柄，兜底 `executeDestroy` 只
  `vkDestroyImage/Buffer`，`vkFreeMemory` 无人调用——每次 GC 兜底泄漏一整块显存。
  2026-10-09 实踩：resize 换绑旧深度纹理断引用交 Cleaner，每 resize 泄漏一块
  depth 显存直至 OOM。
- **修法**：A 项（2026-10-09 已验收）——resize 换绑改当场显式 `dispose()`
  （dispose 本就 free + destroy 成对）；B 项（2026-10-23）——`DestroyTask` 增设
  `memoryHandle`，TEXTURE/BUFFER 注册走带 memory 重载，兜底销毁时 free memory 与
  destroy 对象一并执行。销毁序同日统一翻成规范序（**先 destroy 后 free**——内存
  不得在仍被资源绑定时释放；原 dispose「先 free 后 destroy」靠驱动容忍，属规范
  违反，与 #13/#17「驱动宽容 ≠ 规范正确」同型），四处（双 dispose + 兜底双分支）
  一并修正。
- **出处**：2026-10-09 OOM 排障（A 项用户实测验收）；B 项 2026-10-23 用户实测验收
  （`RHI_Design_Resources.md` §17.2/§17.6 同步）。

### 25. `Device.frameArena()` 每调一次新造 1MB 显存：帧内误调即逐帧泄漏 ★生命周期级

- **症状**：暂未实踩（当前全库唯一调用点在 FrameState 构造期，一次性合法）；隐患形态 =
  将来任何代码在帧路径上调 `device.frameArena()` 想取"帧池"，每帧静默分配 1MB
  HOST_VISIBLE 显存且无人释放——对象链路看不出异常、显存只涨不跌，与 #24 同征象。
- **根因**：`VulkanDevice.frameArena()`（`VulkanDevice.java:267-269`）实现为
  `return new VulkanFrameArena(this)`——工厂方法无缓存/单例语义，而 `Device.frameArena()`
  接口语义暗示"取既有帧池"，调用方自然以为随时可调。配套两处过时注释误导后来者：
  `VulkanFrameArena` 类注释"当前为单帧版本"（实际 per-FrameState 一块，多帧轮换语义
  已成立，见进度档 2026-10-23 存档）；`VulkanBuffer.writeAligned:82`"实际应该用
  FrameArena"（该路径是持久缓冲直写，与帧 arena 无关）。
- **修法**：`frameArena()` 改懒建单例缓存（后续调用返回同一实例）+ 两处注释修正——
  **待做**；当前因 arena 整体空转而无实害（现状全貌见
  `RHI_Implementation_Progress.md`「FrameArena 现状存档（2026-10-23）」）。
- **出处**：2026-10-23 帧对象池评估的代码审查发现（未实踩，防御性记档）。

### 26. Cleaner 全局「已销毁句柄」登记 + 显式 dispose 立即销毁：句柄复用抑制兜底 + 在飞资源被提前销毁 ★生命周期级

- **症状/隐患**：① 原 `DISPOSED_HANDLES` 全局集合登记显式销毁的句柄、Cleaner 触发时跳过——
  **句柄被驱动复用**后新资源的 Cleaner 撞上陈旧登记项被抑制（泄漏；代码自身注释也承认
  「最坏影响是抑制复用者的兜底」）；集合只在 destroy 后 remove、异常路径残留只增不减。
  ② 各资源 `dispose()` 是**立即** `vkDestroy*`——GPU 异步，本帧提交的命令可能 N+1/N+2 帧
  才执行完，立即销毁在飞资源是经典崩溃/花屏面（两帧延迟队列只服务 Cleaner 路径，手动
  dispose 绕过队列）。
- **根因**：显式 dispose 与 Cleaner 兜底是两条独立路径，靠「句柄登记」去重（脆、且会因
  句柄复用误判）；手动 dispose 绕过两帧延迟队列直接销毁。
- **修法（2026-10-30）**：`CleanerRegistry` 重构为 **Registration 合一**——注册返回
  `Registration`（持 `Cleanable` + `DestroyTask`），资源实例持有它；`dispose()` =
  置 `task.manual` + `cleanable.clean()`（**执行入队动作的同时注销 Cleaner，同一句柄
  只可能销毁一次**，删除 `DISPOSED_HANDLES`/`markDisposed`）；两帧延迟队列**同时服务
  手动与兜底**（手动 dispose 也入队延迟销毁，不再立即 vkDestroy）；新增 `flush()`
  （设备销毁前冲刷剩余条目，`VulkanDevice.dispose` 在 `vkDestroyDevice` 前调用——原排队
  条目随设备销毁被隐式回收、显式销毁落空）；补 `VulkanComputePipeline` 内部 layout 注册
  （此前未注册、只能显式销毁）；每项释放加 info 日志（来源 手动/Cleaner + type/handle/
  memory/frame），跳过释放降 debug。
- **出处**：2026-10-30 Cleaner 生命周期重构（无实踩，防御性根治——#24 修后遗留的两条次生
  隐患；`RHI_Implementation_Progress.md` 同步）。

### 27. PSO 动态状态空集 + 执行器恒调 setViewport/setScissor：非动态下调用即驱动崩溃 ★实踩

- **症状**：`ComputeSsboTest`（三期批次①）首跑 swapchain 创建后、onInit 完成提示日志
  未打出即 `EXCEPTION_ACCESS_VIOLATION`（nvoglv64.dll，无 validation layer 环境）；
- **根因**：自建 PSO 的 dynamicStates 传了空集 `Set.of()`，而 RenderGraph 执行器对每 Pass
  恒调 `cmd.setViewport/setScissor`——管线不声明 `VK_DYNAMIC_STATE_VIEWPORT/SCISSOR` 时
  调用 vkCmdSetViewport 属 VUID 违规（viewport 状态非 dynamic 不允许命令设置），
  validation 在场报错、缺席直接驱动 UB（本机表现为原生崩溃）；
- **修法**：自建 PSO 一律 `Set.of(DynamicState.VIEWPORT, DynamicState.SCISSOR)`
  （既有 pass 全如此——DebugLinePass/PickPass 均带，测试侧照抄即安）；
- **出处**：2026-10-31 ComputeSsboTest 首跑实踩，随修（复跑崩溃消失，链路走通）。

### 28. GPU↔CPU 数值比对用超越函数图案：大自变量区间归约实现差炸容差 ★测试方法论

- **症状**：同测试读回比对 4931/65536 元素超 1e-4 容差（7.5%，零散分布）——但崩溃已修、
  画面正常，链路/屏障实际全对；
- **根因**：图案含 `sin(f*6.28318)`，f 最大 1024 → 自变量 ~6433 弧度。**GPU sin 的大自变量
  区间归约**（快速实现）与 Java `Math.sin`（Payne-Hanek 精确归约）实现不同，大自变量区段
  误差超 1e-4；零散分布（部分大自变量恰好归约准）是精度差的指纹——若是屏障/数据链断，
  错误形态是压倒性的（未写元素=显存初值/0，量级 O(1)）；
- **修法**：**GPU 读回数值比对一律用纯整数位运算/小整数除法图案**（两侧同为 IEEE 基本
  运算，差异 ≤ 数 ULP ≈ 1e-7；容差 1e-4 内超标只能是真链路问题）；失败输出带 maxDiff
  辅助分诊（1e-4~1e-3 量级=精度方向，O(1)=链路断）；
- **出处**：2026-10-31 ComputeSsboTest 二跑实踩，换位运算图案随修。

### 29. GLSL 注入段与 Java 打包的字段契约错位 + 桥层子类漏分支：三连环（Lit 光照首验实踩）★契约级

- **症状**：批次③首验三连炸——①Lit 编译失败 `_Color undeclared`；②修后重启 NPE
  （`Material.findValue` null @ pack）；③再修后方向光/点光正常、**聚光全无光**；
- **根因（三个独立坑叠加，一处现象藏多因）**：
  - ① **GLSL 方言**：Color 属性注入形态是 `MaterialBlock` 块成员（`material._Color`），
    按 Unity 习惯裸写 `_Color` 即 undeclared（Unity 的 cbuffer 宏展开后才是裸名）；
  - ② **坏 stub 落盘陷阱**：①编译失败期 ShaderImporter 落 stub 产物（空属性），
    期间创建的 .mat 绑 stub 落盘空 values；修好后 reimport 同 guid 换代真 Lit，
    重启 `read()` 只回写引用（红线 10 禁派生）→ 首帧 pack 按现行 shader 取值 NPE。
    热重载 Walker 有补默认值后处理，但**盘上加载路径无回填**——真实缺口；
  - ③ **子类化漏分支**：灯族子类化把 `range` 摆进 Point/Spot 两个类，桥层
    `rangeOf` 只 `instanceof PointLight` 一支 → 聚光 range 恒 0：CPU 侧 ClusterBuilder
    `r<=0` 零覆盖 + GPU 侧 `d>=range` 恒真跳过，双杀全灭（点光命中分支正常——
    「某型灯独坏」即查桥层 instanceof 分派）；另同批 GLSL 注入段 spotParams 的
    cosInner/cosOuter 读反（x/y 对调）是第四处，因 ③ 全灭而晚一轮暴露；
- **修法**：①`material._Color` 块名限定（注入形态两方言差异——写 GLSL 前先看测试
  样例既有惯例）；②`Material.fillMissingDefaults()`（幂等补缺）在
  `createMaterialResources` 入口统一回填——盘上加载路径从此与热重载同兜；③桥层
  `rangeOf` 补 SpotLight 分支 + 注入段 cos 对调；
- **连带坑（非崩溃但同类）**：**注入器 Java 改动不会自动重导**——注入文本编译期烤进
  SPIR-V，重导判定按 .shader 源文件字节，改注入器后源未变 = Library 旧产物劫持
  （#六-6 同族）；需手动 reimport 或源文件字节扰动触发；
- **出处**：2026-11-01 批次③用户实机验收三连排障。

### 30. `VkBufferImageCopy` 的 `layerCount` 写死 1 + `bufferOffset` 写死 0：cubemap 逐层循环上传每层都写入第 0 面数据 ★API 语义级

- **症状**：批次⑤步骤一 CubemapTest 首验——读回比对 face 1~5 全部实得 face 0 的颜色
  （(255,0,0)/(255,127,127)= 红面渐变），face 0 本身通过；画面六向颜色也全是红面；
- **根因**：`copyBufferToTexture` 的 `VkBufferImageCopy` 硬编码 `layerCount(1)` +
  `bufferOffset(0)`。上传侧逐面循环虽然把每面数据放进了 staging 的 `face*faceBytes`
  偏移，但拷贝命令**永远从 staging 偏移 0 读、layerCount 恒 1** → 每层都写入 face 0 的
  字节（后面覆盖前面，最终所有层 = face 0）；读回方向 `copyImageToBuffer` 同病；
- **修法**：**不要逐层循环，用单命令 `layerCount=6` 整拷**——`VkBufferImageCopy` 紧密打包
  （`bufferRowLength=0`）时按 layer 顺序自动从 buffer 连续取址，六面连续打包的数据一条
  命令全进。`TextureRegion` 扩 `layerCount` 字段 + `cubeFaces(faceSize)` 工厂，两个 copy
  方法 `layerCount(region.layerCount())` 直通；
- **教训**：多层数组/cubemap 上传的 Vulkan 惯用法是 **layerCount 批量拷贝**而非逐层循环；
  逐层循环要生效需要 `bufferOffset` 逐次递增——API 没暴露该参数时应第一时间想到
  「layerCount 才是正路」，而不是给 API 加偏移参数硬凑循环；
- **出处**：2026-11-02 批次⑤步骤一用户实机首验排障（CubemapTest 读回比对失败）。

### 31. 覆盖制 Pass 的 PSO 深度三件套只对了比对模式：depthTestEnable 布尔填反 + depthAttachmentFormat 漏声明，深度态整个失效 ★实踩

- **症状**：批次⑤步骤二 SkyboxDemo 首验+复验两连炸——**天空盒盖住不透明物体**
  （板子被背景颜色整个覆盖，深度测试形同虚设）；修布尔位后复跑仍同症状；
- **根因（两个独立笔误，同一症状）**：
  - ① `GraphicsPipelineDesc` 参数序 `(depthTestEnable, depthWriteEnable, depthCompareOp,
    blendEnable, …)`——构造时填成 `false, true, LESS_OR_EQUAL`：**深度测试关、深度写入开**
    （本意 `true, false`），顺手替换修它时还把 `blendEnable` 位挤丢出编译错（IDEA lint 抓回）；
  - ② PSO 的 `depthAttachmentFormat` 传 **null**——渲染通道明明带深度附件（addDepthOutput），
    但 `VkPipelineRenderingCreateInfo.depthAttachmentFormat = UNDEFINED` 时驱动忽略深度态，
    LEqual 白配。PickPass 先例是显式传 `Format.D32_SFLOAT`；
- **修法**：①`true, false, CompareOp.LESS_OR_EQUAL, false(blend)`；②`Format.D32_SFLOAT`；
- **教训**：手写长参构造器是高危区——**深度相关改动的自查清单 = ①深度三参布尔序
  ②depthAttachmentFormat 是否声明 ③渲染通道附件与 PSO 声明一致**，三件一起核；
  另「症状同、修了还犯」时先想**还有第二个独立根因**，别在已修处反复横跳；
- **出处**：2026-11-02 批次⑤步骤二用户实机两轮排障（天空盒盖不透明物体）。

### 32. Cubemap 导入：球面换算吃了未归一化的面坐标——极盖面整面塌成极行、实机症状是「上下盖一圈分界」★语义级

- **症状**：.hdr 天空盒在立方体**上下盖的 4+4 条棱与 8 个角**处有明显分界，**四条竖直棱正常**；
- **根因**：`EquirectConverter.faceCoordToDir` 返回 GL 面选择表反推的**未归一化**向量
  （+X 面 = `(1, -t, -s)`），`convert` 直接 `asin(dir.y)` 算纬度——`atan2` 尺度不变所以
  经度无事，`asin` 尺度敏感所以纬度全错：面心 `|dir| = 1` 恰好正确，越靠面边/角偏得越多
  （+X 面顶边中列该是 45° 仰角、实得 86.4°，一个 texel 偏出约 470 源图行）；±Y 面 `dir.y`
  恒 ±1 → 整个盖面塌成源图顶/底行的径向涂抹（该面本该覆盖 ±45° 那一圈）；
- **为什么单测没抓**：用例 `faceSize = 1` 且只断言六个面心——采样点 `(s,t) = (0,0)`，
  此时 `|dir|` 天然等于 1，归一化/尺度类错误全部隐形（覆盖盲区，不是用例写错）；
- **修法**：`faceCoordToDir` 出口归一化（`1/√(x²+y²+z²)` 三分量缩放）；单测补非中心点
  （`faceSize = 4` 的具体 texel 断言 + 面边界/角的方向断言，并注明「修前是另一个值」）；
  面心期望值不受影响（那里本来就是单位向量）；
- **教训**：凡按面/格坐标做**球面换算**的采样器，回归用例必须覆盖**面边界与角**——只测中心
  点会漏掉一切归一化/尺度类错误；`faceSize = 1` 这类用例要警惕「退化采样点恰好落在正确解上」；
- **出处**：2026-11-07 用户实机排障（HDR 天空盒「角和边有明显分界」）——「竖直棱正常」
  这一点直接把嫌疑锁在面内纵向映射，而不是接缝/采样器。

### 33. 二进制序列化逐字节读写裸流：6.29MB cubemap 加载 5.4s、导出同速（≈1.15MB/s）★性能级

- **症状**：打开带天空盒的场景，主线程报 `加载 GUID:17cf9a1c… 资源耗时:5448ms`；同一 `.hdr`
  导入总耗时 8781ms 里约 5.4s 花在写产物。小资产（几 KB）只 1~5ms 看不出异常——
  **耗时与文件字节数成正比、恒定落在 ≈1.15MB/s**；
- **根因**：`BinaryImporter`/`BinaryExporter` 直连裸 `FileInputStream`/`FileOutputStream`——
  `DataInputStream`/`DataOutputStream` **没有任何内部缓冲**，而 `readDirectArrayValues` /
  `writeDirectValues` 的 `byte[]` 分支是**逐字节** `readByte()`/`write(v)` 循环：
  6,291,456 字节 = 629 万次单字节系统调用（实测 0.87µs/次）；
- **旁证**：同一条链上的 `Lit.shader`（17,169 字节 = 两条 SPIR-V `byte[]`）实测 15ms =
  17169×0.87µs≈14.9ms——**速率由「每字节一次调用」决定**，与解码/像素处理无关；
- **修法**：① 两侧外层流加缓冲（`BufferedInputStream`/`BufferedOutputStream`；导出侧 `finally`
  必须关**包装流**而非底层文件流，否则缓冲数据被丢）；② `byte[]` 走批量——读侧新增
  `BinaryStreamInput.readBytes(byte[])`（内部 `readFully`）、写侧复用已有的
  `BinaryStreamOutput.write(byte[])`。**字节布局零变化，Library 旧产物免重导**；
- **效果**：天空盒加载 5448ms → **3ms**（2026-11-07 用户实测）；同族受益 = `Image.pixels`
  （PNG 像素）、`ShaderPass` 的 SPIR-V、`.scene` 内的字节数组；
- **教训**：**「耗时 ∝ 文件字节数 ÷ 1MB/s」是逐字节系统调用的指纹**——6MB 顺序读正常应是
  几十毫秒；出现 MB/s 级速率先查「每元素一次调用」的循环，再怀疑磁盘。同族待办 = `Mesh`
  的 `float[]` 仍逐元素（加缓冲后约 20ns/次，10 万顶点量级 ≈60ms，暂不动）；
- **出处**：2026-11-07 用户问「天空盒加载为什么这么耗时」（三期批次⑤步骤三实测日志）。

### 34. 场景字段迁成组件后，渲染消费端漏了组件激活过滤：禁用环境组件天空盒照旧 ★迁移级

- **症状**：环境设置批次用户实测——把环境组件的 enabled 勾掉（或停用其所在节点），天空盒
  照旧显示，禁用形同无效（其它组件都正常）；
- **根因**：`SceneRenderBridge.sync` 推天空盒那段是**新写的**（载体从「场景字段」迁到「组件」
  时随迁），只判了 `environment != null`，没判 `isActiveAndEnabled()`——而同文件里相机 /
  可渲染 / 灯光三个循环都有这道过滤（注释还写着「组件 isActiveAndEnabled 过滤（节点层级激活
  + 组件 enabled，Unity 口径）：禁用即注销」）。**新写的消费点没跟上同文件既有口径**；
- **修法**：`environment != null && environment.isActiveAndEnabled() ? skybox : null`——
  禁用即摘图（RenderingSystem 两帧退役旧图、SkyboxPass 因 skybox 为 null 不挂载、SKYBOX 视口
  回退纯色清屏）；重新启用身份从 null 翻回资产，重新懒上传。**注意查找口
  `Scene.getEnvironment()` 保持「存在」语义**（编辑器菜单判重用它，禁用中的环境仍算已存在），
  激活过滤只归渲染消费方；
- **教训**：**「字段 → 组件」的载体迁移，消费端要按「组件」重判一遍语义**——激活/禁用是组件
  多出来的一层判据，字段时代根本不存在，照抄旧消费逻辑必漏；排查时把**同文件同族消费点当
  checklist**（相机/可渲染/灯光怎么写、环境就该怎么写）比通读设计档更快；
- **出处**：2026-11-08 用户实测（环境设置组件批次随验；Engine_Skybox_Design §5 已标修）。

---

### 35. 描述符绑定的阶段可见性只声明单阶段：fs 读越权绑定为未定义行为，无校验层时读零 ★契约级

- **症状**：批次④-B HYBRID 档首验——切混合档后光照全失效、物体全黑（G-Buffer 几何
  轮廓在、背景 discard 正常，即几何链完好、光照链断）；FORWARD 档同场景正常；
- **根因**：set0 相机块（CameraBlock）的布局阶段可见性自材质管线期就只声明
  `ShaderStage.VERTEX`——材质 vs 读 cam 没问题，但 LightingPass 的新 PSO 沿用同一
  布局，而 lighting.frag 在**片元阶段**读 `cam.view` 重建视空间量。fs 访问
  VERTEX-only 绑定是 Vulkan 规范违约：无校验层时是未定义行为，实际表现为读零 →
  `viewNormal=0` → 方向光 `dot≤0` 全灭 → 只剩 ambient，而 ambient 三期拍板纯黑
  `{0,0,0,1}` → 全黑。**管线布局的阶段标志是「按管线声明」的静态契约——同一 set
  布局换消费方（vs 读 → fs 也读）时必须重审 stageFlags 是否覆盖新读点**；
- **修法**：`frameSetLayoutDesc()` 的 set0 binding0 stageFlags 改 `ALL_GRAPHICS`
  超集（只用 vs 的既有消费方——材质管线/拾取——超集合法，零影响）；构造器里
  重复的字面量布局同批收口为复用 `frameSetLayoutDesc()`；
- **教训**：**引擎常驻 set 布局被新 Pass 复用时，阶段可见性是必须重审的契约项**
  （与坑 #29 的「字段契约错位」同族——GLSL 里声明了 cam 不代表 fs 真有权限读）；
  排查此类「读零不报错」的 UB，静态审查难定位（链路全对），首帧诊断日志 +
  「同一数据 vs 能读 fs 读不到」的分界推演最快；校验层（坑 #19 缺失降级）开着
  会当场报 `vkCmdDraw` 阶段越权，建议排障期常开；
- **出处**：2026-11-10 用户实测（批次④-B HYBRID 档首验；RenderingSystem
  `frameSetLayoutDesc` 已修）。

### 36. 顶点输入 location 与引擎固定表错位：shader 用 location 2 读 UV 而引擎把 UV 放 3，缺属性读零 → 整块纯色 ★契约级

- **症状**：**两个渲染路径（FORWARD / HYBRID）同时**「贴图失效」——带贴图的物体渲染成
  一整块纯色（看不出贴图图案），几何与光照正常；
- **根因**：引擎顶点 location 按**固定表**分配（`MeshUpload.builtinLocation`：
  POSITION=0、NORMAL=1、**TANGENT=2**、**UV0=3**、COLOR=4；约定见 `Engine_Assets_Design.md`
  §2.5）；而内置 `Lit.shader` 两个 Pass 的 vs 都写 `layout(location = 2) in vec2 aUV`
  ——location 2 是 TANGENT，箱体/平面网格不含 TANGENT → 该属性无人喂，按 Vulkan 规范
  取默认值 0 → `vUV=(0,0)` → `texture(_MainTex, vUV)` 整面反复采**同一个纹素** → 纯色。
  两 Pass 共用同一错声明，故两档同时中招；
- **潜伏与暴露**：错位自批次③（Lit.shader 诞生）起就在，只是此前场景装载（文本源解析）
  给出 `_MainTex=占位`（1×1 白贴图）——**白贴图 × 任意 UV 恒白**，把错位完全遮住；
  红线 17 装载改造（2026-11-11，改走 Library 产物）让真贴图首次接上，错位立刻显形。
  即「新问题」实为潜伏 bug 被揭开，不是改造引入的回归；
- **修法**：`Lit.shader` 两处 `aUV` **输入** location 2 → 3（**输出端 `vUV` 的 location
  不受固定表约束，不动**）；只改核心资源，工程 `.javelin/assets` 副本由
  `BuiltinAssetReleaser` **内容字节比对**驱动重拷重导——**切勿手改副本**（内容一相等
  重导就不发生、Library 旧产物滞留）；
- **教训**：**shader 顶点输入 location 是跨 shader/引擎的契约，不在 shader 内自洽**——
  声明错位不报错、不崩，只静默退化（读零）；排查此类「链路全对但结果退化」，先核
  mesh 实际布局（首帧 PSO 日志打印 `VertexLayout{...}`）与 shader 声明的 location 对不对
  得上；且**占位/默认值（白贴图、单位向量）会掩盖底层错位**，验收样例应带**有图案**的真资源；
- **出处**：2026-11-11 用户报障（两路同时贴图失效）+ 静态定位；
  `javelin-core/.../builtin-asset-core/shader/Lit.shader` 已修（两处 2→3，测试夹具同步）；**2026-11-11 用户实测通过**（FORWARD / HYBRID 两路贴图均恢复）。

### 37. 布局跟踪表谎报 backbuffer 起始布局 + 上传后不回迁 SHADER_READ_ONLY：VVL 两条 09600 ★契约级

- **症状**：dbg-1 校验层 messenger 回调（`Engine_DebugTools_Plan` §2.2）刚接进 logback
  后的首跑，启动头几帧刷出 `VUID-vkCmdDraw-None-09600` 两条——交换链图「期望
  `PRESENT_SRC_KHR`、实际 `UNDEFINED`」与采样贴图「期望 `SHADER_READ_ONLY_OPTIMAL`、实际
  `TRANSFER_DST_OPTIMAL`」；画面本身正常（校验层不开口时纯 UB，不报不崩）；
- **根因（两条独立）**：
  (a) **跟踪表撒谎**：`LayoutTracker` 每帧新建、backbuffer 硬编码起手 `PRESENT_SRC`，而
  acquire 回来的交换链图真实布局是 `UNDEFINED`。于是图首屏障声明
  `oldLayout=PRESENT_SRC`、`srcStage=COLOR_ATTACHMENT_OUTPUT` 且 `srcAccess=COLOR_ATTACHMENT_WRITE`
  ——把一次「弃内容」转换谎报成「保留内容」的转换。**全工程只有屏障会把 `PRESENT_SRC`
  送给驱动**（描述符只写 `SHADER_READ_ONLY`/`GENERAL`/`UNDEFINED`、附件只写
  `COLOR_ATTACHMENT`）——故那句「期望 PRESENT_SRC」指的就是这道屏障；
  (b) **上传后不回迁**：`VulkanDevice.uploadTexture` 转 `UNDEFINED → TRANSFER_DST`、拷完即提交，
  没有转回 `SHADER_READ_ONLY`；而材质贴图又不进图依赖（`OpaqueForwardPass` 只
  `addTextureRead(rs.shadowMap())`，`_MainTex` 走材质描述符集绑定、无人声明读），连屏障都不会插
  ——采样侧描述符恒写 `SHADER_READ_ONLY_OPTIMAL`（`VulkanDescriptorSet`），于是「描述符声明的
  布局」与「图像真实布局 TRANSFER_DST」错位；
- **修法**：(a) `RenderGraphImpl.execute` 把 backbuffer 起手布局改 `UNDEFINED`（图尾
  `COLOR_ATTACHMENT → PRESENT_SRC` 照旧）——首道屏障变成 `TOP_OF_PIPE/0 → COLOR_ATTACHMENT_OUTPUT/WRITE`，
  即教科书式「acquire + 弃内容转换」形态；(b) `uploadTexture` 拷完补一道
  `TRANSFER_DST → SHADER_READ_ONLY` 屏障（上传 fence 已担保拷贝可见，只需布局转换）；
- **教训**：**布局跟踪表是「设备真实状态」的镜像，任何"为了保守/方便"的预设值都是撒谎**——
  校验层会把谎话原样引给你（「期望 X 实际 Y」里的 X 往往是**你声明过的**值，不是它要求的值，
  读的时候先问「这个 X 是我在哪声明的」）；另：**「没声明依赖」与「声明错布局」是两种坑**，
  前者连屏障都不生成（(b)），后者生成了屏障但内容不实（(a)）——排障时先确认目标资源在命令
  缓冲里到底有没有屏障；
- **出处**：2026-11-12 用户报障（dbg-1 接入后首跑日志）；修法已落码，同日重跑确认**两条 09600 全消**
  （同批残留的 acquire 信号量三连环与 46 对象泄漏**与本案无关**，前者=坑 #38，后者进待办总账 BUG-09）。

### 38. LWJGL `VkSubmitInfo.pWaitSemaphores` 不写 `waitSemaphoreCount`：等待列表被驱动整条忽略（无校验层时静默丢同步）★API 语义级

- **症状**：VVL 三连环、每帧各一条，且**改了布局相关的代码也不动**：
  `UNASSIGNED-non-acquired-swapchain-image-used`（`vkQueueSubmit`：本次提交对
  presentable image 做了布局转换，但 acquire 信号量没被等待）+
  `UNASSIGNED-VkPresentInfoKHR-pImageIndices-MissingAcquireWait`（present：该图是带着一个
  「至今未被等待过」的 acquire 信号量拿到的）+
  `VUID-vkAcquireNextImageKHR-semaphore-01286`（下一次 acquire：信号量仍处 signaled）。
  画面正常——IMMEDIATE 呈现下丢掉 acquire 等待不撕裂（presentation 引擎早已读完），
  二进制信号量重复 signal 是 no-op，故功能掩盖了同步缺失；
- **根因**：`VulkanQueue.submit` 只调了 `submitInfo.pWaitSemaphores(buf)` +
  `pWaitDstStageMask(buf)`，**从没设 `waitSemaphoreCount`**。而 LWJGL 3.4.2 的
  `VkSubmitInfo.npWaitSemaphores` **只写地址不写 count**：
  ```java
  public static void npWaitSemaphores(long struct, LongBuffer value) { memPutAddress(struct + PWAITSEMAPHORES, memAddressSafe(value)); }
  ```
  对比同结构体的 `npCommandBuffers` / `npSignalSemaphores`——**它们都自动带 count**
  （`ncommandBufferCount(struct, value == null ? 0 : value.remaining())`）。原因是
  `waitSemaphoreCount` 被 `pWaitSemaphores` 与 `pWaitDstStageMask` **两个数组共用**，
  生成器无法从单个 Buffer 推断，遂留给调用方。`calloc` 后该字段恒为 0
  → **驱动整条忽略 wait 列表**：acquire 信号量从未被消费（连环三个报错逐一对应），
  而命令缓冲/信号量 count 自动带，所以帧照常渲染 —— 症状与「代码看起来传了 wait」正相反；
- **修法**：`submitInfo.waitSemaphoreCount(waits.size())` 显式补上（同一 count 也覆盖
  `pWaitDstStageMask` 的长度）；
- **全仓审计结论**（同批逐 (结构体, 设置器) 对核对 LWJGL 源码）：引擎全部 Vulkan 调用点里
  只有此处真中招。其余分三类——① `npCommandBuffers`/`npSignalSemaphores`/`npBindings`/
  `npAttachments`/`npColorAttachments`/`npPoolSizes`/`npSetLayouts`/`npPushConstantRanges`/
  `npStages`/`npVertex*Descriptions`/`npDynamicStates`/`npQueueCreateInfos`/`npCode` 等**自动带**；
  ② `pSwapchains`/`pImageIndices`（count 由 `swapchainCount` 共用）与
  `VkWriteDescriptorSet.descriptorCount` 引擎**已显式设**；③ 字符串/单结构指针字段本就无 count；
- **教训**：**LWJGL 的 `pXxx(Buffer)` 是否顺手设 count，逐字段不同——不能凭"另一个字段自动带"
  就类推**。凡"数组 + 长度字段"的 Vulkan 结构体，落码时**逐个字段对着 LWJGL 源码核一遍**
  （`npXxx` 里有没有 `nXxxCount(struct, …)`），或干脆一律显式设 count（重复设无害）。
  这类坑的可怕之处是**静默**：结构体合法、校验层只在"下游行为可观测"时才报（本例靠
  acquire 语义暴露），没有校验层就是长期的静默 UB；
- **另一个教训**：上一轮曾据「`FrameLoop` 确实传了 `f.imageAvailable()`」判定外部诊断
  "submit 漏传 acquire 信号量"**不成立**——错了。**报错描述的现象是真的，只是机制猜错了**：
  传的是"Java 侧的对象"，丢的是"Vulkan 结构体的 count"。见「症状与其机制的区分」
  （§六 方法论 8）；
- **出处**：2026-11-12 用户二次报障（改完 #37 后报错不变，促成本项定位）；
  `javelin-rhi/.../VulkanQueue.java` 已修，**2026-11-12 用户实测通过**（重跑 `logs/error/error.log` 零 ERROR——三连环全消；同轮仅余 4 条 `Shader-OutputNotConsumed` 警告走 info 面）。

### 39. `RenderObject` 换代时缓存组件字段：运行时切开关不生效、重启才生效 ★迁移级（2026-11-14）

- **症状**：`MeshRenderer.castShadow` 在检查器里切了、回读也正确（回写成功），但画面不变；
  **重启编辑器后新值才生效**——即"改的是持久化数据，实时渲染没跟上"。
- **根因**：`SceneRenderBridge` 每帧 pull 组件，但 `RenderObject` 的 `castShadow` 是
  **`final` 字段、只在换代时**（mesh/material 指针变 → 重建实例）用构造函数读一次。
  运行时改开关不触发换代 → `RenderObject` 里一直是旧值 → 消费端（`computeShadow`
  的 caster 过滤）读到陈旧 `true`。重启走全新构造，故"看起来生效"。
- **修法**：**逐帧 in-place 同步**该字段（与 `world` 矩阵同节奏），去掉 `final` +
  加写口（`RenderObject.castShadow(boolean)` / `receiveShadow(boolean)`），桥每帧循环里
  一并写。判据：凡是"组件属性 → 渲染对象快照"的字段，**要么进换代判据、要么每帧同步，
  不能只在构造时读一次**（换代判据若含它，改开关会重建整个 RenderObject，代价大且
  影响拾取 ID/排序缓存，故取每帧同步）。
- **排查手法**：两侧各加一条 log 即可分离"写没写进去"与"渲染读没读到"——
  `commitField` 入口 log（有没有触发回写）+ 回读 log（回写后组件的值）+ 消费端变化 log
  （渲染侧读到的值）。本例三者合看即定位：写对了、回读对了、消费端没变 = 快照陈旧。
- **出处**：四期阴影质量分级 一-C（`Engine_Shadow_Quality_Design.md` §9）；
  `RenderObject` / `SceneRenderBridge` 已修，**2026-11-14 用户实测通过**。

### 40. 阴影正交盒只收 caster：接收者表面不在盒内 → 投影到接收者的影子被盒外裁掉 ★设计级（2026-11-14）

- **症状**：关掉**地板**的"投射阴影"后，两个立方体落在地板上的影子一个**整个消失**、
  一个**消失一部分**（关 caster 反而削掉了别的物体的影子）。
- **根因**：`sunViewProj` 正交盒原取**仅 caster 的世界 AABB 并集**（`Engine_Lighting_Design`
  §4.5 旧口径）。地板是 caster 时，它的 AABB 顺带把整块地板盖进盒里，立方体投在地板上的
  影子恰在盒内 → 正常。一旦地板退出 caster 集，盒缩成"只有两个立方体"那点范围，
  立方体**投影到地板**上的影子有部分落在盒外——着色侧盒外像素按"受光 1.0"处理 → 那部分
  影子消失。位置不同故两立方体症状轻重不一。
- **修法**：**投影正交下，盒覆盖接收者表面即覆盖其影子**——盒体域改为
  **全体不透明对象（caster ∪ receiver）并集** + 外扩 1.0 世界单位余量（`SHADOW_BOX_PADDING`）。
  代价 = 盒变大、同分辨率纹素变少、边缘精度略降；正确性优先，精度靠后续 CSM 视锥拟合找回。
- **教训**：**阴影盒的域是"可见范围"，不是"投影物集合"**——凡是"裁剪可见性/覆盖范围"
  类的盒（阴影图、剔除盒、light 包围），问"谁是**被覆盖者**"，不是"谁参与计算"。
- **出处**：四期阴影质量分级 §3.6 / §9；`RenderingSystem.computeShadow` 已修，
  **2026-11-14 用户实测通过**（关地板投射后立方体影子完整保留）。

### 41. 纹素吸附步长 ≠ 渲染纹素：吸附跳变非整数纹素 → 相机移动阴影边缘跳动 ★设计级（2026-11-18）

- **症状**：编辑器**平移相机**时阴影边缘明显跳动（旋转正常）；静止无恙。
- **根因**：`ShadowMath.buildCascadeMatrix` 纹素吸附的网格步长用 `2r/resolution`（球半径
  算的），而 ortho 盒宽是 `r + SNAP_SAFETY`（=1.0 **绝对世界单位**）——渲染纹素实为
  `2(r+1)/resolution`。吸附的全部语义在「跳变时世界纹素网格**恰平移一整渲染纹素** →
  重光栅化逐纹素等同 → 肉眼不可见」，前提是**吸附步长 = 渲染纹素严格相等**。步长错位后
  每次跳变网格平移 ≈0.97 渲染纹素（缺省档级联 1）——非整数，所有阴影边的光栅化覆盖
  同帧错开近一纹素 = 整个级联同时跳一下；相机每移 ~0.03 世界单位触发一次，连续移动 =
  连续跳动。另：`SNAP_SAFETY=1.0` 注释写「半纹素对角」，真实语义值 `texel·√2/2 ≈
  0.02~0.075` 世界单位，大了 ~50 倍——既浪费覆盖率也正是步长错位元凶。
- **修法**：①安全边改真实半纹素对角 `texel·√2/2`；②吸附步长改**最终盒宽的渲染纹素**
  `2·half/resolution`——跳变 = 精确一整纹素，平移相机零跳动。
- **教训**：**吸附/量化类稳定化，量化步长必须与消费端实际离散度严格一致**——「吸附网格」
  与「光栅化纹素」是两个独立来源的量，各算各的就 silently 错位；且**「稳定化生效」测试
  （亚纹素吸收）≠「稳定化正确」测试（跳变对齐整数纹素）**——原单测只测前者故未拦住，
  新增 `snapJumpEqualsWholeRenderTexel` 断言后者（原实现必挂）。
- **边界**：旋转相机时球半径 r 连续变化 → 步长缓变 → 平滑亚纹素蠕动（非跳变、不惹眼）；
  要旋转也完全稳定须盒尺寸也量化（Unity Stable 完整形态，遗留候选）。
- **出处**：四期阴影质量分级 §4.2-4 / §9.5 随验订正；`ShadowMath.buildCascadeMatrix` 已修，
  **2026-11-18 用户实测通过**（平移相机跳动消失）。

### 42. 编辑器辅助件混入场景级烘焙收集：8000 单位网格撑爆体素包围盒 → AO 全场无效 ★设计级（2026-11-19）

- **症状**：体素 AO 开启后**完全没有效果**（kernel 数学反复修三轮均无效）；日志里
  `体素化准备完成` 的包围盒高达 ±4226 世界单位。
- **根因**：`EditGridAppState` 的三层编辑器网格（`GRID_SIZE=8000`）是普通
  `MeshRenderer`，进了 `VoxelizationPass` 的全量 `renderers()` 收集——场景真实尺度
  仅 ~11 单位，包围盒被网格撑到 8452。后果级联：占用体素边长 8452/128 ≈ **66 米**，
  `maxDistance=10` 米 < 半个步长 → 每条射线 1 步跳出量程永不命中 → AO 场恒 1.0，
  乘了等于没乘。**症状在渲染，病根在收集**——kernel 侧怎么修都没用。
- **修法**：收集循环按 `!ro.isCastShadow()` 过滤——网格辅助线本就显式
  `setCastShadow(false)`（阴影投射同口径：**不投射遮蔽的编辑器辅助件不进任何
  场景级烘焙**），Gizmo/调试线走自定义 Pass 桶天然不进 `renderers()`。
- **教训**：**场景级收集（阴影 caster、体素化、将来的探针）必须显式定义「谁算场景
  内容」**，不能拿「渲染系统里所有 RenderObject」当默认——编辑器辅助件（网格/
  gizmo/预览体）与场景内容共用 `renderers()` 时，凡「按包围盒/按全体聚合」的算法
  都会被辅助件的极端几何污染。排障口诀：**先看收集面的输入分布，再改算法**。
- **出处**：体素 AO 排障（`Engine_VoxelAO_Design.md` §9）；`VoxelizationPass.prepare`
  已修，2026-11-19 实机效果恢复（后续口径问题另案）。

### 43. 新建描述符集只写部分 binding 就参与 draw：空白 binding 读值不可预期 → 全屏均匀变暗 ★Vulkan 语义级（2026-11-19）

- **症状**：体素 AO「整体均匀变暗」（阴影区/非阴影区统一压暗、角落无梯度）；VVL
  `VUID-vkCmdDraw-None-08114`：binding 8/9 `used in draw but has never been updated`。
- **根因**：set1 布局扩了 binding8/9，但 `viewLightsFor` 建 set 时只 update
  binding0~7——**集合建立帧即参与 draw**，空白描述符 = 未定义行为，驱动给它的
  采样值不可预期（实测为偏暗常数），表现为全屏均匀乘一个暗系数。
- **修法**：集合建立时**全 binding 写安全初值**（占位白图 + 零参数块 = 着色端门控
  返回 1），任何后续重指走「换整套新集合」（见坑 #44）。
- **教训**：**给既有 set1 布局加 binding 是全链路事件**——三处必须同步：布局 desc、
  集合建立时的初值 update、重指通道；漏任何一处就是 08114（VVL 能抓）或静默读垃圾
  （无校验层时）。审计口诀：`grep` 所有 `createDescriptorSet(该布局)` 点，逐个核
  update 是否覆盖全 binding。
- **出处**：体素 AO 批 D 排障（`RenderingSystem.viewLightsFor`）；已修，2026-11-19。

### 44. 共享描述符集的原地 update 无安全时机：隔帧/隔两帧都撞 03047（pending state = 已提交未完成） ★Vulkan 语义级（2026-11-19）

- **症状**：`VUID-vkUpdateDescriptorSets-None-03047` 反复出现——set1 binding8/9 在
  「帧 N collectFrame（本槽 fence await 之后）」update，仍报被在飞命令缓冲引用；
  隔一帧、隔两帧方案实测都撞。
- **根因**：对 fence 闸门的错误直觉——`f.await()` 只等**当前槽位自己**的 fence
  （`states[ringIndex]` 环形复用）。2 帧在飞下，帧 N collectFrame 时帧 N-1 的命令缓冲
  **已提交但 GPU 可能还在执行**（它的 fence 没有任何代码 await），而 03047 的判定
  原文就是 **pending state = 已提交未完成**。结论：**每帧都被录制的共享 set，
  原地 update 永远没有安全时机**——隔帧只是降低概率，不是消除。
- **修法**：**换 set，不 update**——网格身份变化时新建整套 set1（写全
  binding0~9；新 set 未被任何命令缓冲引用，update 零约束），旧 set 走
  `retireResource` 两帧退役（在飞缓冲引用的就是旧 set，等它们自然完成）。成本 =
  低频多建一个描述符集，可忽略。
- **教训**：**「等 fence」只保护同槽位环形复用，不保护跨帧共享资源**。凡是「多个
  在飞帧都引用的描述符集」，写它的唯一安全路径 = **换代（新建 + 退役旧）**，与纹理/
  PSO 退役同构——Vulkan 里「不可变资源身份」才是并发安全的单位。判别口诀：这个 set
  每帧都被 bind 吗？是 → 只能换代；否（一次性/独占）→ 才谈得上原地 update。
- **出处**：体素 AO 批 D 排障（`RenderingSystem.syncVoxelAo` 重写为换集合方案）；
  已修，2026-11-19 用户实测 03047 全清。

### 45. 接触漏光不是「阴影坏了」，而是纹素边界 + PCF 核 + slope bias 同向叠加；且 float 深度的 constant bias 是死旋钮 ★设计级（2026-11-20）

- **症状**：cube 半埋进平面，两者**接触处**一圈亮缝（漏光）；阴影其它地方正常，
  不是整块丢失，也不是 AO 问题。
- **根因**：三层叠加，全部**同向**（都让阴影变小）：
  ① shadow map 的遮挡轮廓只能落在纹素边界上 → 轮廓外半个纹素必采「无遮挡」，
  这是纹素化固有性质，与实现无关；缺省档近级联单纹素 ~3.3cm、远级联 ~12cm；
  ② PCF 核 3×3/5×5 有效半影可达 3 纹素，且比较采样器 `Filter.LINEAR` 自带硬件
  2×2 双线性（**HARD 档也在**）；③ 掠射面（地面/大平台）的 `depthBiasSlope`
  把 caster 深度外推数厘米 = 阴影内缩。
- **同族陷阱**：`biasConstant` 在 `D32_SFLOAT` 上几乎无效——Vulkan 的 constant 项以
  「最小可分辨深度」为单位乘算，float 深度约 `2⁻²³`，`2.0×2⁻²³ ≈ 2×10⁻⁷`（归一化），
  实测等于没加；真正起作用的只有 slope 项。切 `D16_UNORM` 后同一数值会**突然生效**，
  必调参。排查时若「调 biasConstant 画面毫无变化」，这不是没接线，是格式决定的。
- **本质约束**：漏光与 acne **共用同一份偏移预算**（少偏 = 阴影大 = 漏光少但自遮挡多；
  多偏反之）。因此不存在「只调一个旋钮两者全好」的解；要同时好只能①提高精度
  （级联细分/分辨率）、②收窄核、③消除自遮挡（接收面不入 shadow map）。
- **修法（本批）**：注入段 `refZ` 加**固定半纹素外扩** `0.5/(atlasSize/grid)`
  （归一化深度口径，与纹素尺寸精确绑定）+ 缺省重标（`pcfRadius`0.6、
  `refDepthOffset`0.02、`biasSlope`0.6、级联 4/距离 80）。净外扩 ~1cm 量级，
  亮缝从 ~10cm 压到 1~2 纹素。
- **教训**：看到「接触/交界处的缝」先算**纹素世界尺寸**（`2·halfW/resolution`），
  再算**核覆盖纹素数**，最后看 bias 方向——三者量级对齐才谈得上调参；只凭"阴影不对"
  去调 bias 会在漏光/acne 之间来回横跳。
- **出处**：`Engine_Shadow_Quality_Design.md` v0.7 §9.6；Backlog BUG-11（2026-11-21 验收通过后移出）；
  落码 2026-11-20，2026-11-21 用户实机验收通过（重导 `.shader` + `lighting.frag`、阴影组恢复默认）。

### 46. ping-pong 历史只建单代 + 反查只查不建：整条降噪链静默退化，改下游着色器毫无变化 ★资源管理级（2026-11-28）

- **症状**：B8 时域降噪「开了没效果」——改 rtdenoise.compute 画面零变化；RenderDoc 抓帧
  dispatch 数比预期少一半以上（应为 raw + temporal + atrous×2 = 4，实见 1）；开/关降噪
  开关画面完全相同。
- **根因**：两层叠加，全部静默——
  ① ping-pong 两代历史只有 slot 0 被显式申请创建，「拿本代找另一代」的反查**只查不建**
  → 另一代恒 null → 装配代码 `if (histWrite == null) return;` 退直出，**退化无任何日志**；
  ② 读代写死 slot 0 → 即使补建，slot 0 永不被写、累积年龄恒 0，temporal 仍逐帧直出
  （ping-pong 必须读代按帧奇偶交替，上一帧写的另一代即本帧历史）。
- **修法**：反查时惰性补建另一半（`computeIfAbsent` 同规格纹理）+ 读代
  `(frameIndex % 2)` 交替。
- **教训**：①**成对资源**必须有配对创建的保证点（工厂里两代一起建，或反查即建），
  「另一半由别人来建」的假设必然落空；②**静默退化路径必须有日志**——本次退化无日志，
  靠 RenderDoc 数 dispatch 才定位；③「开关开了画面没变化」优先怀疑**链路根本没跑**
  （数 dispatch / 看退化分支），而不是参数错；④ 描述符/纹理身份类缓存遇交替身份见坑 #47。
- **出处**：`RenderingSystem.rtDenoiseHistOtherFor` / `RTGIPass` / `RTReflectPass`（2026-11-28 修）；
  `Engine_RayTracing_Plan.md` §3.13 B8。

### 47. 「身份变即退役重建」的描述符集缓存 × ping-pong 交替身份 = 逐帧 churn（日志洪水） ★资源管理级（2026-11-28）

- **症状**：`CleanerRegistry`「释放 GPU 资源[手动]: DESCRIPTOR_SET」每帧刷 2~3 条不停。
- **根因**：temporal 段描述符集绑定的历史纹理随帧奇偶交替（坑 #46 修复后 ping-pong 真正
  跑起来暴露），而段缓存是「纹理身份变 → 退役旧集建新集」——交替身份 = 每帧换代。
- **修法**：缓存键升级为 `passKey + 四张纹理身份` 变体，每个 passKey 最多保留 2 个变体
  （正好对应 ping-pong 两代）轮流复用；出现第 3 个身份组（纹理换代/resize）才整组退役重建。
- **教训**：交替/ping-pong 资源与「身份键缓存」组合时，**缓存键必须含代身份、容量预留
  代数**；Cleaner 日志刷屏本身就是「每帧都在销毁重建某资源」的强信号，先查缓存键设计。
- **出处**：`RTDenoiser.setFor`（2026-11-28 修）。

### 48. JOML 矩阵打包 `VkTransformMatrixKHR` 按字段序直写 = 转置 + 平移整段丢失：全部 RT 求交只有原点附近物体能命中 ★API 语义级（2026-11-28）

- **症状**：RT 阴影可见性图几乎全白（受光），整帧只有一个孤立遮挡团；盒内天花板/墙体/
  外部物体的阴影全丢，GI 无墙面渗色。TLAS 实例数正确（= renderers）、方向/掩码/push
  全部核对无误，GI 与阴影共用同一 TLAS 却"看起来 GI 正常"（其实 GI 也只有原点附近
  的命中是对的，只是天光项掩盖了）；
- **根因**：`VulkanTlas.build` 打包实例矩阵按 `m00,m01,m02,m03 / m10,... / m20,...`
  字段序直写。但 **JOML 字段命名是 `m<列><行>`**（官方 javadoc 的矩阵图示：第 0 行 =
  `m00 m10 m20 m30`，平移在 `m30/m31/m32`），字段序前 12 个 = **前 3 列**——而
  `VkTransformMatrixKHR` 是 `float[3][4]` **行主序**、第 4 列位置放平移。直写的结果 =
  旋转/缩放被转置、**平移整段丢失**：所有实例几何塌到原点附近，只有变换恰在原点
  附近的物体碰巧还能被射线命中（那个孤立遮挡团）；
- **修法**：按行取值——`(m00,m10,m20,m30) / (m01,m11,m21,m31) / (m02,m12,m22,m32)`；
- **教训**：**JOML 的 `m<列><行>` 命名与「字段声明序 = 列主序」是两件容易混的事**——
  凡把 JOML 矩阵手写打包进**行主序**原生结构（`VkTransformMatrixKHR`、未来 DXR 的
  `D3D12_TRANSFORM` 同族），必须按行取 `m00,m10,m20,m30...`，不能按字段序顺写；
  能 `getTransposed()`/`get(FloatBuffer)` 走列主序的地方（UBO mat4 → GLSL）反而天然
  正确，所以同工程里"别处都这么写没事"不构成证据。另：**「实例数正确 + 方向正确 +
  掩码正确」不等于 TLAS 正确**——变换内容错时一切外围检查全绿，判据是拿一个已知
  远离原点的物体做遮挡真值对照（本次靠 RenderDoc 可见性图全白定案）；
- **出处**：2026-11-28 RT 阴影排障第三轮（用户 RenderDoc 抓 `RTShadow` 可见性图全白
  一个团 → 逐层排除方向/掩码/BLAS 后命中打包层）；`VulkanTlas.build` 已修，
  同日用户实机确认「终于对了」（RT 阴影 100% 档盒内阴影/结构阴影/外部投影全部恢复，
  GI 出现墙面渗色）。B0~B9 全链此前「待实机验收」，本坑是首轮真值对照抓出的最大单因。

### 49. 半分辨率采样全分辨率 G-Buffer 的归一化除错尺寸：「修复」与原 bug 等价，时域累积永不收敛 ★坐标口径级（2026-11-28）

- **症状**：B8 降噪链「开着但没效果」——GI/反射静止也噪点不收敛；RenderDoc 抓
  `RTGI:Temporal` 输出 = 满屏 raw 级雪花（无任何累积痕迹）；
- **根因**：`rtdenoise.compute` 的 `gUV(p) = (p+0.5)/textureSize(uWorldPos)`——`p` 是
  **半分辨率**像素坐标（0~W/2），除的却是**全分辨率**尺寸：采样落点 = 全分辨率纹素
  `p` 本身 = **屏幕左下四分之一区域**。半分辨率像素 `p` 对应的全分辨率纹素是 `2p`，
  归一化少乘 2。而这是**第二轮踩同一个坑**：11-27 曾修过「texelFetch 拿半分辨率 px
  采全分辨率图只读 1/4 区域」，修法是把 texelFetch 换成 texture+gUV——但 gUV 的映射
  与 texelFetch(px) **逐纹素等价**，修复形同未修（还配了一段声称已修的注释）。
  temporal 的重投影源 `wp` 取自错误表面 → 历史在错误位置间混合 → 永不收敛；
  atrous 保边权全取自错误区域 → 边缘保持失效；
- **修法**：`gUV(p) = (2p+0.5)/全尺寸`（2×2 块首纹素中心，NEAREST 点采）；
- **教训**：**「修复」必须用真值验证，不能靠"写法看起来更对"**——texelFetch→texture
  的改动形式上是「修了」，映射语义一字未变；上一轮修复没有实机对照就归档，坑原样
  活到下一轮。坐标换算类代码的验收判据是**端到端可观察量**（本例 = temporal 输出
  静止收敛），不是代码形状。另：归一化时**分子分母必须同一分辨率空间**，跨分辨率
  采样先写清楚「半分辨率像素 → 全分辨率纹素 = ×2」再动手；
- **出处**：2026-11-28 第四轮排障（用户抓 `RTGI:Temporal` 输出全噪 → 逐行重推坐标
  数学命中）；`rtdenoise.compute` gUV 已修，同日用户实机确认 GI 噪点消失。

### 50. 行/列可分离的采样抖动：整行/整列共享随机分量 → 结构化条纹 ★采样设计级（2026-11-28）

- **症状**：RT 反射 raw 图满屏**竖直条纹**（非雪花）；GI 墙面曾见**蕨叶状弧带**（同族）；
- **根因**：两处采样抖动都犯了「相关性」错误——
  ① `rtreflect.compute`：`jitter = (radicalInverse(px.y·K₁), radicalInverse(px.x·K₂))`——
  第一分量只依赖行、第二分量只依赖列：**整行共享抖动半径、整列共享方位角**，命中/打空
  沿列相干成竖条纹；
  ② `rtgi.compute`（上一批已修）：`hammersley((i+frameShift)%spp, spp)`——`(i+s)%N`
  只重排同一组 N 个方向、**样本集合跨帧不变**，且全屏像素同向 → 结构化弧带、时域
  累积零新信息；
- **修法**：统一改 **Cranley–Patterson 旋转**——保留分层样本（Hammersley），加
  逐像素×逐帧的 `hash12` 二维抖动 `fract(u + jitter)`：分层性不破、像素间/帧间全解相关；
- **教训**：**Monte Carlo 采样噪点必须是逐像素不相关的雪花**——raw 图出现任何
  结构性图案（条纹/弧带/棋盘）都是采样相关性的强信号，不是「噪点多一点」的问题；
  时域累积只能收敛不相关噪声，对相关误差无解（收敛慢且留结构残差）。构造逐像素
  随机量时警惕「分量分别只依赖 x 或 y」的可分离形式——它必然产生行/列相干；
- **出处**：2026-11-28 用户 RenderDoc 抓 `RTReflect:Temporal` uIn 竖条纹实锤；
  `rtgi.compute`（第三批）与 `rtreflect.compute`（第四批）均已改 hash12 抖动并实机通过。

### 51. 时域历史纹理惰性创建 = 未定义显存，无「断档检测」时首启读垃圾且噪声永久自循环 ★资源管理级（2026-11-28）

- **症状**：运行中打开反射档后，`RTReflect:Temporal` 输出满屏无结构雪花、永不收敛；
  抓 uIn2（历史）= **平铺 "UNDEFINED" 字样的未初始化显存图案**；
- **根因**：ping-pong 历史纹理惰性创建、内容是未定义显存；`historyValid` 只查
  prevViewProj 与断帧，**不知道本 Pass 上一帧是否跑过**——运行中首开（档位 0→100）、
  关档恢复、TLAS 空帧之后，垃圾历史被当有效历史读入：垃圾 age 让混合权重趋零
  （甚至 NaN），噪声写回历史后自我循环、永远洗不掉。GI 链未发作纯属侥幸（场景
  加载即启用，首帧断帧判据兜住）；
- **修法**：每视口记录「最近一次 temporal 进图帧号」（`denoiseFrames`），**断档即
  失效**——任何中断后第一帧直出 raw 重建历史，第二帧起正常累积；
- **教训**：**「读历史」类链路必须回答「历史从哪一帧开始可信」**——创建即垃圾的
  纹理 + 只查外部条件的有效性判据 = 必然在某个启用时序上读到垃圾；判据要含
  「生产者上一帧确实生产过」。另：排障时**未定义显存的图案（如 UNDEFINED 平铺字样）
  是免费的定位信息**——看到它直接锁「谁该写没写」，不用猜内容；
- **出处**：2026-11-28 用户首开反射档抓帧实锤；`RTGIPass`/`RTReflectPass` 加断档
  检测，同日实机确认反射收敛（首帧雪花 → 1~2 秒平滑）。

### 52. 保边模糊的位置容差按邻域世界跨度自适应：掠射面放大到米级，亮区沿表面糊进阴影区 ★权重设计级（2026-11-28）

- **症状**：RTGI 档 Cornell 盒内整体过亮、物体无投影、阴影被「洗掉」；但纯 CSM 正常、
  `--rtDenoiseBypass`（三链全关）正常——锁定降噪链而非求交/布光；
- **根因**：`rtdenoise.compute` ATrous 的 `posTol = max(0.05, 邻域世界位置跨度 × 1.5)`
  ——掠射面（地面/墙面）半分辨率相邻纹素世界距离 0.5~2m，容差被放大到米级，
  `exp(-d/posTol)` 衰减失效 ≈ 米级盒式模糊。GI 辐射度图本身光滑所以验收时没暴露；
  二值可见性图的亮区直接沿地面糊进阴影区好几米，边界全毁；
- **修法**：`posTol` 钳上限 0.30（保留自适应下限应付斜面）；RT 阴影链 ATrous 摘除改
  copy 直出——**二值边界信号不经空间模糊**，灰阶半影归时域累积与单帧多 tap；
- **教训**：同一滤波参数对「连续信号（辐射度）」和「边界信号（可见性）」不能通用；
  容差类自适应必须带物理上限，否则总有一个视角把它放到荒谬值；
- **出处**：2026-11-28 用户实机 A/B（CSM / bypass 双正常）锁定链路，REND-23-F 二次修正。

### 53. 把 TAA 抖动后矩阵用于「与抖动无关」信号的重投影：uv 随 Halton 相位摆动 → 判据间歇误判 → 年龄反复清零、输出在累积与 raw 间跳动 ★矩阵口径级（2026-11-28）

- **症状**：静止相机下 RT 阴影边缘「一直跳动」；
- **根因**：RT 降噪 temporal 借 TAA 的 `prevJitteredViewProj` 做重投影——TAA 静止时
  每帧 Halton 抖动 ±~1px，重投影 uv 随相位摆动，在摆动后的 uv 上 NEAREST 采世界位置，
  掠射面相邻纹素世界距离 >0.15m → `disjoint` 间歇命中 → 年龄清零、该帧直出 raw——
  Halton 相位循环 = 周期性跳动（重置帧 raw、累积帧稳值，交替可见）；
- **修法**：RT raw 图（可见性/GI）由 G-Buffer 几何算出、**与 TAA 抖动无关**——重投影
  改用未抖动矩阵（`TaaHistory` 增 `prevRawViewProj` 滚代，`rtPrevViewProjFor` 换源）；
- **教训**：**重投影矩阵口径必须匹配「数据是否随渲染矩阵抖动变化」**——G-Buffer 派生
  信号一律用未抖动；借用现成访问器前先问「它抖动过吗」；
- **出处**：2026-11-28 用户实机报阴影边跳动。

### 54. 边界信号的时域累积「移动两难」：移动作废 → raw 闪烁、移动混合 → 拖影；根治 = TAA 式 3×3 min/max 邻域钳制 + NaN 保险丝 ★时域设计级（2026-11-28）

- **症状**：相机移动拖影（移动混合档）；改成「移动作废历史」后转动相机即闪烁；
- **根因**：拒绝判据（重投影点世界距离 >0.15）在平坦表面相邻纹素恒通过——边界随相机
  移动在表面上滑动，相邻纹素的历史值混入即拖影；一刀切作废则 raw 二值/颗粒噪声
  全暴露。同一信号两种处置各有硬伤，判据调阈值治标不治本；
- **修法**：混合结果**钳进本帧 raw 的 3×3 min/max 邻域**（TAA 同款）——误判通过的
  历史被拉回当前局部范围，拖影一两帧内消散，静帧累积路径钳制是恒等操作；移动帧
  恢复累积消除闪烁；另加 `isnan/isinf` 显式拦截垃圾历史（**NaN 静默穿透一切比较
  判据**，是 #51 自循环类问题的兜底强化）；
- **教训**：「拒绝判据」与「钳制兜底」必须配对——前者挡大错误，后者把漏网小错误
  有界化；单靠拒绝判据调阈值，永远在「拖影」和「闪烁」之间左右横跳；
- **出处**：2026-11-28 用户实机「拖影 → 闪烁」两难往返实锤。

### 55. 调试直显与生产路径起点偏移口径不一致：F9 主光态缺法线偏移，掠射自交 = 假遮挡 ★工具口径级（2026-11-28）

- **症状**：F9 主光方向态下盒内地板、室外地砖大片近距命中（v≈0 亮蓝），看似
  「全被遮挡」，与生产渲染（地面受光）矛盾；
- **根因**：`raytrace.compute` mode 2 起点 = `worldPos + dir × 0.01`（只沿光方向），
  缺 `rtshadow.compute` 同款 `n × 0.05` 法线偏移——射线与地面近乎相切时立刻重击
  自身/相邻砖块，v≈0 近距命中正是自交指纹；
- **修法**：调试直显与生产路径保持同一偏移口径（待落码）；排障时先用「v≈0 近距
  命中」特征识别自交，别把直显假遮挡当生产 bug；
- **教训**：**真值对照工具自身要先自证口径一致**，否则「对照」变「误导」；
- **出处**：2026-11-28 F9 排障实机实锤。

### 56. buffer_reference 直读按 uint32 读 UINT16 索引缓冲：垃圾顶点号 → PhysicalStorageBuffer 越界读 → 设备丢失 ★契约级（2026-11-28）

- **症状**：引擎启动即崩，`vkWaitForFences` 返回 `VK_ERROR_DEVICE_LOST`（VkResult=-4）；
  随后 `vkDestroyDevice` 校验层报 82 个未销毁对象（崩溃后关机的次生报告，非根因）；
- **根因**：`MeshUpload` 索引缓冲按顶点数选位宽（≤65535 顶点 = `UINT16` 存储、4 字节
  补零对齐），L2a 顶点直读 shader 却按 `uint` 数组读索引——读出的是两个 16 位索引
  拼成的垃圾顶点号，经 `i×strideF+offset` 算出天文级字节偏移做 buffer_reference 读。
  **PhysicalStorageBuffer 寻址不受 robustBufferAccess 保护**（该特性只管 SSBO 描述符
  通路），越界读直接页错误打崩设备；
- **修法**：代理表 `meta.w` flags bit0 带索引位宽，UINT16 时 shader 按 uint 字读再拆半
  （`word >> ((i&1)*16)` & 0xFFFF——MeshUpload 补尾零对齐正是为这个读法预留，
  体素化 compute 先例同口径）；**凡是走 buffer_reference 的读都要先审「位宽/stride/
  偏移」三个口径**，它一出错就是设备级崩溃而非读零；
- **教训**：设备丢失先查「未受保护的寻址通道」（buffer_reference / deviceAddress），
  不是先查描述符；VVL 关机泄漏报告是崩溃的果不是因；
- **出处**：2026-11-28 Lumen-lite L2a 落码后首启实机实锤（Cornell 盒全小网格 = 全
  UINT16 索引）。

### 57. 空间相干采样破坏时域收敛：halton 固定底点只旋方位角 = 结构随相位流动（盒顶「水流」）；单射线二值 raw = 边缘微跳 ★采样设计级（2026-11-28）

- **症状**：静止相机下 RT 阴影边缘残留微跳；盒顶间接光区出现「水流」状流动图案
  （纯间接光区 GI 噪声直接可见）；
- **根因**：两个独立但同族的采样缺陷——①`rtgi.compute` 半球采样用 halton2 固定底点
  只旋方位角：4 个采样点的极径/仰角集合全屏相同（空间相干），只随相位变化（时间上
  在动）——temporal 收敛后结构化图案仍缓慢流动；②`rtshadow.compute` 头注释写的是
  「8 tap 黄金角螺旋（单帧灰阶半影）」而实现只有**单条随机抖动射线**（注释与实现
  脱节）——边缘 raw 纯二值逐帧翻转，temporal 只能靠 α 地板权重硬磨 = 残余微跳；
- **修法**：①GI 采样改方位角/极径**双 hash** 完全解相关（逐像素/逐帧/逐采样白噪声
  ——白噪声形态下累积才收敛于真值）；②rtshadow 恢复注释里设计的 8-tap 黄金角螺旋
  （GOLDEN_ANGLE=2.39996323，半径 sqrt((i+0.5)/8)·SUN_CONE，相位逐帧 hash 轮换）——
  单帧 8 级灰阶半影，raw 方差降 8 倍；
- **教训**：**时域累积只对「逐帧白噪声」有效**——任何形式的采样相干（空间同构底点
  集合、逐帧相位慢变的结构）都会穿透累积变成可见动画；头注释与实现脱节时以代码
  为准逐行核，「设计上应该有」的优化可能根本没落；
- **出处**：2026-11-28 静止相机实机实锤（L2a 验收期）。

### 58. 时域重投影离散度用固定米级阈值：掠射暗区逐帧判 disjoint → 累积完全不生效，raw 方差成「水流」★判据设计级（2026-11-28）

- **症状**：盒内纯间接光暗区（后墙底部/地面远端）出现缓慢波浪状「水流」，亮区无；
  bypass 时 raw 只有随机噪点、无水流；Δtrous 钳制换方差钳制、加深累积、采样解相关
  全部无效；
- **根因**：`temporalAccumulate` 的 `distance(histPos, wp) > 0.15` 是固定世界米阈值，
  而暗区恰是**掠射面**（Pitfalls #52 同源：掠射视角下半纹素足迹跨米级）。相邻纹素
  世界位置差本就 > 0.15 → 这些像素**逐帧判 disjoint → 直出 raw、age 恒 1**，时域累积
  从未生效；raw 巨方差经 ATrous 空间扩散即成波浪；
- **第二重缺陷（同批修）**：`rtgi.compute` 对 miss 射线**完全不累加**——暗区多数方向
  打空，可见的只剩「是否命中红墙」的二值跳变，单帧方差极大。miss = 射向天空，物理上
  应计天光辐照度；
- **修法**：①离散度阈值改按本像素邻域世界跨度自适应 `max(0.15, span×3)`（误容进来的
  错误历史由 μ±σ 钳制兜底）；②miss 分支累加 `ambientRadiance × dot(normal,dir)`；
- **教训**：**时域累积失效要先验「age 是否真的在涨」而非调混合权重**——所有 α/地板
  权重调参在 age≡1 时都是空转；判据阈值里凡有「世界米数」的常量都要按邻域跨度自适应；
  另：光源项漏项（miss 不计天光）会让低信号区方差爆炸，是「暗区独有噪点」的常见源头；
- **出处**：2026-11-28 Lumen-lite L2a 验收期实机实锤（连续四轮修才定位）。

### 59. 二值链与辐照度链共用同一位置容差常量：GI 的 ATrous 在掠射暗区权重≈0，空间平滑整段失效 ★参数作用域错配（2026-11-28）

- **症状**：盒内纯间接光暗区呈缓慢流动斑块（「水流」），temporal 侧一切调参（NEAREST
  重投影 / μ±σ 钳制 / α 地板 / disjoint 自适应）全部无效；
- **根因**：`rtdenoise.compute` 的 `POS_TOL_MAX = 0.30` 是按 **RT 阴影（二值可见性、
  绝不能糊）** 口径定的全局常量，但 GI/反射与阴影**共用同一支着色器与同一常量**。
  连续辐照度场需要米级低频平滑（Lumen final gather 即在 16×16 quad 内插值），而掠射
  暗区邻域跨度本就米级 → `exp(-d/0.30) ≈ 0.03` 几乎全拒，**GI 的 ATrous 输出 ≈ 输入**；
  于是只剩 temporal 的 1/256 地板磨噪：暗区单帧相对噪声≈100%，稳态残余
  `σ·sqrt(α/2) ≈ 4%`，各像素累积相位不同 → 缓慢斑块；
- **修法**：容差上限改由 push `params.w` 按链路传入（GI 2.5m / 反射 1.0m / 阴影链走
  COPY 不进 ATrous），缺省回落 0.30；α 地板同时 1/256 → 1/1024（残余 ~2.5%）；几何
  边界由法线夹角权（pow8 硬拒）保证，放宽位置容差不会糊过墙-地交界；
- **教训**：**多链路共用一支 shader 的调参常量，必须逐链路审「这个常量的物理前提对
  另一条链路是否还成立」**——按最严格链路定的值，会把需要大范围平滑的连续场打死；
  另：把「每像素求交直接出屏」的架构硬磨到干净是有极限的，正解是低频缓存（见
  `Engine_Lumen_Plan.md` L4）——EWMA 地板长度本身就决定噪声下限；
- **出处**：2026-11-28 连续六轮修后的架构级定位。

### 60. 时域重投影未补偿上帧 TAA 抖动 + 固定 α 地板：暗区低频斑块（「水流」）★时域两条同源缺陷（2026-11-28）

- **症状**：静止相机时盒内纯间接光暗区呈缓慢流动斑块；`--rtDenoiseBypass` 无此现象；
  改钳制方式 / 改重投影采样 / 改地板数值均只改幅度不改形态；
- **根因 A（形态产生者）**：`worldPos` 取自**抖动后** G-Buffer，重投影得到的是「上帧
  抖动后采样点」的屏幕位置，代码未减上帧抖动偏移就落纹素网格。静止帧 Halton 相位逐帧
  轮换 → 重投影点摆动 ≤0.5 全分辨率像素 → 落在半分辨率纹素边界附近时 NEAREST 的 hpx
  在相邻纹素间来回跳，每次取到**累积年龄不同**的邻居 → 输出随相位呈结构化斑块；
  **根因 B（噪声地板）**：α 有固定下限时 EWMA 永不收敛，稳态噪声 = 单帧噪声 × sqrt(α/2)；
  暗区单帧相对噪声≈100%（多数射线打空），1/256 → 残余 ~6% 在 SNR≈1 处直接可见；
- **修法**：①push 增 `prevJitter.xy`，temporal 里 `uv -= prevJitter / fullSize` 落回上帧
  纹素网格（TaaHistory 增 `prevAppliedJitter` 并在 `writeCameraBlock` 滚代）；②地板改由
  push `prevJitter.z` 按相机运动状态传入——静止 1/4096（近似纯累积、噪声持续下降）、
  移动 1/32（响应快、不拖影，误差交 μ±σ 钳制兜底）；
- **教训**：**抖动与重投影配对时必须两边一致**——要么都用抖动后坐标（则重投影必须补偿
  抖动），要么都用去抖坐标；半套会造出「相位驱动的重投影摆动」，形态是结构化斑块而非
  白噪，极易被误判为降噪器/滤镜问题。另：EWMA 的地板值就是噪声下限，静帧场景应允许
  地板趋零、由邻域钳制承担唯一更新通道（TAA `clampHistory` 语义）；
- **出处**：2026-11-28 排障第七轮（浏览器/残差形态匹配后定位）。

### 61. 帧号作为「同量平移」注入 hash → 相邻帧随机场高度相关，累积出方向性残影（暗区「水流」）★随机数质量级（2026-11-28）

- **症状**：盒内纯间接光暗区呈缓慢流动的水纹；`--rtDenoiseBypass`（raw 直出）只有噪点、
  无水流；关 GI（改常量环境光）正常；**TAA 全程未启用、重投影落点稳定**；把降噪链
  参数（α 地板 / 钳制 / 重投影采样 / 位置容差）改了六轮，幅度变、形态不变；
- **根因**：三条光追链的采样随机数都用
  `hash12(vec2(pixel) + frame * 17.0)`（另有 `frame*29.0` 第二支）。`hash12` 内部对
  `fract(p * 0.1031)` 敏感，**0.1031 的周期 ≈ 9.7**；每次 `+17` 的平移量
  `17 * 0.1031 ≈ 1.753` 恰是其 **约 18% 周期**。于是 frame 递增时，整幅随机场是
  **同一图案的平移副本**，而不是逐帧独立的随机场。单帧看起来是噪点（所以 bypass
  正常），但多帧累积时这个「平移的图案」留下**方向性结构**——视觉上就是水在流动；
- **为何只在暗区**：亮区信号强、方差大，残影的相对幅度被掩盖；暗区 SNR≈1，任何残差
  都可见（也造成「右半边」的假象——那只是暗区所在位置）；
- **修法**：三条链（`rtgi.compute` / `rtreflect.compute` / `rtshadow.compute`）的采样
  随机数换成整数 **pcg3**：`v = (px.x*1973) ^ (px.y*9277) ^ (f*26699) ^ (k*4317)`，
  像素/帧号/采样序号直接参与整数乘与异或，逐帧真正独立；
- **教训**：**光追的帧间抖动必须用「整数混合型 hash」，禁止把帧号当浮点平移加到
  采样坐标上**——sin/fract 系 hash 的输入周期与平移步长一旦成整数比，帧间相关性就
  回来了，而症状只在多帧累积后出现，单帧完全看不出来，极易被误判成降噪器问题；
  另：这类问题在「关掉累积就正常」时会强烈误导排查方向，须优先怀疑随机数质量；
- **出处**：2026-11-28 排障第八轮（用户提供「TAA 从未开启 / 关降噪只有噪点」两条关键
  约束后定位）。

### 62. 稀疏锥采样的相位逐帧轮换 + 时域累积 = 「水流」（阴影链半影区缓慢漂移）★采样设计级（2026-11-28）

- **症状**：盒内**半影覆盖的暗区**（后墙与地面交界、盒内阴影处）出现缓慢流动的水纹；
  亮区没有；`--rtDenoiseBypass` 只有噪点；**`--rtGiOff` 仍有水流、`--rtReflectOff`
  仍有水流**（两者取交集 = 只剩 RT 阴影链）；旋转相机时水流固定在屏幕上不跟场景走；
  开相机 TAA、防闪烁调高水流变快；
- **根因**：`rtshadow.compute` 用 8 tap 黄金角螺旋在太阳角半径锥内铺采样点，而螺旋的
  **起始相位逐帧轮换**（`rotation = hash(... + frame·K)`）。8 个点在有限圆盘上的**覆盖
  比例随旋转角度周期性波动**——旋转到某些角度，锥的外圈/内圈覆盖更密或更疏，8 tap 的
  均值因此逐帧小幅起伏。这串起伏被 temporal 的 EWMA 累积后，就成为**在时间轴上缓慢
  移动的纹理**＝水流；
- **为何只在暗区/半影**：全亮区 8 个 tap 全命中（vis=1 恒定）、全暗区全打空（vis=0
  恒定），只有**半影带**的 vis 落在 0~1 之间、随覆盖率波动，且那里信号最弱（SNR 最低）；
- **为何「关降噪就消失」**：raw 是每帧独立的小幅波动（看不到累积），只有 temporal 把
  它积成可见的低频图案——这正是「关降噪只有噪点」的真正含义，不是降噪算法差，是
  **喂给它的序列本身在漂**；
- **修法**：①采样相位**只依赖像素、不依赖帧**（每像素一个固定随机相位 → raw 对静止
  场景完全确定，时间维度零波动）；②阴影链的时域累积在相位固定后**重新启用**（静止帧
  raw 恒定 ⇒ 累积恒等于该值、不漂；旋转时才用它压闪烁，α 地板 1/32 保证跟得上）；
  ③**半影的空间量化改由 tap 数承担**（8→16：定相位下 tap 数就是灰度级数，8 级会被
  看成「阴影边一片噪点」）；④GI/反射链相反——它们 per-pixel 只有 4 spp，必须逐帧换
  样本做累积（前提是随机数帧间独立，见 #61，且 GI 已改低分缓存见 #63）；
- **教训**：**「稀疏采样 + 逐帧换样 + 时间累积」三者同时成立时，只要单帧估计的期望值
  随相位移动，累积出来的就是流动图案而不是更平滑的结果**。判断这类问题的关键是看
  「单帧估计量的期望是否随帧变化」——会变就不能累积；要累积就必须让每帧是无偏且
  帧间独立的同一分布采样；
- **出处**：2026-11-28 排障第九轮（用 `--rtGiOff` / `--rtReflectOff` 两组旁路取交集，
  从三条链收敛到 RT 阴影一条）。

### 63. per-pixel 时域累积的「独立随机游走」——漂移的空间差异本身就是图案★降噪架构级（2026-11-28）

- **症状**：RTGI 暗区（盒内半影/纯间接光）缓慢流动的水纹；只在那片暗区可见（曾被误读为
  「屏幕右半边锁定」）；`--rtDenoiseBypass` 只有噪点；`--rtNoAtrous` 噪点+流水；
  `--rtNoTemporal` 只有噪点；
- **决定性诊断**：给 temporal 的每条「不累积」出口染色（`--rtDenoiseDebug`，正常累积也
  染灰）后实测**全屏零拒绝**——超界/相机后方/历史无效/位置不匹配一个都没有。即重投影
  （矩阵、uv、比例、尺寸）**完全正常**，问题不在采样坐标；
- **根因**：静止时 α = 1/(age+1)、无地板 ⇒ 每个像素的估计是一串极慢的独立随机游走。
  每个像素的采样噪声彼此独立，于是**累积值的残余误差也彼此独立**，邻居之间不同步——
  这些「各自漂移的邻居」在空间上就构成一片缓慢移动的纹理＝水流。它不是采样相位、不是
  随机数质量、不是钳制强度的问题，而是「**逐像素独立累积**」这个架构形态本身；
- **为何关掉累积就消失**：raw 每帧独立、幅度小，肉眼读作噪点；一旦跨时间平均，误差的
  **时间常数变长**，人眼从「闪烁」切换到「流动」的感知通道，图案就显形了；
- **修法（十二修，最终形态）**：把 GI 的**时间状态整体搬离 per-pixel**——新增 1/16 分辨率
  的辐照度缓存（RGBA16F ping-pong）：一格覆盖 16×16 全分辨率像素，其值 = 该块 raw 均值
  与上帧格值累积，输出由格值**双线性插值**。相邻像素读到同一格（或同一组格），根本不存在
  「各自的随机游走」，流动纹理无处生成；顺带每格聚合上百个样本，噪点同时被压掉。
  **先试过、但不够的方案**：入口做保边 3×3 平滑（`--giTemporal` 形态）——耦合半径只有
  3 像素，压不住几十像素尺度的低频漂移，实测仍流动；
- **另一个必须避开的坑**：**不要把「已累积的历史」反复做低通**。每帧对历史做一次固定核
  平滑，等效于反复卷积——核半径按 √n 累积，几十帧后就收敛到全屏一个色（无限糊）。要
  低通的是**每帧重建的当前帧输入**或**独立于时间的格子状态**，不能是累积结果本身；
- **教训**：**时域累积的时间状态必须放在与像素解耦的低频载体上（格子 / probe）**。
  per-pixel 长时累积没有折中：核开小了是流动，核开大了是无限糊。判断口径：把累积前的
  输入做一次邻域平均若图案不消失，说明病灶在「状态载体」而不在累积公式、钳制、随机数；
- **出处**：2026-11-28 排障第十至十二轮（染色诊断零拒绝 ⇒ 排除采样坐标 ⇒ 3×3 耦合无效
  ⇒ 落到状态载体，改低分辐照度缓存）。

---

## 六、排障方法论（沉淀）

1. **隔离实验，一次只改一个变量**：本轮三角形排查的收敛路径——
   `cull=none`（排除剔除）→ `vb=shader` 顶点写死（排除顶点缓冲/输入装配）→
   正/负高度视口（排除翻转）→ 回读显存（定位字节错位）。每轮实验只回答一个是非题。
2. **数据级 bug 静态审查查不出**：代码全链路"看起来都对"时，上回读——
   hostVisible 内存在写入后重新 map 打印，一锤定音。
3. **诊断开关默认值写死在源码**：`JavaExec` 子 JVM 不继承命令行 `-D`
   （需 build.gradle 显式 `systemProperty` 转发），IDE 直接跑 Main 时环境变量也不可靠；
   排查期最稳的方式是默认值直接写在源码里，重编译即切换。
4. **核对配置生效看日志**：每轮实验先确认日志 config 行/时间戳是新的，再解读现象——
   旧日志当新日志贴出会浪费一整轮。
5. **本机无 javap/java 可用时**（gradlew toolchain JDK 不在常规路径），
   别指望反编译 LWJGL 验证签名——改从调用方行为佐证（如"设备队列创建依赖 pXxx 自动带 count"）。
6. **渲染行为与源码矛盾时先查二进制产物新旧**（2026-10-25 gizmo 被 box 遮挡案）：
   运行时消费的是 Library 编译产物（.asset），不是源码——`ls -la Library` 的产物
   时间戳 vs 相关源/内置资产的 git 改动日期一键判别"旧产物劫持"（产物早于源=嫌疑
   坐实）；配套观测信号=目标 Pass 桶恒空（其回调首帧日志从不打印）。根治链归
   Editor_Design §6.3（meta 统一+releaser 内容字节比对，2026-10-25 用户实测验收）。
7. **GPU 侧卡住就抓帧，别只靠推演**（2026-11-11 用户指定 RenderDoc 为**重要工具**）：
   引擎与 RenderDoc 都由用户运行，我方给**具体抓帧请求**（帧 / Pass / 哪个 draw /
   导出哪些 attachment 或绑定 / 核对哪个管线阶段）。一次能看清：attachment 实际内容、
   描述符实际指向哪个资源、PSO 顶点输入布局与固定态、draw 管线状态、VVL 消息——
   #35（越权读零）与 #36（vertex input location 错位）这类「链路全对、结果不对」
   的问题，抓帧是分钟级断案手段。引擎内轻量替代面 = dbg-2 G-Buffer 可视化
   （`Engine_DebugTools_Plan.md`）；口径同见 `AGENTS.md`「渲染 / Shader 排障：RenderDoc 抓帧」。
8. **区分「报错描述的现象」与「你以为的机制」——现象为真，机制可以猜错**（2026-11-12 坑 #38，
   起因=坑 #37 一轮误判）：校验层说"acquire 信号量没被等待"，我方查了 Java 侧确实传了
   `f.imageAvailable()`，就判"外部诊断不成立、是布局连带症状"——现象其实完全属实，
   只是丢在了**C 结构体字段**（`waitSemaphoreCount` 未设）而不是 Java 参数。教训：
   否证一个报错前先问「我是否核对到了**驱动真正读的那一层**（结构体字段/内存/句柄）」；
   Java 侧"我传了"只证明你没漏参数，不证明字段被填。**下一层（LWJGL 绑定 → 结构体）才是
   真值面**，逐字段对着绑定源码核（本例一读 `npWaitSemaphores` 就落地）。
   与之配套：**同一门类的坑要一次性全仓审计**——本例顺手把引擎全部 Vulkan 结构体 ×
   设置器对核了一遍（结论见坑 #38），避免同族复发。
9. **RenderDoc 抓 Java/LWJGL 程序：Launch Application + @argfile，且 argfile 引号内
   反斜杠会被转义吃掉**（2026-11-28，光追排障全程依赖）：Java 程序用 RenderDoc 的
   正确姿势 = 先 `jcmd <pid> VM.command_line` / `VM.system_properties`（user.dir）拿到
   运行中进程的完整命令行与工作目录 → 写成 Java @argfile → RenderDoc Launch Application
   填 `java.exe + @文件路径 + 工作目录`。**大坑**：argfile 引号内 `\` 是转义符，
   `D:\Workspaces\...` 会被解析成 `D:Workspaces...`（ClassNotFoundException，且
   `-XshowSettings:properties` 验证时折行显示会伪装成「只有第一段」）——**classpath
   一律写正斜杠**；抓帧键默认 F12 会撞引擎调试键，先在 Settings→Hotkeys 改掉；
   RenderDoc 走 `build/libs` 的 jar，改 Java 代码后必须重新打包再抓，否则永远在验旧构建
   （「修复没生效」假象的来源）。
