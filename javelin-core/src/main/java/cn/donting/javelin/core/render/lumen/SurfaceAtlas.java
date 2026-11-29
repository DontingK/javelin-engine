package cn.donting.javelin.core.render.lumen;

import cn.donting.javelin.core.assets.AssetManager;
import cn.donting.javelin.core.render.RenderingSystem;
import cn.donting.javelin.core.render.compute.ComputeShader;
import cn.donting.javelin.rhi.Buffer;
import cn.donting.javelin.rhi.ComputePipeline;
import cn.donting.javelin.rhi.DescriptorSet;
import cn.donting.javelin.rhi.DescriptorSetLayout;
import cn.donting.javelin.rhi.DescriptorUpdate;
import cn.donting.javelin.rhi.Device;
import cn.donting.javelin.rhi.RenderGraphBuilder;
import cn.donting.javelin.rhi.Texture;
import cn.donting.javelin.rhi.desc.BufferDesc;
import cn.donting.javelin.rhi.desc.ComputePipelineDesc;
import cn.donting.javelin.rhi.desc.DescriptorSetLayoutDesc;
import cn.donting.javelin.rhi.desc.MemoryPreference;
import cn.donting.javelin.rhi.desc.ShaderDesc;
import cn.donting.javelin.rhi.desc.TextureDesc;
import cn.donting.javelin.rhi.types.BufferUsage;
import cn.donting.javelin.rhi.types.DescriptorType;
import cn.donting.javelin.rhi.types.Format;
import cn.donting.javelin.rhi.types.SampleCount;
import cn.donting.javelin.rhi.types.ShaderStage;
import cn.donting.javelin.rhi.types.TextureType;
import cn.donting.javelin.rhi.types.TextureUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lumen 物理 atlas（Engine_Lumen_Plan §9.4/U2，P-I/P-J）：四层持久纹理
 * （albedo/normal/emissive/depth，`LumenSurfaceCache` 页槽的落地面）+
 * 捕获图 → atlas 逐槽 copy 执行器（{@code lumencopy.compute}）。
 *
 * <p>atlas **永不作渲染目标**（P-J 两步）：写入只经 compute storage（槽矩形 1:1 直通），
 * 布局恒 STORAGE/SAMPLED——持久图布局稳定、多区域清屏需求由捕获图整图 CLEAR 化解。
 * 层纹理按（图身份+层）建段描述符集缓存（MipDownsampler 同构）。</p>
 */
public final class SurfaceAtlas {

    private static final Logger log = LoggerFactory.getLogger(SurfaceAtlas.class);

    private static final String COPY_SHADER = "core/lumen/lumencopy.compute";
    private static final int WORKGROUP = 8;
    /** 槽表容量（槽；8 float/槽 = 32B——SSBO hostVisible 暂存，覆盖页预算 + 重捕余量） */
    private static final int SLOT_CAPACITY = 512;
    private static final int SLOT_BYTES = 32;

    /** 图层序（与捕获 MRT location 对齐） */
    public static final int LAYER_ALBEDO = 0;
    public static final int LAYER_NORMAL = 1;
    public static final int LAYER_EMISSIVE = 2;
    public static final int LAYER_DEPTH = 3;

    private final Device device;
    private final RenderingSystem renderingSystem;
    private final AssetManager assetManager;
    private final int atlasSize;

    /** 四层 atlas 纹理（创建期定死；P-F 页永不换代、atlas 常驻不重建） */
    private final Texture[] layers = new Texture[4];
    /** 每层段描述符集（捕获图采样 + 本层 storage 写） */
    private final Map<Integer, DescriptorSet> layerSets = new HashMap<>();
    private ComputePipeline copyPipeline;
    private DescriptorSetLayoutDesc setDesc;
    private DescriptorSetLayout setLayout;
    private boolean assetsWarned;
    /** 槽表 SSBO（hostVisible 暂存；addCopyPass 前重写——RayTracingScene 代理表同款路径） */
    private Buffer slotBuffer;
    private ByteBuffer slotPack;
    /** push 区间（槽基/槽数，16B；z/w 垫片）打包缓冲 */
    private final ByteBuffer rangePush = ByteBuffer.allocateDirect(16)
            .order(ByteOrder.LITTLE_ENDIAN);
    /** dispatch 网格暂存（[0]=槽内最大组数 [1]=槽数；packSlotTable 后有效） */
    private final int[] slotGridTmp = new int[2];

    public SurfaceAtlas(Device device, RenderingSystem renderingSystem,
                        AssetManager assetManager, int atlasSize) {
        this.device = device;
        this.renderingSystem = renderingSystem;
        this.assetManager = assetManager;
        this.atlasSize = atlasSize;
    }

    /** atlas 边长（texel；页阵 = atlasSize / PAGE_SIZE 方阵） */
    public int size() {
        return atlasSize;
    }

    /** 层纹理（U4 采样侧/直显消费；null = 未创建——ensureLayers 后非空） */
    public Texture layer(int layerIndex) {
        ensureLayers();
        return layers[layerIndex];
    }

    /** 就绪判定（copy 着色器缺失/坏产物时 false，调用方 copy 链不进图） */
    public boolean ready() {
        ensureLayers();
        return ensurePipeline();
    }

    /**
     * 追加本帧 copy Pass：捕获图四层各一 compute dispatch，逐槽 1:1 直通写进
     * atlas 层（P-J 第二步）。槽表 = {@code entries}（src/dst 矩形对，texel 单位）。
     *
     * <p>槽表 hostVisible SSBO 逐帧重写（RayTracingScene 代理表同款路径）；
     * dispatch 网格 = (槽内最大组数, 槽数)——WorkGroupID.y = 槽序、x = 槽内组序
     * （一组 = 8×8 texel），见 lumencopy.compute 头注。</p>
     *
     * @param graphName 帧图内唯一前缀
     * @param captureLayers 捕获图四层（读侧）
     * @param entries 槽表（每项 = srcX/srcY/dstX/dstY/w/h；帧内不变）
     */
    public void addCopyPass(String graphName, RenderGraphBuilder graph, Texture[] captureLayers,
                            List<float[]> entries) {
        if (!ready() || entries.isEmpty()) {
            return;
        }
        packSlotTable(entries);
        int[] grid = slotGridTmp;
        for (int layer = 0; layer < 4; layer++) {
            final int li = layer;
            graph.addComputePass(graphName + ":Copy" + layer, pass -> {
                pass.setPipeline(copyPipeline);
                // 布局声明：捕获图采样读 + atlas 层 storage 写 + 槽表读（依赖自动屏障）
                pass.addTextureRead(captureLayers[li]);
                pass.addTextureStorageWrite(layers[li]);
                pass.addBufferRead(slotBuffer);
                pass.setRenderCallback(cmd -> {
                    cmd.bindPipeline(copyPipeline);
                    cmd.bindDescriptorSet(0, setFor(li, captureLayers[li]), 0, null);
                    rangePush.clear();
                    rangePush.putInt(0).putInt(entries.size())
                            .putInt(0).putInt(0);   // z/w 垫片（网格走 dispatch 参数）
                    rangePush.position(0);
                    cmd.pushConstants(0, rangePush);
                    cmd.dispatch(grid[0], grid[1], 1);
                });
            });
        }
    }

    /** 释放（须 device waitIdle 后） */
    public void close() {
        layerSets.values().forEach(DescriptorSet::dispose);
        layerSets.clear();
        for (int i = 0; i < layers.length; i++) {
            if (layers[i] != null) {
                layers[i].dispose();
                layers[i] = null;
            }
        }
        if (setLayout != null) {
            setLayout.dispose();
            setLayout = null;
        }
        if (copyPipeline != null) {
            copyPipeline.dispose();
            copyPipeline = null;
        }
    }

    /** 四层 atlas 懒建（mip 链 P-A=B：albedo/emissive 带 mip 供 U4 锥选级；normal/depth 单 mip） */
    private void ensureLayers() {
        if (layers[0] != null) {
            return;
        }
        Format[] formats = {Format.R8G8B8A8_UNORM, Format.R8G8_SNORM,
                Format.R11G11B10_UFLOAT, Format.R16_SFLOAT};
        for (int i = 0; i < 4; i++) {
            int mips = i == LAYER_ALBEDO || i == LAYER_EMISSIVE
                    ? mipLevels(atlasSize) : 1;
            layers[i] = device.createTexture(new TextureDesc(TextureType.TYPE_2D,
                    formats[i], atlasSize, atlasSize, 1, mips, 1,
                    SampleCount.COUNT_1,
                    Set.of(TextureUsage.SAMPLED, TextureUsage.STORAGE),
                    MemoryPreference.deviceLocal()), null);
        }
        log.info("Lumen 物理 atlas 创建: {}² × 四层（albedo/emissive 带 mip {} 级，normal/depth 单 mip）",
                atlasSize, mipLevels(atlasSize));
    }

    private static int mipLevels(int size) {
        int levels = 1;
        while (size > 1) {
            size >>= 1;
            levels++;
        }
        return levels;
    }

    private boolean ensurePipeline() {
        if (copyPipeline != null) {
            return true;
        }
        if (assetManager == null) {
            return false;
        }
        ComputeShader shader = assetManager.loadAsset(COPY_SHADER, ComputeShader.class);
        if (shader == null || !shader.isValid()) {
            if (!assetsWarned) {
                assetsWarned = true;
                log.error("Lumen copy 着色器缺失或无效: {}（copy 链不进图——atlas 不更新）",
                        COPY_SHADER);
            }
            return false;
        }
        setDesc = new DescriptorSetLayoutDesc(List.of(
                new DescriptorSetLayoutDesc.Binding(0, DescriptorType.COMBINED_IMAGE_SAMPLER, 1,
                        ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(1, DescriptorType.STORAGE_IMAGE, 1,
                        ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(2, DescriptorType.STORAGE_BUFFER, 1,
                        ShaderStage.COMPUTE)));
        setLayout = device.createDescriptorSetLayout(setDesc);
        copyPipeline = device.createComputePipeline(new ComputePipelineDesc(
                new ShaderDesc(ShaderStage.COMPUTE, shader.getSpirv()), List.of(setDesc), 16));
        ensureSlotBuffer();
        log.info("Lumen copy Pass 就绪: {}（逐槽直通，槽表 SSBO {} 槽）", COPY_SHADER, SLOT_CAPACITY);
        return true;
    }

    /** 每层段描述符集（缓存；捕获图换代即整组退役——close 后重建） */
    private DescriptorSet setFor(int layer, Texture capture) {
        int key = layer * 31 + System.identityHashCode(capture);
        DescriptorSet cached = layerSets.get(key);
        if (cached != null) {
            return cached;
        }
        if (setLayout == null) {
            setLayout = device.createDescriptorSetLayout(setDesc);
        }
        DescriptorSet created = device.createDescriptorSet(setLayout);
        created.update(DescriptorUpdate.sampledTexture(0, capture,
                        renderingSystem.gbufferSampler()),
                DescriptorUpdate.storageTexture(1, layers[layer]),
                DescriptorUpdate.storageBuffer(2, slotBuffer));
        layerSets.put(key, created);
        return created;
    }

    /** 槽表 SSBO 懒建（hostVisible coherent；容量定死不扩——超容量截断由调用方预算保证） */
    private void ensureSlotBuffer() {
        if (slotBuffer != null) {
            return;
        }
        slotBuffer = device.createBuffer(new BufferDesc(
                (long) SLOT_CAPACITY * SLOT_BYTES,
                Set.of(BufferUsage.STORAGE), MemoryPreference.hostVisibleCoherent()), null);
        slotPack = ByteBuffer.allocateDirect(SLOT_CAPACITY * SLOT_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
    }

    /**
     * 槽表重写（每帧 addCopyPass 前全量覆盖——hostVisible coherent 同帧写入即对 GPU 可见，
     * RayTracingScene 代理表同款）：每槽 8 float = (srcX, srcY, dstX, dstY, w, h, 0, 0)。
     * 同时算 dispatch 网格 = (maxGroups, 槽数)：槽内组数 = ceil(w/8)×ceil(h/8)
     * （一组 = 8×8 texel），maxGroups 取全槽最大——不足的槽多余组在着色器早退
     * （lumencopy.compute 头注同源）。
     */
    private void packSlotTable(List<float[]> entries) {
        ensureSlotBuffer();
        slotPack.clear();
        int maxGroups = 1;
        for (float[] e : entries) {
            for (int i = 0; i < 6; i++) {
                slotPack.putFloat(e[i]);
            }
            slotPack.putFloat(0.0f);
            slotPack.putFloat(0.0f);
            int groups = ceilDiv((int) e[4], WORKGROUP) * ceilDiv((int) e[5], WORKGROUP);
            maxGroups = Math.max(maxGroups, groups);
        }
        slotPack.flip();
        slotBuffer.update(0, slotPack);
        slotGridTmp[0] = maxGroups;
        slotGridTmp[1] = entries.size();
    }

    /** 上取整除法（槽内组数 = ceil(size/WORKGROUP)） */
    private static int ceilDiv(int size, int unit) {
        return (size + unit - 1) / unit;
    }
}
