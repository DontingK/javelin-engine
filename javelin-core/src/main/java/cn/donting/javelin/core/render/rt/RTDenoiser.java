package cn.donting.javelin.core.render.rt;

import cn.donting.javelin.core.assets.AssetManager;
import cn.donting.javelin.core.render.RenderingSystem;
import cn.donting.javelin.core.render.compute.ComputeShader;
import cn.donting.javelin.rhi.ComputePipeline;
import cn.donting.javelin.rhi.DescriptorSet;
import cn.donting.javelin.rhi.DescriptorSetLayout;
import cn.donting.javelin.rhi.types.DescriptorType;
import cn.donting.javelin.rhi.desc.DescriptorSetLayoutDesc;
import cn.donting.javelin.rhi.DescriptorUpdate;
import cn.donting.javelin.rhi.Device;
import cn.donting.javelin.rhi.RenderGraphBuilder;
import cn.donting.javelin.rhi.Texture;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 光追降噪共享执行器（P4-06 B8）：{@link RTGIPass} / {@link RTReflectPass} 共用的
 * 时域累积 + ATrous 链段（着色器 {@code core/rt/rtdenoise.compute}，push mode 分派）。
 *
 * <p>链形态（每视口）：raw → temporal（重投影累积，写新历史）→ atrous 步长 1（历史 →
 * scratch）→ atrous 步长 2（scratch → 最终图）。历史 ping-pong 两代由
 * {@link RenderingSystem#rtDenoiseHistFor} 持有；scratch 单张
 * {@link RenderingSystem#rtDenoiseScratchFor}。每段各占一个 RenderGraph compute Pass
 * （storage 写 → 采样读的布局转换与屏障由图执行器按声明自动插入，22.4 迁移纪律）。</p>
 *
 * <p>历史失效判据（直出当前帧、年龄归 1）：断帧 / 纹理换代（resize）/ prevViewProj 缺失
 * ——来源 {@code TaaHistory}。相机移动帧恢复累积（2026-11-28 第二次回摆）：「移动作废」
 * 会让转动帧直出 raw 闪烁；「移动混合」的拖影改由着色器侧 TAA 式 3×3 邻域钳制治理，
 * 另有 NaN/Inf 显式拦截兜底垃圾历史（未定义显存穿透比较判据、按 α 自我循环）。</p>
 */
public final class RTDenoiser {

    private static final Logger log = LoggerFactory.getLogger(RTDenoiser.class);

    private static final String SHADER = "core/rt/rtdenoise.compute";
    /** push：mat4 prevViewProj(64) + vec4 params + vec4 prevJitter = 96B */
    private static final int PUSH_BYTES = 64 + 16 + 16;
    private static final int WORKGROUP = 8;
    static final int MODE_TEMPORAL = 0;
    static final int MODE_ATROUS = 1;
    /** 1:1 纹素拷贝（RT 阴影链专用：temporal 输出直接拷回消费图，不走 ATrous） */
    static final int MODE_COPY = 2;
    /** 低分辨率辐照度缓存累积（GI 专用：时序状态只存在低分格子上） */
    static final int MODE_LOW_ACCUM = 3;
    /** 低分缓存双线性上采样回半分辨率消费图 */
    static final int MODE_LOW_UP = 4;

    /**
     * 排障旁路开关（2026-11-28）：{@code true} = 降噪链整段不进图，raw 直出（GI/反射图
     * 即最终图，temporal + atrous 全跳）。命令行 {@code --rtDenoiseBypass} 开启，逐项
     * 排查「乱反射/重影来自降噪链还是求交本身」用。
     */
    public static final boolean BYPASS = cn.donting.javelin.core.LaunchArgs
            .getBoolean("rtDenoiseBypass", false);

    /**
     * 排障开关（2026-11-28）：单独跳过 temporal 段（raw 直接进 ATrous），用于定位
     * 「低频残影来自时间累积还是空间平滑」。命令行 {@code --rtNoTemporal}。
     */
    static final boolean NO_TEMPORAL = cn.donting.javelin.core.LaunchArgs
            .getBoolean("rtNoTemporal", false);

    /**
     * 排障开关（2026-11-28）：单独跳过 ATrous 段（temporal 输出 1:1 拷回消费图），
     * 用于定位「模糊/渗漏来自空间平滑还是时间累积」。命令行 {@code --rtNoAtrous}。
     */
    static final boolean NO_ATROUS = cn.donting.javelin.core.LaunchArgs
            .getBoolean("rtNoAtrous", false);

    /**
     * 排障染色（2026-11-28）：{@code --rtDenoiseDebug} 时 temporal 的每个「不累积」出口
     * 输出状态色（越界=红 / 相机后方=蓝 / 历史无效=品红 / 位置不匹配=绿 / 垃圾历史=青 /
     * 背景=黄），正常累积像素保留原色。用一屏看出「哪一半在累积、另一半为什么被拒」。
     */
    static final boolean DEBUG_STATE = cn.donting.javelin.core.LaunchArgs
            .getBoolean("rtDenoiseDebug", false);

    /** temporal 段是否进图（旁路与单段开关的合流判定，调用方同读） */
    static boolean temporalEnabled() {
        return !BYPASS && !NO_TEMPORAL;
    }

    /** ATrous 段是否进图（旁路与单段开关的合流判定，调用方同读） */
    static boolean atrousEnabled() {
        return !BYPASS && !NO_ATROUS;
    }

    static {
        if (BYPASS) {
            log.warn("RT 降噪链旁路开启（--rtDenoiseBypass）：raw 直出，temporal/atrous 不进图");
        } else if (NO_TEMPORAL || NO_ATROUS) {
            log.warn("RT 降噪链分段排障：temporal={} atrous={}（--rtNoTemporal / --rtNoAtrous）",
                    temporalEnabled() ? "进图" : "跳过",
                    atrousEnabled() ? "进图" : "跳过");
        }
        if (DEBUG_STATE) {
            log.warn("RT 降噪染色开启（--rtDenoiseDebug）：temporal 强制进图、ATrous 跳过——"
                    + "画面应按拒绝原因染色（红=uv 越界 / 蓝=相机后方 / 品红=历史无效 / "
                    + "绿=位置不匹配 / 青=NaN / 黄=背景）。若画面仍是正常渲染，说明本参数"
                    + "未被这版代码读到（jar 或 .compute 产物不是最新的）");
        }
    }

    private final Device device;
    private final RenderingSystem renderingSystem;
    private final AssetManager assetManager;

    private ComputeShader shader;
    private DescriptorSetLayoutDesc setDesc;
    private DescriptorSetLayout setLayout;
    private ComputePipeline pipeline;
    private boolean assetsWarned;
    /** 段描述符集缓存：key = 段标识（passKey+mode），值按纹理身份换代重建 */
    private final Map<String, DescriptorSet> sets = new HashMap<>();
    private final Matrix4f identityMatrix = new Matrix4f();
    private final float[] matrixPack = new float[16];
    private final ByteBuffer push = ByteBuffer.allocateDirect(PUSH_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);

    public RTDenoiser(Device device, RenderingSystem renderingSystem, AssetManager assetManager) {
        this.device = device;
        this.renderingSystem = renderingSystem;
        this.assetManager = assetManager;
    }

    /** 就绪判定（着色器缺失/坏产物时 false，调用方整段降噪不进图、直出 raw） */
    boolean ready() {
        return ensurePipeline();
    }

    /**
     * temporal 段：raw + 上帧历史 → 新历史（重投影累积，年龄自适应 α）。
     *
     * @param passKey    段标识（调用方拼：视口名 + 用途），描述符集缓存键
     * @param graph      帧图（本段以独立 compute Pass 追加）
     * @param graphName  图内 Pass 名（唯一）
     * @param raw        本帧原始输出（采样读）
     * @param history    上帧历史（采样读；本段写出口为「另一代」历史）
     * @param worldPos   G-Buffer 世界位置（采样读，重投影与离散度判据）
     * @param prevViewProj 上帧未抖动 viewProj；null = 历史判无效（identity 占位）
     * @param historyValid 失效判据结果（false 时着色器直出当前帧）
     * @param prevJitter 上帧 TAA 抖动偏移（像素）：重投影落点须减掉它才对到上帧
     *                   历史像素网格——worldPos 取自抖动后 G-Buffer，不补偿会让
     *                   重投影点逐帧摆动、NEAREST 取到累积相位不同的邻纹素
     */
    void addTemporalPass(String passKey, RenderGraphBuilder graph, String graphName,
                         Texture raw, Texture history, Texture worldPos, Texture normal,
                         Matrix4f prevViewProj, boolean historyValid,
                         float prevJitterX, float prevJitterY, float minFeedback) {
        if (!ensurePipeline()) {
            return;
        }
        Texture histOut = otherGeneration(history, raw);
        graph.addComputePass(graphName, pass -> {
            pass.setPipeline(pipeline);
            pass.addTextureRead(raw);
            pass.addTextureRead(history);
            pass.addTextureRead(worldPos);
            pass.addTextureRead(normal);
            pass.addTextureStorageWrite(histOut);
            pass.setRenderCallback(cmd -> dispatchDenoise(cmd, passKey, MODE_TEMPORAL,
                    histOut, raw, history, worldPos, normal, prevViewProj, historyValid, 0,
                    0.0f, prevJitterX, prevJitterY, minFeedback));
        });
    }

    /**
     * 低分辨率辐照度缓存累积段（Lumen-lite screen-space radiance cache，2026-11-28）：半分辨率
     * raw → 低分缓存（与上帧低分缓存累积）。
     *
     * <p>这是 GI 唯一维护时间状态的地方：一格覆盖 16×16 全分辨率像素，相邻像素共享同一格
     * ⇒ 累积漂移在空间上同步，不会再拼成流动纹理（Vulkan_Pitfalls #63）。</p>
     *
     * @param raw        本帧半分辨率 GI 图（采样读）
     * @param lowOut     本帧低分缓存（storage 写；ping-pong 的另一代）
     * @param lowHistory 上帧低分缓存（采样读）
     */
    void addLowAccumPass(String passKey, RenderGraphBuilder graph, String graphName,
                         Texture raw, Texture lowOut, Texture lowHistory,
                         Texture worldPos, Texture normal, Matrix4f prevViewProj,
                         boolean historyValid, float prevJitterX, float prevJitterY,
                         float minFeedback) {
        if (!ensurePipeline()) {
            return;
        }
        graph.addComputePass(graphName, pass -> {
            pass.setPipeline(pipeline);
            pass.addTextureRead(raw);
            pass.addTextureRead(lowHistory);
            pass.addTextureRead(worldPos);
            pass.addTextureRead(normal);
            pass.addTextureStorageWrite(lowOut);
            pass.setRenderCallback(cmd -> dispatchDenoise(cmd, passKey, MODE_LOW_ACCUM,
                    lowOut, raw, lowHistory, worldPos, normal, prevViewProj, historyValid, 0,
                    0.0f, prevJitterX, prevJitterY, minFeedback));
        });
    }

    /**
     * 低分缓存 → 半分辨率消费图（双线性上采样，{@link RenderingSystem#rtgiSampler()} LINEAR）。
     * 插值让像素值由格值组合得到，像素之间不存在独立的时间状态。
     */
    void addLowUpsamplePass(String passKey, RenderGraphBuilder graph, String graphName,
                            Texture lowIn, Texture out, Texture worldPos, Texture normal) {
        if (!ensurePipeline()) {
            return;
        }
        graph.addComputePass(graphName, pass -> {
            pass.setPipeline(pipeline);
            pass.addTextureRead(lowIn);
            pass.addTextureRead(worldPos);
            pass.addTextureRead(normal);
            pass.addTextureStorageWrite(out);
            pass.setRenderCallback(cmd -> dispatchDenoise(cmd, passKey, MODE_LOW_UP,
                    out, lowIn, null, worldPos, normal, null, false, 1, 0.0f, 0.0f, 0.0f, 0.0f));
        });
    }

    /**
     * atrous 段：输入 → 输出（5×5 十字保边核，step = 步长纹素）。
     * 两迭代由调用方各发一段（step 1 → scratch、step 2 → 最终图）。
     *
     * @param posTolMax 位置容差上限（世界米数）。连续辐照度场（GI）用大值做低频平滑，
     *                  镜面反射用中等值；RT 阴影链不走 ATrous（COPY 直出），不受此影响
     */
    void addAtrousPass(String passKey, RenderGraphBuilder graph, String graphName,
                       Texture in, Texture out, Texture worldPos, Texture normal, int step,
                       float posTolMax) {
        if (!ensurePipeline()) {
            return;
        }
        graph.addComputePass(graphName, pass -> {
            pass.setPipeline(pipeline);
            pass.addTextureRead(in);
            pass.addTextureRead(worldPos);
            pass.addTextureRead(normal);
            pass.addTextureStorageWrite(out);
            pass.setRenderCallback(cmd -> dispatchDenoise(cmd, passKey, MODE_ATROUS,
                    out, in, null, worldPos, normal, null, false, step, posTolMax,
                    0.0f, 0.0f, 0.0f));
        });
    }

    /**
     * copy 段：输入 → 输出 1:1 纹素拷贝（RT 阴影链专用）。二值可见性不过 ATrous——
     * 保边位置容差按邻域世界位置跨度自适应，掠射面被放大到米级会把亮区沿表面糊进
     * 阴影区（2026-11-28 实机定位）；时域累积的锥内抖动本身已平均出灰阶半影。
     */
    void addCopyPass(String passKey, RenderGraphBuilder graph, String graphName,
                     Texture in, Texture out, Texture worldPos) {
        if (!ensurePipeline()) {
            return;
        }
        graph.addComputePass(graphName, pass -> {
            pass.setPipeline(pipeline);
            pass.addTextureRead(in);
            pass.addTextureStorageWrite(out);
            // 着色器 copy 段只读 uIn/uOut；history/worldPos/normal 槽按绑定完整性占位
            pass.setRenderCallback(cmd -> dispatchDenoise(cmd, passKey, MODE_COPY,
                    out, in, null, worldPos, worldPos, null, false, 1, 0.0f, 0.0f, 0.0f, 0.0f));
        });
    }

    /** 释放（须 device waitIdle 后；段描述符集与布局随本执行器生命周期） */
    public void close() {
        sets.values().forEach(DescriptorSet::dispose);
        sets.clear();
        if (setLayout != null) {
            setLayout.dispose();
            setLayout = null;
        }
        if (pipeline != null) {
            pipeline.dispose();
            pipeline = null;
        }
    }

    /** temporal 写出口 = 上一代历史（ping-pong：读 a 写 b；拿不到另一代时退 raw 自己） */
    private Texture otherGeneration(Texture history, Texture raw) {
        Texture alt = renderingSystem.rtDenoiseHistOtherFor(history);
        return alt != null && alt != raw ? alt : history;
    }

    private void dispatchDenoise(cn.donting.javelin.rhi.CommandBuffer cmd, String passKey,
                                 int mode, Texture out, Texture in, Texture history,
                                 Texture worldPos, Texture normal, Matrix4f prevViewProj,
                                 boolean historyValid, int step, float posTolMax,
                                 float prevJitterX, float prevJitterY, float minFeedback) {
        cmd.bindPipeline(pipeline);
        cmd.bindDescriptorSet(0, setFor(passKey, out, in, history, worldPos, normal), 0, null);
        push.clear();
        (prevViewProj != null ? prevViewProj : identityMatrix).get(matrixPack);
        for (int i = 0; i < 16; i++) {
            push.putFloat(matrixPack[i]);
        }
        push.putFloat((float) mode)
                .putFloat((mode == MODE_TEMPORAL || mode == MODE_LOW_ACCUM) && historyValid
                        ? 1.0f : 0.0f)
                .putFloat((float) Math.max(1, step))
                .putFloat(posTolMax)
                .putFloat(prevJitterX)
                .putFloat(prevJitterY)
                .putFloat(minFeedback)
                .putFloat(DEBUG_STATE ? 1.0f : 0.0f);
        push.flip();
        cmd.pushConstants(0, push);
        int w = out.desc().width();
        int h = out.desc().height();
        cmd.dispatch((w + WORKGROUP - 1) / WORKGROUP, (h + WORKGROUP - 1) / WORKGROUP, 1);
    }

    private boolean ensurePipeline() {
        if (pipeline != null) {
            return true;
        }
        if (assetManager == null) {
            return false;
        }
        if (shader == null) {
            shader = assetManager.loadAsset(SHADER, ComputeShader.class);
        }
        if (shader == null || !shader.isValid()) {
            if (!assetsWarned) {
                assetsWarned = true;
                log.error("光追降噪着色器缺失或无效: {}（GI/反射降噪段不进图，直出单帧原始图）", SHADER);
            }
            return false;
        }
        setDesc = new DescriptorSetLayoutDesc(List.of(
                new DescriptorSetLayoutDesc.Binding(0, DescriptorType.STORAGE_IMAGE, 1,
                        cn.donting.javelin.rhi.types.ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(1, DescriptorType.COMBINED_IMAGE_SAMPLER, 1,
                        cn.donting.javelin.rhi.types.ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(2, DescriptorType.COMBINED_IMAGE_SAMPLER, 1,
                        cn.donting.javelin.rhi.types.ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(3, DescriptorType.COMBINED_IMAGE_SAMPLER, 1,
                        cn.donting.javelin.rhi.types.ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(4, DescriptorType.COMBINED_IMAGE_SAMPLER, 1,
                        cn.donting.javelin.rhi.types.ShaderStage.COMPUTE)));
        setLayout = device.createDescriptorSetLayout(setDesc);
        pipeline = device.createComputePipeline(new cn.donting.javelin.rhi.desc.ComputePipelineDesc(
                new cn.donting.javelin.rhi.desc.ShaderDesc(
                        cn.donting.javelin.rhi.types.ShaderStage.COMPUTE, shader.getSpirv()),
                List.of(setDesc), PUSH_BYTES));
        log.info("光追降噪 Pass 就绪: {}（v9：GI 低分辐照度缓存 + 反射 per-pixel 累积 + 拒绝原因染色），"
                + "push {}B", SHADER, PUSH_BYTES);
        return true;
    }

    /**
     * 段描述符集：按「passKey + 纹理身份组」变体缓存。temporal 段的 history 随帧奇偶
     * 交替（ping-pong），单集缓存会逐帧退役重建（描述符池 churn + Cleaner 日志洪水，
     * 2026-11-28 修）——改为每个 passKey 保留最多 2 个变体轮流复用；出现第 3 个身份组
     * （纹理换代/resize）时整组退役重建。
     */
    private DescriptorSet setFor(String passKey, Texture out, Texture in, Texture history,
                                 Texture worldPos, Texture normal) {
        String variant = passKey + "#" + Integer.toHexString(System.identityHashCode(out))
                + "#" + Integer.toHexString(System.identityHashCode(in))
                + "#" + Integer.toHexString(System.identityHashCode(history))
                + "#" + Integer.toHexString(System.identityHashCode(worldPos))
                + "#" + Integer.toHexString(System.identityHashCode(normal));
        DescriptorSet cached = sets.get(variant);
        if (cached != null) {
            return cached;
        }
        if (setLayout == null) {
            setLayout = device.createDescriptorSetLayout(setDesc);
        }
        // 同 passKey 变体超 2 个 = 纹理换代：旧变体整组退役（retireResource 两帧后销毁）
        long samePassVariants = sets.keySet().stream()
                .filter(k -> k.startsWith(passKey + "#")).count();
        if (samePassVariants >= 2) {
            List<String> stale = sets.keySet().stream()
                    .filter(k -> k.startsWith(passKey + "#")).toList();
            for (String k : stale) {
                DescriptorSet retiring = sets.remove(k);
                renderingSystem.retireResource(retiring::dispose);
            }
        }
        DescriptorSet created = device.createDescriptorSet(setLayout);
        // 历史槽不用的段以输入图占位（atrous 的 history 复用 in）；法线槽：atrous 保边权
        // 与 temporal 的入口 3×3 保边平滑都必须读真法线（曾恒绑 worldPos——归一化世界位置
        // 当法线，跨几何几乎不拒绝，阴影/GI 边缘互相渗漏，2026-11-28 修）；copy 段不读法线，
        // 传 worldPos 占位
        Texture histBind = history != null ? history : in;
        Texture normalBind = normal != null ? normal : worldPos;
        created.update(DescriptorUpdate.storageTexture(0, out),
                DescriptorUpdate.sampledTexture(1, in, renderingSystem.rtgiSampler()),
                DescriptorUpdate.sampledTexture(2, histBind, renderingSystem.rtgiSampler()),
                DescriptorUpdate.sampledTexture(3, worldPos, renderingSystem.gbufferSampler()),
                DescriptorUpdate.sampledTexture(4, normalBind, renderingSystem.gbufferSampler()));
        sets.put(variant, created);
        return created;
    }
}
