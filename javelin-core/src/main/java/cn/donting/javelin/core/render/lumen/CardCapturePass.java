package cn.donting.javelin.core.render.lumen;

import cn.donting.javelin.core.assets.AssetManager;
import cn.donting.javelin.core.assets.shadow.SpvShader;
import cn.donting.javelin.core.physics.collision.Aabb;
import cn.donting.javelin.core.render.RenderObject;
import cn.donting.javelin.core.render.RenderView;
import cn.donting.javelin.core.render.RenderingSystem;
import cn.donting.javelin.core.render.material.Material;
import cn.donting.javelin.core.render.material.Shader;
import cn.donting.javelin.core.render.mesh.Mesh;
import cn.donting.javelin.core.render.mesh.MeshDraw;
import cn.donting.javelin.core.render.pipeline.PipelineContext;
import cn.donting.javelin.core.render.pipeline.pass.RenderPass;
import cn.donting.javelin.rhi.CommandBuffer;
import cn.donting.javelin.rhi.DescriptorSet;
import cn.donting.javelin.rhi.DescriptorSetLayout;
import cn.donting.javelin.rhi.DescriptorUpdate;
import cn.donting.javelin.rhi.Device;
import cn.donting.javelin.rhi.GraphicsPipeline;
import cn.donting.javelin.rhi.RenderGraphBuilder;
import cn.donting.javelin.rhi.Texture;
import cn.donting.javelin.rhi.VertexLayout;
import cn.donting.javelin.rhi.data.RHIClearColor;
import cn.donting.javelin.rhi.data.RHIClearDepthStencil;
import cn.donting.javelin.rhi.data.RHILoadOp;
import cn.donting.javelin.rhi.data.RHIScissor;
import cn.donting.javelin.rhi.data.RHIViewport;
import cn.donting.javelin.rhi.desc.DescriptorSetLayoutDesc;
import cn.donting.javelin.rhi.desc.GraphicsPipelineDesc;
import cn.donting.javelin.rhi.desc.ShaderDesc;
import cn.donting.javelin.rhi.desc.TextureDesc;
import cn.donting.javelin.rhi.types.BlendFactor;
import cn.donting.javelin.rhi.types.BlendOp;
import cn.donting.javelin.rhi.types.CompareOp;
import cn.donting.javelin.rhi.types.CullMode;
import cn.donting.javelin.rhi.types.DescriptorType;
import cn.donting.javelin.rhi.types.DynamicState;
import cn.donting.javelin.rhi.types.Format;
import cn.donting.javelin.rhi.types.FrontFace;
import cn.donting.javelin.rhi.types.PolygonMode;
import cn.donting.javelin.rhi.types.SampleCount;
import cn.donting.javelin.rhi.types.ShaderStage;
import cn.donting.javelin.rhi.types.TextureUsage;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lumen Card Capture Pass（Engine_Lumen_Plan §9.4/U2，v0.16 P-H/P-I/P-J）。
 *
 * <p>覆盖制（ShadowPass 同构先例）：不消费材质 shader 的 Pass 声明，专设
 * {@code lumencapture.vert/.frag} 按 MaterialBlock 约定属性求值（P-H）。每帧把
 * {@link LumenSurfaceCache} 快照的各 card 用正交投影画进捕获图紧凑槽（P-I 四层
 * MRT + D32 暂存），逐 card {@code setViewport/setScissor} 切槽、per-card AABB
 * 粗筛（REND-21-B 同款）；atlas 落地由 copy compute 后续批次接（P-J 两步）。</p>
 */
public class CardCapturePass implements RenderPass {

    private static final Logger log = LoggerFactory.getLogger(CardCapturePass.class);

    /** 内置捕获着色器 loadAsset 路径（builtin-asset-core 释放到 .javelin/assets 后的相对路径） */
    private static final String VERT_SHADER_PATH = "core/lumen/lumencapture.vert";
    private static final String FRAG_SHADER_PATH = "core/lumen/lumencapture.frag";

    /** push 布局（CardCapturePass 专属 240B）：captureViewProj@0 + model@64 + 材质常量与
     * card 参数（std430 实际偏移见 lumencapture.vert 头注——vec3 触发 16B 对齐，块 240B） */
    static final int CAPTURE_PUSH_SIZE = 240;

    /** 捕获图四层 + 深度格式（P-I；MRT location 0/1/2/3 与 fs 输出同序） */
    private static final List<Format> COLOR_FORMATS = List.of(
            Format.R8G8B8A8_UNORM,      // albedo（a = 不透明度）
            Format.R8G8_SNORM,          // normal（card 局部 xy）
            Format.R11G11B10_UFLOAT,    // emissive
            Format.R16_SFLOAT);         // depth（线性归一）

    /** 捕获图边长（texel；紧凑槽上限 16×16 槽阵、槽 ≤128——PAGES_PER_FRAME=300 上限两批画完） */
    private static final int CAPTURE_SIZE = 2048;

    /** 每帧捕获图批次上限（一批 = 16×16 槽阵；两批覆盖 300 页预算 + 12.5% 重捕余量） */
    private static final int MAX_BATCHES = 2;
    private static final int SLOTS_PER_BATCH = 16 * 16;

    private final Device device;
    private final AssetManager assetManager;
    private final RenderingSystem renderingSystem;
    private final LumenSurfaceCache cache;
    /** 物理 atlas（P-J 第二步落地面；null = 调用方未接 copy 链） */
    private SurfaceAtlas atlas;
    private final byte[] vertSpv;
    private final byte[] fragSpv;

    /** 捕获图（每帧复用暂存；四层 + D32，整图 CLEAR——P-J 多区域清屏由整图化简） */
    private Texture captureAlbedo;
    private Texture captureNormal;
    private Texture captureEmissive;
    private Texture captureDepthColor;
    private Texture captureDepthStencil;

    /** 覆盖制 PSO 缓存（key = layoutIdentity:topology，与材质无关） */
    private final Map<String, GraphicsPipeline> pipelines = new HashMap<>();
    /** set0 布局（binding0 = 材质 _MainTex，ShadowPass 同构） */
    private final DescriptorSetLayoutDesc setDesc = new DescriptorSetLayoutDesc(List.of(
            new DescriptorSetLayoutDesc.Binding(0, DescriptorType.COMBINED_IMAGE_SAMPLER, 1,
                    ShaderStage.FRAGMENT)));
    private DescriptorSetLayout setLayout;
    /** 每材质 albedo 集（贴图版本/shader 变即重建，旧集两帧退役——ShadowPass.AlphaBinding 同构） */
    private final Map<Material, AlbedoBinding> albedoBindings = new IdentityHashMap<>();
    private DescriptorSet whiteSet;

    /** 每帧复用的 push 打包缓冲（引擎线程串行录制，非共享） */
    private final ByteBuffer pushData = ByteBuffer.allocateDirect(CAPTURE_PUSH_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN);
    private final Matrix4f captureProj = new Matrix4f();
    private final Matrix4f modelTmp = new Matrix4f();
    private final Aabb worldBox = new Aabb();
    private final Aabb cardBox = new Aabb();
    private final Vector3f cardMin = new Vector3f();
    private final Vector3f axisU = new Vector3f();
    private final Vector3f axisN = new Vector3f();
    private final Vector3f axisV = new Vector3f();
    private final float[] captureViewProjArr = new float[16];
    private final float[] worldArr = new float[16];
    private final Vector3f eye = new Vector3f();
    private final Vector3f center = new Vector3f();

    /** 本帧捕获条目（addToGraph 期从 cache 快照展开；mesh/card/槽 + 材质常量预读） */
    private final List<CardEntry> frameEntries = new ArrayList<>();
    private boolean captureLogged;

    /** 单 card 捕获条目（addToGraph 期装配，回调期只消费） */
    private static final class CardEntry {
        RenderObject ro;
        MeshCard card;
        SurfacePageAllocator.Slot slot;
        int slotX;
        int slotY;
    }

    @Override
    public String name() {
        return "LumenCapture";
    }

    /** 覆盖制（无消费的材质 Pass 名；与用户 shader 自定义 Pass 名无消费关系） */
    @Override
    public String shaderPassName() {
        return "LumenCapture";
    }

    /**
     * @param device            RHI 设备（PSO/捕获图创建）
     * @param assetManager      资产管理器（装载内置 lumencapture.vert/.frag 产物）
     * @param renderingSystem   渲染系统（材质常量/贴图解析、retireResource）
     * @param cache             装载调度器（每帧快照来源）
     */
    public CardCapturePass(Device device, AssetManager assetManager,
                           RenderingSystem renderingSystem, LumenSurfaceCache cache) {
        this.device = device;
        this.assetManager = assetManager;
        this.renderingSystem = renderingSystem;
        this.cache = cache;
        if (CAPTURE_PUSH_SIZE > device.maxPushConstantsSize()) {
            throw new IllegalStateException("捕获 Pass push 需 " + CAPTURE_PUSH_SIZE
                    + "B，设备上限仅 " + device.maxPushConstantsSize() + "B");
        }
        this.vertSpv = loadSpv(assetManager, VERT_SHADER_PATH, "lumencapture.vert");
        this.fragSpv = loadSpv(assetManager, FRAG_SHADER_PATH, "lumencapture.frag");
    }

    /**
     * 接物理 atlas（P-J 第二步；组装根调用）。接上后本 Pass 在捕获 graphics Pass 之后
     * 自动追加 copy compute Pass（四层逐槽直通写进 atlas）。
     */
    public void bindAtlas(SurfaceAtlas atlas) {
        this.atlas = atlas;
    }

    /** 捕获图四层（atlas copy 读侧；测试/直显消费） */
    Texture[] captureLayers() {
        ensureCaptureTargets();
        return new Texture[]{captureAlbedo, captureNormal, captureEmissive, captureDepthColor};
    }

    @Override
    public void addToGraph(RenderGraphBuilder graph, PipelineContext ctx) {
        // 场景级数据面：只挂首个视口（主视图）——多视口重复捕获无意义
        if (!ctx.view().name().equals(ctx.frame().views().get(0).name())) {
            return;
        }
        ensureCaptureTargets();
        // 本帧捕获快照 → 条目展开（card 参数/材质常量此期预读，回调期零解析）
        buildFrameEntries(ctx);
        // PSO 颜色格式按 Pass 名登记（四张 MRT）——图构建期先于回调执行
        renderingSystem.registerPassColorFormats(shaderPassName(), COLOR_FORMATS);
        if (frameEntries.isEmpty()) {
            return;   // 无请求不进图（捕获图不声明 = 零开销；首帧装载在下帧起捕）
        }
        graph.addGraphicsPass("LumenCapture", pass -> {
            pass.addColorOutput(captureAlbedo, RHILoadOp.CLEAR, CLEAR_ALBEDO);
            pass.addColorOutput(captureNormal, RHILoadOp.CLEAR, CLEAR_NORMAL);
            pass.addColorOutput(captureEmissive, RHILoadOp.CLEAR, CLEAR_EMISSIVE);
            pass.addColorOutput(captureDepthColor, RHILoadOp.CLEAR, CLEAR_DEPTH);
            pass.addDepthOutput(captureDepthStencil, RHILoadOp.CLEAR,
                    new RHIClearDepthStencil(1.0f, 0));
            pass.setViewport(new RHIViewport(0.0f, 0.0f, CAPTURE_SIZE, CAPTURE_SIZE, 0.0f, 1.0f));
            pass.setScissor(new RHIScissor(0, 0, CAPTURE_SIZE, CAPTURE_SIZE));
            pass.setRenderCallback(cmd -> {
                if (!captureLogged) {
                    captureLogged = true;
                    log.info("首帧 Lumen 捕获回调: 条目={}（capture 图 {}²，四层 MRT+D32）",
                            frameEntries.size(), CAPTURE_SIZE);
                }
                // 逐条目切槽绘制（槽 = 捕获图 128-texel 格；槽内 = card 正交投影）
                for (CardEntry e : frameEntries) {
                    drawCard(cmd, e);
                }
            });
        });
        // P-J 第二步：捕获图 → 物理 atlas 逐槽 copy（四层各一 compute Pass；atlas 未接则跳过）
        if (atlas != null) {
            atlas.addCopyPass("LumenCapture", graph, captureLayers(), copyEntries());
        }
    }

    /** 本帧 copy 槽表（src = 捕获图槽位；dst = atlas 页内矩形，Slot 同源） */
    private List<float[]> copyEntries() {
        List<float[]> slots = new ArrayList<>(frameEntries.size());
        for (CardEntry e : frameEntries) {
            int res = e.card.getResolution();
            slots.add(new float[]{e.slotX, e.slotY,
                    e.slot.pixelX(atlasPagesPerSide()), e.slot.pixelY(atlasPagesPerSide()),
                    res, res});
        }
        return slots;
    }

    /** atlas 页阵每边页数（Slot.pixelX 同源；atlas.size / PAGE_SIZE） */
    private int atlasPagesPerSide() {
        return atlas != null ? atlas.size() / SurfacePageAllocator.PAGE_SIZE : 1;
    }

    /** 捕获图清屏值：albedo 黑 / normal +Y（card 局部 ny）/ emissive 黑 / depth 1（远） */
    private static final RHIClearColor CLEAR_ALBEDO = new RHIClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    private static final RHIClearColor CLEAR_NORMAL = new RHIClearColor(0.0f, 1.0f, 0.0f, 0.0f);
    private static final RHIClearColor CLEAR_EMISSIVE = new RHIClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    private static final RHIClearColor CLEAR_DEPTH = new RHIClearColor(1.0f, 0.0f, 0.0f, 1.0f);

    // ═══ 帧条目展开（图构建期；材质常量/card 参数预读，回调期零解析） ═══

    /**
     * 本帧捕获快照展开：{@code cache.buildFrame()} 请求 → 主视口 RenderObject 按 mesh
     * 对上（多材质子网格取首个持有该 mesh 的对象——捕获按 mesh 级取材质，多子网格
     * 材质差异为已知边界与 BLAS 代理表同口径）→ 槽 = 捕获图紧凑格（128-texel 槽阵）。
     * 请求的 mesh 不在视口（未装载/不可见）→ 跳过并 warn（正常域缺失态，红线 15 日志显性）。
     */
    /** 本帧粗筛候选（buildFrameEntries 期装配；主视口不透明 + Unlit） */
    private final List<RenderObject> candidates = new ArrayList<>();

    /** 帧条目展开：本帧捕获快照 → 条目（owner/card/槽位）+ 粗筛候选（主视口不透明 + Unlit） */
    private void buildFrameEntries(PipelineContext ctx) {
        frameEntries.clear();
        candidates.clear();
        List<LumenSurfaceCache.CaptureRequest> requests = cache.buildFrame();
        if (requests.isEmpty()) {
            return;
        }
        RenderView view = ctx.frame().views().get(0);
        Map<String, RenderObject> meshOwners = new HashMap<>();
        for (RenderObject ro : view.list().opaque()) {
            candidates.add(ro);
            meshOwners.putIfAbsent(ro.mesh().getGuid(), ro);
        }
        for (RenderObject ro : view.list().unlitOpaque()) {
            candidates.add(ro);
            meshOwners.putIfAbsent(ro.mesh().getGuid(), ro);
        }
        int slotIndex = 0;
        for (LumenSurfaceCache.CaptureRequest req : requests) {
            RenderObject owner = meshOwners.get(req.meshGuid);
            if (owner == null) {
                log.warn("Lumen 捕获请求的 mesh 不在本视口: {} card#{}（跳过本帧；"
                        + "mesh 卸载/未装载时该 card 走 hit lighting 回退）",
                        req.meshGuid, req.cardIndex);
                continue;
            }
            List<MeshCard> cards = owner.mesh().cards();
            MeshCard card = req.cardIndex < cards.size() ? cards.get(req.cardIndex) : null;
            if (card == null) {
                continue;
            }
            if (slotIndex >= MAX_BATCHES * SLOTS_PER_BATCH) {
                log.warn("Lumen 捕获图槽位超限: 请求已截断于 {} 槽（预算 {} 页 + 重捕溢出）",
                        MAX_BATCHES * SLOTS_PER_BATCH, LumenSurfaceCache.PAGES_PER_FRAME);
                break;
            }
            CardEntry e = new CardEntry();
            e.ro = owner;
            e.card = card;
            e.slot = req.slot;
            e.slotX = (slotIndex % 16) * SurfacePageAllocator.PAGE_SIZE;
            e.slotY = (slotIndex / 16) * SurfacePageAllocator.PAGE_SIZE;
            slotIndex++;
            frameEntries.add(e);
        }
    }

    // ═══ 逐 card 绘制 ═══

    /** 单 card：视口/scissor 切捕获图槽 → 物体粗筛 → 正交投影 → draw（槽内一次性画完） */
    private void drawCard(CommandBuffer cmd, CardEntry e) {
        int res = e.card.getResolution();
        cmd.setViewport(new RHIViewport(e.slotX, e.slotY, res, res, 0.0f, 1.0f));
        cmd.setScissor(new RHIScissor(e.slotX, e.slotY, res, res));
        // card 世界 OBB：card 四至本地盒经物体世界矩阵（MeshCard.min/max → Aabb）
        cardBox.set(cardMin.set(e.card.getMinX(), e.card.getMinY(), e.card.getMinZ()),
                axisU.set(e.card.getMaxX(), e.card.getMaxY(), e.card.getMaxZ()));
        cardBox.transform(e.ro.world(), worldBox);
        // 该 card 的正交投影（世界 → card 平面裁剪）：轴系 = card 轴经世界旋转
        buildCardFrame(e, worldBox);
        for (RenderObject ro : candidates) {
            if (!intersectsCard(ro, worldBox)) {
                continue;
            }
            drawObject(cmd, e, ro);
        }
    }

    /**
     * 粗筛（REND-21-B 同款语义）：候选网格世界盒与 card 世界 OBB 的 AABB 相交测试
     * （保守——OBB 精确测试不值当，粗筛多画漏不掉）。无包围盒（CPU 副本已释放）恒画。
     */
    private boolean intersectsCard(RenderObject ro, Aabb cardWorld) {
        Aabb local = ro.mesh().getBounds();
        if (local == null) {
            return true;
        }
        local.transform(ro.world(), worldBox);
        return worldBox.getMax().x >= cardWorld.getMin().x
                && worldBox.getMin().x <= cardWorld.getMax().x
                && worldBox.getMax().y >= cardWorld.getMin().y
                && worldBox.getMin().y <= cardWorld.getMax().y
                && worldBox.getMax().z >= cardWorld.getMin().z
                && worldBox.getMin().z <= cardWorld.getMax().z;
    }

    /** 单物体绘制：PSO（layout 缓存）→ set0 材质 albedo → push（投影/材质常量/card 参数）→ draw */
    private void drawObject(CommandBuffer cmd, CardEntry e, RenderObject ro) {
        Material material = ro.material();
        cmd.bindPipeline(pipelineFor(ro));
        cmd.bindDescriptorSet(0, albedoSetFor(material), 0, null);
        MeshDraw.bindBuffers(cmd, ro.mesh());
        packPush(e, ro, material);
        cmd.pushConstants(0, pushData);
        MeshDraw.drawIndexed(cmd, ro.mesh(), ro.submesh());
    }

    /**
     * card 正交投影构造（ShadowMath.buildSunViewProj 同式）：eye 沿法线轴置厚度外、
     * lookAt 朝 card 中心；正交半宽 = card 平面两轴跨度半 + margin，z 范围 = 厚度 ×2 + margin。
     * push 的 cardMin/axisU/axisV/axisScale 同源填装（fs 深度/法线局部化基准）。
     */
    private void buildCardFrame(CardEntry e, Aabb worldBox) {
        // 轴基：card 平面轴 axisU / 法线轴 axisN（本地单位向量经世界矩阵旋转——
        // transformDirection 吸收旋转与缩放（再归一），JOML 提轴坑同避口径）
        localAxis(e.card.getAxisU(), axisU);
        e.ro.world().transformDirection(axisU).normalize();
        localAxis(e.card.getAxis(), axisN);
        if (e.card.isFrontSide()) {
            axisN.negate();
        }
        e.ro.world().transformDirection(axisN).normalize();
        axisV.cross(axisN, axisU).normalize();
        // 中心 / eye：center = card 世界盒中心；eye = center - axisN ×（厚度半 + margin）
        worldBox.getMin().add(worldBox.getMax(), center).mul(0.5f);
        float depth = Math.max(e.card.getDepth(), 0.05f);
        float margin = 0.05f;
        float uSpan = spanAlong(worldBox, axisU) + 2.0f * margin;
        float vSpan = spanAlong(worldBox, axisV) + 2.0f * margin;
        eye.set(center).sub(eye.set(axisN).mul(depth * 0.5f + margin));
        captureProj.identity()
                .ortho(-uSpan * 0.5f, uSpan * 0.5f, -vSpan * 0.5f, vSpan * 0.5f,
                        0.0f, depth + 2.0f * margin, true)
                .lookAt(eye.x, eye.y, eye.z,
                        center.x, center.y, center.z, axisU.x, axisU.y, axisU.z);
        // push 的 card 参数：cardMin（深度基准，世界）= card 盒 min 角；
        // scale = 跨度与厚度的倒数（fs 按乘法归一，shader 块注释同源）
        cardMin.set(worldBox.getMin());
        pushAxisUScale[0] = 1.0f / uSpan;
        pushAxisUScale[1] = 1.0f / vSpan;
        pushAxisUScale[2] = 1.0f / depth;
        pushAxisUScale[3] = 0.0f;
    }

    /** 本地轴向单位向量（axis 下标 → 基向量；MeshCardBuilder 轴口径） */
    private static Vector3f localAxis(int axis, Vector3f out) {
        return switch (axis) {
            case 0 -> out.set(1.0f, 0.0f, 0.0f);
            case 1 -> out.set(0.0f, 1.0f, 0.0f);
            default -> out.set(0.0f, 0.0f, 1.0f);
        };
    }

    /** 世界盒沿某轴向的投影跨度（min/max 与轴向的内积差） */
    private static float spanAlong(Aabb box, Vector3f axis) {
        float min = Float.MAX_VALUE;
        float max = -Float.MAX_VALUE;
        for (int corner = 0; corner < 8; corner++) {
            float x = (corner & 1) != 0 ? box.getMax().x : box.getMin().x;
            float y = (corner & 2) != 0 ? box.getMax().y : box.getMin().y;
            float z = (corner & 4) != 0 ? box.getMax().z : box.getMin().z;
            float d = x * axis.x + y * axis.y + z * axis.z;
            min = Math.min(min, d);
            max = Math.max(max, d);
        }
        return max - min;
    }

    /** push 打包（240B）：captureViewProj + model + 材质常量 + card 参数（fs 头注同源） */
    private void packPush(CardEntry e, RenderObject ro, Material material) {
        captureProj.get(captureViewProjArr);
        ro.world().get(worldArr);
        pushData.clear();
        for (float v : captureViewProjArr) {
            pushData.putFloat(v);
        }
        for (float v : worldArr) {
            pushData.putFloat(v);
        }
        // 材质常量（P-H 约定属性；缺声明走缺省——capture 无材质异常态，正常域缺失不弹）
        float[] color = colorOf(material);
        float[] emissive = emissiveOf(material);
        float cutoff = renderingSystem.alphaCutoff(material);
        for (float v : color) {
            pushData.putFloat(v);
        }
        for (float v : emissive) {
            pushData.putFloat(v);
        }
        pushData.putFloat(cutoff);
        // vec3 触发 std430 16B 对齐：cutoff 后垫 12B 到 cardMin@176（SPIR-V 实际偏移）
        pushData.putFloat(0.0f);
        pushData.putFloat(0.0f);
        pushData.putFloat(0.0f);
        // cardMin@176(12B+4 垫) + axisN→cardAxisV@192(16B) + axisU→cardAxisU@208(16B)
        // + axisScale@224(16B)
        pushData.putFloat(cardMin.x);
        pushData.putFloat(cardMin.y);
        pushData.putFloat(cardMin.z);
        pushData.putFloat(0.0f);
        putAxis(axisN);
        putAxis(axisU);
        for (float v : pushAxisUScale) {
            pushData.putFloat(v);
        }
        pushData.position(0);
        pushData.limit(CAPTURE_PUSH_SIZE);
    }

    private void putAxis(Vector3f axis) {
        pushData.putFloat(axis.x);
        pushData.putFloat(axis.y);
        pushData.putFloat(axis.z);
        pushData.putFloat(0.0f);
    }

    /** 材质 _Color（无声明 = 白；P-H 约定属性缺省口径） */
    private float[] colorOf(Material material) {
        return constOf(material, "_Color", new float[]{1.0f, 1.0f, 1.0f, 1.0f});
    }

    /** 材质自发光预乘 _EmissiveColor.rgb × _EmissiveIntensity（无声明 = 0） */
    private float[] emissiveOf(Material material) {
        float[] none = {0.0f, 0.0f, 0.0f, 1.0f};
        if (material == null || material.getShader() == null) {
            return none;
        }
        if (material.getShader().findProperty("_EmissiveColor") == null) {
            return none;
        }
        material.fillMissingDefaults();
        float[] c = material.getColor("_EmissiveColor");
        float intensity = material.getShader().findProperty("_EmissiveIntensity") != null
                ? material.getFloat("_EmissiveIntensity") : 1.0f;
        return new float[]{c[0] * intensity, c[1] * intensity, c[2] * intensity, 1.0f};
    }

    /** 约定属性读取（缺声明/缺值走缺省；fillMissingDefaults 后取） */
    private float[] constOf(Material material, String name, float[] fallback) {
        if (material == null || material.getShader() == null
                || material.getShader().findProperty(name) == null) {
            return fallback;
        }
        material.fillMissingDefaults();
        return material.getColor(name);
    }

    /** buildCardFrame 期暂存的 axisU/V 跨度倒数与厚度倒数（packPush 消费） */
    private float[] pushAxisUScale = new float[4];

    // ═══ 资源面：捕获图 / PSO / albedo 集 / 装载 ═══

    /** 捕获图懒建（四层 + D32 暂存；每帧复用，close 释放） */
    private void ensureCaptureTargets() {
        if (captureAlbedo != null) {
            return;
        }
        captureAlbedo = device.createTexture(colorDesc(Format.R8G8B8A8_UNORM), null);
        captureNormal = device.createTexture(colorDesc(Format.R8G8_SNORM), null);
        captureEmissive = device.createTexture(colorDesc(Format.R11G11B10_UFLOAT), null);
        captureDepthColor = device.createTexture(colorDesc(Format.R16_SFLOAT), null);
        captureDepthStencil = device.createTexture(
                TextureDesc.depth2D(Format.D32_SFLOAT, CAPTURE_SIZE, CAPTURE_SIZE,
                        Set.of(TextureUsage.DEPTH_STENCIL_ATTACHMENT)), null);
        log.info("Lumen 捕获图创建: {}² × 四层 + D32 暂存（P-J 两步：捕获图每帧复用）",
                CAPTURE_SIZE);
    }

    private TextureDesc colorDesc(Format format) {
        return TextureDesc.texture2D(format, CAPTURE_SIZE, CAPTURE_SIZE,
                // 捕获图既要当颜色附件画进（COLOR_ATTACHMENT）也要被 copy Pass 采样读
                // （SAMPLED，SurfaceAtlas.setFor binding0）——漏 SAMPLED 则 VVL 00337/01211
                Set.of(TextureUsage.COLOR_ATTACHMENT, TextureUsage.SAMPLED));
    }

    /** PSO 缓存（key = layoutIdentity:topology；Cull None 双面——card 两侧都要捕） */
    private GraphicsPipeline pipelineFor(RenderObject ro) {
        String key = System.identityHashCode(ro.mesh().layout()) + ":"
                + ro.mesh().getTopology();
        GraphicsPipeline cached = pipelines.get(key);
        if (cached != null) {
            return cached;
        }
        GraphicsPipelineDesc desc = new GraphicsPipelineDesc(
                new ShaderDesc(ShaderStage.VERTEX, vertSpv),
                new ShaderDesc(ShaderStage.FRAGMENT, fragSpv),
                ro.mesh().layout(),
                ro.mesh().getTopology(),
                CullMode.NONE,
                FrontFace.COUNTER_CLOCKWISE,
                PolygonMode.FILL,
                1.0f,
                true, true, CompareOp.LESS,
                false, BlendFactor.ONE, BlendFactor.ZERO, BlendOp.ADD,
                BlendFactor.ONE, BlendFactor.ZERO, BlendOp.ADD,
                null,
                COLOR_FORMATS, Format.D32_SFLOAT,
                List.of(setDesc),
                CAPTURE_PUSH_SIZE,
                Set.of(DynamicState.VIEWPORT, DynamicState.SCISSOR),
                SampleCount.COUNT_1,
                false, 0.0f, 0.0f);
        GraphicsPipeline created = device.createGraphicsPipeline(desc);
        pipelines.put(key, created);
        log.info("Lumen 捕获 PSO created: layout={} topology={}",
                ro.mesh().layout(), ro.mesh().getTopology());
        return created;
    }

    /** 每材质 albedo 集（binding0 = _MainTex GPU 纹理；贴图版本/shader 变即重建两帧退役） */
    private DescriptorSet albedoSetFor(Material material) {
        int revision = material == null ? -1 : material.getTextureRevision();
        Shader shader = material == null ? null : material.getShader();
        AlbedoBinding existing = material == null ? null : albedoBindings.get(material);
        if (existing != null && existing.revision == revision && existing.shader == shader) {
            return existing.set;
        }
        if (setLayout == null) {
            setLayout = device.createDescriptorSetLayout(setDesc);
        }
        if (existing != null) {
            DescriptorSet retired = existing.set;
            renderingSystem.retireResource(retired::dispose);
        }
        DescriptorSet set = device.createDescriptorSet(setLayout);
        set.update(DescriptorUpdate.sampledTexture(0,
                renderingSystem.shadowAlbedoTexture(material),
                renderingSystem.shadowAlbedoSampler(material)));
        if (material != null) {
            albedoBindings.put(material, new AlbedoBinding(set, revision, shader));
        }
        return set;
    }

    /** 无贴图材质共用白图集（albedo 常量路径） */
    private DescriptorSet whiteSet() {
        if (whiteSet != null) {
            return whiteSet;
        }
        if (setLayout == null) {
            setLayout = device.createDescriptorSetLayout(setDesc);
        }
        whiteSet = device.createDescriptorSet(setLayout);
        whiteSet.update(DescriptorUpdate.sampledTexture(0,
                renderingSystem.shadowAlbedoTexture(null),
                renderingSystem.shadowAlbedoSampler(null)));
        return whiteSet;
    }

    /** albedo 集缓存项（ShadowPass.AlphaBinding 同构） */
    private static final class AlbedoBinding {
        final DescriptorSet set;
        final int revision;
        final Shader shader;

        AlbedoBinding(DescriptorSet set, int revision, Shader shader) {
            this.set = set;
            this.revision = revision;
            this.shader = shader;
        }
    }

    /**
     * 装载内置 SPIR-V 着色器资产（红线 15——缺失/坏产物显性报错不静默兜底）。
     */
    private static byte[] loadSpv(AssetManager assetManager, String path, String label) {
        SpvShader spv = assetManager.loadAsset(path, SpvShader.class);
        if (spv == null) {
            throw new IllegalStateException("Lumen 捕获着色器资产未找到: " + path
                    + "（内置资产应随引擎启动释放进 .javelin/assets 并经导入链编译——"
                    + "检查 builtin-asset-core/lumen/" + label + " 与伴生 .meta）");
        }
        if (!spv.isValid()) {
            throw new IllegalStateException("Lumen 捕获着色器为坏产物（编译失败 stub）: "
                    + path + "——请 reimport 修复");
        }
        return spv.getSpvData();
    }

    /** 释放 PSO/描述符集/捕获图（须 device waitIdle 后） */
    public void close() {
        pipelines.values().forEach(GraphicsPipeline::dispose);
        pipelines.clear();
        albedoBindings.values().forEach(binding -> binding.set.dispose());
        albedoBindings.clear();
        if (whiteSet != null) {
            whiteSet.dispose();
            whiteSet = null;
        }
        if (setLayout != null) {
            setLayout.dispose();
            setLayout = null;
        }
        if (captureAlbedo != null) {
            captureAlbedo.dispose();
            captureNormal.dispose();
            captureEmissive.dispose();
            captureDepthColor.dispose();
            captureDepthStencil.dispose();
            captureAlbedo = null;
        }
    }
}
