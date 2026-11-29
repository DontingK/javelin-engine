package cn.donting.javelin.core.render.rt;

import cn.donting.javelin.core.assets.AssetManager;
import cn.donting.javelin.core.render.RenderingSystem;
import cn.donting.javelin.core.render.compute.ComputeShader;
import cn.donting.javelin.core.render.pipeline.PipelineContext;
import cn.donting.javelin.core.render.pipeline.pass.RenderPass;
import cn.donting.javelin.rhi.Buffer;
import cn.donting.javelin.rhi.ComputePipeline;
import cn.donting.javelin.rhi.DescriptorSet;
import cn.donting.javelin.rhi.DescriptorSetLayout;
import cn.donting.javelin.rhi.DescriptorUpdate;
import cn.donting.javelin.rhi.Device;
import cn.donting.javelin.rhi.RenderGraphBuilder;
import cn.donting.javelin.rhi.Texture;
import cn.donting.javelin.rhi.Tlas;
import cn.donting.javelin.rhi.desc.ComputePipelineDesc;
import cn.donting.javelin.rhi.desc.DescriptorSetLayoutDesc;
import cn.donting.javelin.rhi.desc.ShaderDesc;
import cn.donting.javelin.rhi.types.DescriptorType;
import cn.donting.javelin.rhi.types.ShaderStage;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
/**
 * 光追漫反射 GI Pass（P4-06 B7 / Lumen-lite L1）：半分辨率逐像素在世界位置上半球
 * 余弦采样 N 条射线，估算 1-bounce 间接辐照度，写 {@code rtgiFor(cameraName)} 的
 * RGBA16F 图供主渲染 shader 在环境项消费。
 *
 * <p><b>命中点材质真值源（Lumen-lite L1，2026-11-28）</b>：屏幕反查已退役——ray query
 * 命中给出 {@code instanceCustomIndex}，直查材质代理表 SSBO
 * （{@link RayTracingScene#materialProxyBuffer()}，baseColor 常量反照率），根治屏外
 * 丢失/换视角重排/背面回退三条先天性病（REND-23-D）。贴图材质与插值法线归 L2
 * （buffer_reference 顶点直读），本批命中法线沿用 {@code -dir} 回退。</p>
 *
 * <p><b>命中点主光可见性</b>：朝阳命中补一条主光方向求交射线（遮挡则太阳项归零，治封闭
 * 空间漏光——REND-23-B 首步）；天光项不补，按 GI 天光源常量近似。GI 天光与常量环境项
 * 分来源（RTGI 档常量项被桥清零、消费端整项替换——共用字段即断供）。</p>
 *
 * <p><b>时序</b>：必须在 GBuffer 之后（读世界位置/法线）、Lighting 之前（被采样）；
 * 管线装配点按 after="GBuffer" 插入，与 {@link RTShadowPass} 同锚点、互不依赖。</p>
 */
public final class RTGIPass implements RenderPass {

    private static final Logger log = LoggerFactory.getLogger(RTGIPass.class);

    /** 上帧抖动偏移取用缓冲（零分配） */
    private final float[] prevJitterTmp = new float[2];

    private static final String SHADER = "core/gi/rtgi.compute";
    private static final String PASS_NAME = "RTGI";
    /** 降噪用途子键（历史/中转图族内区分 GI 与反射） */
    private static final String DENOISE_USAGE = "gi";
    /** push：params + sunRad + ambientRad + lightDir + counts（5×16）= 80B */
    private static final int PUSH_BYTES = 5 * 4 * Float.BYTES;
    private static final int WORKGROUP = 8;
    /** 起点沿世界法线抬升（世界单位）：防自交 */
    private static final float NORMAL_BIAS = 0.02f;
    /**
     * 每像素半球采样数（半分辨率 8 spp）。2026-11-28 十修由 4 提高：GI 默认关掉 per-pixel
     * 时域累积（见 {@link #GI_TEMPORAL}），噪声预算必须由「采样数 + 空间迭代」承担。
     */
    private static final int SPP = 8;

    /**
     * GI 是否走 per-pixel 时域累积（默认 {@code false}，2026-11-28 十修）。
     *
     * <p>实测链条：{@code --rtNoAtrous}（只留 temporal）→ 噪点 + 流水；{@code --rtNoTemporal}
     * （只留 ATrous）→ 只有噪点。即流水由 EWMA 本身产生：静止时 α = 1/(age+1)，每个像素
     * 的估计变成一条极慢的独立随机游走，相邻像素互不同步，暗区于是呈现缓慢移动的空间
     * 纹理。这是 per-pixel 长时累积的固有形态，换随机数、改钳制、调地板都消不掉。</p>
     *
     * <p>代价与取舍：不开时域就必须把预算挪到空间与采样——SPP 4→8、ATrous 2→3 迭代。
     * 逐帧闪烁幅度被这两项压到不可见，而不产生任何时间维度的漂移。
     * {@code --giTemporal} 可恢复旧累积形态做 A/B。</p>
     *
     * <p><b>十一修后默认恢复 true</b>：染色诊断确认全屏零拒绝（重投影完全正常），漂移纯粹
     * 来自「每像素各自累积、各自随机游走」。修法改为在着色器侧把进入累积的当前帧值先做
     * 保边 3×3 平滑（核重叠 8/9 ⇒ 相邻像素输入强相关 ⇒ 漂移同步 ⇒ 空间纹理消失），
     * 于是时间累积可以安全保留——它现在只压噪点，不再制造流动。
     * {@code --giTemporal=false} 可强制回到纯空间路径做 A/B。</p>
     */
    private static final boolean GI_TEMPORAL = cn.donting.javelin.core.LaunchArgs
            .getBoolean("giTemporal", true);

    /**
     * GI 是否走低分辨率辐照度缓存（Lumen-lite screen-space radiance cache，默认 {@code true}，
     * 2026-11-28 十二修）。时间状态只存在 1/16 分辨率格子上，相邻像素共享同一格 →
     * 累积漂移在空间上同步，根治 per-pixel 累积的流动纹理（Pitfalls #63）。
     * {@code --giLowCache=false} 回落 per-pixel 路径，仅用于 A/B 与染色诊断。
     */
    private static final boolean GI_LOW_CACHE = cn.donting.javelin.core.LaunchArgs
            .getBoolean("giLowCache", true);

    /**
     * GI 时域混合地板 α（{@code --giFeedback=N} 调分母，缺省 16）。恒地板（2026-11-29
     * 三验修）：不再按相机动静分档（移动 1/32、静止 1/33）——慢混合在纯 GI 工况（关直接光）
     * 下即肉眼拖影、emissive 噪点收敛上百帧（bypass 实测无拖影坐实时域有罪）；恒 1/16 把
     * 拖影/爬升常数钉在 ~16 帧，方差压制交低分格聚合 + 3 迭代 ATrous（空间面
     * {@code --rtNoTemporal} 实测有效）。
     */
    private static final float GI_FEEDBACK_FLOOR = 1.0f / Math.max(2,
            Integer.parseInt(cn.donting.javelin.core.LaunchArgs.get("giFeedback", "16")));

    private final Device device;
    private final RenderingSystem renderingSystem;
    private final AssetManager assetManager;
    /** 时域累积 + ATrous 共享降噪链（P4-06 B8；与 RTReflectPass 共用同一实例） */
    private final RTDenoiser denoiser;

    private DescriptorSetLayoutDesc setDesc;
    private DescriptorSetLayout setLayout;
    private DescriptorSet set;
    private Tlas boundTlas;
    private Texture boundGi;
    private Texture boundWorldPos;
    private Texture boundNormal;
    private Buffer boundProxy;
    private ComputePipeline pipeline;
    private boolean assetsWarned;
    private boolean emptyTlasWarned;
    /** 帧计数器（Hammersley 相位错开；本 Pass 每帧 addToGraph 一次，可用作帧序号） */
    private int frameCounter;
    /** 最近一次出图的视口名（denoise 历史代选择的取键源；每视口 addToGraph 时刷新） */
    private String currentViewName;
    /** 历史代取键缓存（usage+代 → 视口名；ping-pong 读代跨帧稳定） */
    private final java.util.Map<String, String> lastViewNames = new java.util.HashMap<>();
    /** 本视口最近一次 temporal 进图的帧号（断档检测：首启/关档恢复/空 TLAS 帧后历史纹理是未定义内容） */
    private final java.util.Map<String, Long> denoiseFrames = new java.util.HashMap<>();
    private final ByteBuffer push = ByteBuffer.allocateDirect(PUSH_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN);

    public RTGIPass(Device device, RenderingSystem renderingSystem, AssetManager assetManager,
                    RTDenoiser denoiser) {
        if (device == null || renderingSystem == null) {
            throw new IllegalArgumentException("device / renderingSystem must not be null");
        }
        this.device = device;
        this.renderingSystem = renderingSystem;
        this.assetManager = assetManager;
        this.denoiser = denoiser;
    }

    @Override
    public String name() {
        return PASS_NAME;
    }

    @Override
    public void addToGraph(RenderGraphBuilder graph, PipelineContext ctx) {
        // 先按「本帧未出图」记账：环境项不能被空 GI 图整个替换掉（空图全 0 → 选什么
        // 环境光模式都黑，实测踩过）。执行段真正派发后才回填档位。
        renderingSystem.markRtgiSkipped();
        if (renderingSystem.rtgiMode() == 0) {
            return;   // 关档：环境项走常量
        }
        RayTracingScene scene = renderingSystem.rayTracingScene();
        if (scene == null) {
            return;
        }
        String viewName = ctx.view().name();
        if (!ensurePipeline()) {
            return;
        }
        Texture gi = renderingSystem.rtgiFor(viewName);
        Texture worldPos = renderingSystem.gbufferWorldPosFor(viewName);
        Texture normal = renderingSystem.gbufferNormalFor(viewName);
        if (gi == null || worldPos == null || normal == null) {
            return;
        }
        int width = gi.desc().width();
        int height = gi.desc().height();
        int frame = frameCounter++;
        currentViewName = viewName;

        Vector3f sun = renderingSystem.sunDirectionOrNull();
        Vector3f sunRadiance = renderingSystem.sunRadiance();
        // GI 天光走独立来源（RTGI 档常量环境项被桥清零——共用即天光断供，P4-06 B7 修复）
        Vector3f ambient = renderingSystem.giSkyRadiance();
        // 指向光源方向（worldDir 是行进方向）
        Vector3f toSun = sun == null ? new Vector3f(0.0f, 1.0f, 0.0f)
                : new Vector3f(sun).negate().normalize();
        boolean sunOn = sun != null
                && (sunRadiance.x + sunRadiance.y + sunRadiance.z) > 1e-6f;

        // B8 降噪链（就绪时）：GI 图只作 raw；temporal 写另一代历史，
        // ATrous 两迭代回写本帧 GI 图（着色端继续只认 rtgiFor）
        boolean denoise = denoiser != null && denoiser.ready() && !RTDenoiser.BYPASS;
        Matrix4f prevViewProj = null;
        boolean historyValid = false;
        if (denoise) {
            prevViewProj = renderingSystem.rtPrevViewProjFor(viewName);
            // 相机移动恢复累积（前置①第二次回摆，2026-11-28）：移动作废会让转动帧直出
            // raw 闪烁；拖影改由着色器侧 TAA 式 3×3 邻域钳制治理。
            // 断档检测：本 Pass 上一帧没跑 temporal（首次启用/关档恢复/空 TLAS 帧），历史
            // 纹理里是未定义显存或陈旧数据——垃圾 age 会让混合权重趋零甚至 NaN，噪声永久
            // 自我循环（2026-11-28 反射首启实锤），必须直出一帧重建
            historyValid = prevViewProj != null
                    && renderingSystem.rtPrevFrameFor(viewName) == ctx.frame().frameIndex() - 1
                    && denoiseFrames.getOrDefault(viewName, Long.MIN_VALUE)
                            == ctx.frame().frameIndex() - 1;
        }

        graph.addComputePass(viewName + ":" + PASS_NAME, pass -> {
            pass.setPipeline(pipeline);
            pass.addTextureRead(worldPos);
            pass.addTextureRead(normal);
            pass.addTextureStorageWrite(gi);
            pass.setRenderCallback(cmd -> {
                int instances = scene.build(cmd, renderingSystem.renderers());
                if (instances == 0) {
                    if (!emptyTlasWarned) {
                        emptyTlasWarned = true;
                        log.warn("光追 GI: TLAS 无实例，本帧不派发（环境项仍按回退值，画面偏亮——"
                                + "检查网格是否已上传/进 renderers）");
                    }
                    return;
                }
                Buffer proxy = scene.materialProxyBuffer();
                if (proxy == null) {
                    return;   // 有实例必有表（build 内同步刷新）；防御兜底
                }
                cmd.bindPipeline(pipeline);
                cmd.bindDescriptorSet(0, setFor(scene, gi, worldPos, normal, proxy), 0, null);
                push.clear();
                push.putFloat((float) SPP)
                        .putFloat(RenderingSystem.RTGI_MAX_DISTANCE)
                        .putFloat((float) frame)
                        .putFloat(NORMAL_BIAS);
                push.putFloat(sunRadiance.x).putFloat(sunRadiance.y).putFloat(sunRadiance.z)
                        .putFloat(sunOn ? 1.0f : 0.0f);
                push.putFloat(ambient.x).putFloat(ambient.y).putFloat(ambient.z).putFloat(0.0f);
                // lightDir.w = sunVisible 求交 tMax：与 RT 阴影同口径（150）——借用 GI 采样的
                // 20m 会让远处遮挡者不挡 GI 太阳项，弹射与直接光阴影口径打架
                push.putFloat(toSun.x).putFloat(toSun.y).putFloat(toSun.z)
                        .putFloat(RenderingSystem.RT_SHADOW_MAX_DISTANCE);
                // counts.x = 材质代理表行数（shader 侧 customIndex 上界，SSBO 越界防护）
                push.putFloat((float) scene.proxyCount()).putFloat(0.0f)
                        .putFloat(0.0f).putFloat(0.0f);
                push.flip();
                cmd.pushConstants(0, push);
                cmd.dispatch((width + WORKGROUP - 1) / WORKGROUP,
                        (height + WORKGROUP - 1) / WORKGROUP, 1);
                renderingSystem.markRtgiApplied(renderingSystem.rtgiMode());
            });
        });
        if (!denoise) {
            return;   // 降噪链未就绪（着色器缺失）：GI 图即最终图，直出 raw
        }
        // 降噪链（2026-11-28 十二修）：GI 的时间状态只放在**低分辨率辐照度缓存**上。
        // 实测链条：--rtNoAtrous（只留 temporal）噪点+流水、--rtNoTemporal（只留空间）
        // 只有噪点；染色诊断确认全屏零拒绝（重投影完全正常）。⇒ 流水是 per-pixel 累积
        // 自身：每像素独立随机游走，邻居不同步 ⇒ 拼成流动纹理。把状态降到 1/16 格子上，
        // 相邻像素读同一格（双线性插值），漂移必然同步（Pitfalls #63）。per-pixel 路径
        // 保留给 --giLowCache=false 与染色诊断
        float minFeedback = GI_FEEDBACK_FLOOR;
        renderingSystem.rtPrevJitterFor(viewName, prevJitterTmp);
        Texture atrousIn = gi;
        // 3 迭代（2026-11-29 随验修 1→3）：emissive 高亮下低分格的均值方差成块噪，
        // 1 迭代（step 1/2，支撑 ±4 半分）盖不过格块；3 迭代（step 1/2/4，±8）配合
        // 1/8 降档格块（半分 4×4）跨块平滑。保边权（世界位置 + 法线）守几何边界
        int atrousIterations = 3;
        if (GI_LOW_CACHE && !RTDenoiser.DEBUG_STATE) {
            // --rtNoTemporal 同关低分缓存的时域（开关缺口修复，2026-11-29 实测暴露：
            // 原只关 per-pixel 路径，低分累积照跑 → NoTemporal 仍拖影）。关掉后
            // LowAccum 的 historyValid 位为 false → 直出格均值，链变「格聚合 + ATrous」
            // 纯空间形态
            boolean lowHistoryValid = historyValid && RTDenoiser.temporalEnabled();
            int phase = (int) (ctx.frame().frameIndex() % 2);
            Texture lowRead = renderingSystem.rtgiLowFor(viewName, phase);
            Texture lowWrite = renderingSystem.rtgiLowFor(viewName, 1 - phase);
            if (ctx.frame().frameIndex() <= 8) {
                log.info("GI 低分缓存诊断: 视口[{}] frame={} historyValid={} prevVP={} "
                                + "lowSize={}x{} minFeedback={}",
                        viewName, ctx.frame().frameIndex(), lowHistoryValid, prevViewProj != null,
                        lowRead.desc().width(), lowRead.desc().height(), minFeedback);
            }
            denoiser.addLowAccumPass(viewName + "#giL", graph,
                    viewName + ":" + PASS_NAME + ":LowAccum",
                    gi, lowWrite, lowRead, worldPos, normal, prevViewProj, lowHistoryValid,
                    prevJitterTmp[0], prevJitterTmp[1], minFeedback);
            denoiser.addLowUpsamplePass(viewName + "#giU", graph,
                    viewName + ":" + PASS_NAME + ":LowUp",
                    lowWrite, gi, worldPos, normal);
            denoiseFrames.put(viewName, ctx.frame().frameIndex());
        } else if (RTDenoiser.temporalEnabled() && GI_TEMPORAL) {
            Texture histRead = denoiseHistFor((int) (ctx.frame().frameIndex() % 2));
            Texture histWrite = renderingSystem.rtDenoiseHistOtherFor(histRead);
            if (histWrite == null) {
                return;   // ping-pong 另一代缺失（不应发生——创建即两代）：退直出
            }
            if (ctx.frame().frameIndex() <= 8) {
                log.info("GI 降噪诊断: 视口[{}] frame={} historyValid={} prevVP={} rtPrevFrame={} "
                                + "denoiseFrames={} minFeedback={}",
                        viewName, ctx.frame().frameIndex(), historyValid, prevViewProj != null,
                        renderingSystem.rtPrevFrameFor(viewName),
                        denoiseFrames.get(viewName), minFeedback);
            }
            denoiser.addTemporalPass(viewName + "#giT", graph,
                    viewName + ":" + PASS_NAME + ":Temporal",
                    gi, histRead, worldPos, normal, prevViewProj, historyValid,
                    prevJitterTmp[0], prevJitterTmp[1], minFeedback);
            denoiseFrames.put(viewName, ctx.frame().frameIndex());
            atrousIn = histWrite;
            atrousIterations = 3;
        }
        // 分段排障（--rtNoAtrous）：跳过 ATrous 时补一段 1:1 拷贝把结果写回消费图
        if (!RTDenoiser.atrousEnabled()) {
            if (atrousIn != gi) {
                denoiser.addCopyPass(viewName + "#giC", graph,
                        viewName + ":" + PASS_NAME + ":Copy",
                        atrousIn, gi, worldPos);
            }
            return;
        }
        if (RTDenoiser.DEBUG_STATE) {
            return;   // 状态染色现场：ATrous 会把染色糊开，直接看 temporal 段的出口
        }
        // 位置容差上限 2.5m：GI 是连续低频辐照度场，跨米级空间平滑是正确的（Lumen final
        // gather 口径）；几何边界由法线夹角权硬拒，不会被糊过墙/地交界（2026-11-28 五修）
        Texture scratch1 = renderingSystem.rtDenoiseScratchFor(viewName, DENOISE_USAGE + "1");
        Texture scratch2 = renderingSystem.rtDenoiseScratchFor(viewName, DENOISE_USAGE + "2");
        denoiser.addAtrousPass(viewName + "#giA1", graph,
                viewName + ":" + PASS_NAME + ":Atrous1",
                atrousIn, scratch1, worldPos, normal, 1, 2.5f);
        if (atrousIterations >= 3) {
            denoiser.addAtrousPass(viewName + "#giA2", graph,
                    viewName + ":" + PASS_NAME + ":Atrous2",
                    scratch1, scratch2, worldPos, normal, 2, 2.5f);
            denoiser.addAtrousPass(viewName + "#giA3", graph,
                    viewName + ":" + PASS_NAME + ":Atrous3",
                    scratch2, gi, worldPos, normal, 4, 2.5f);
        } else {
            denoiser.addAtrousPass(viewName + "#giA2", graph,
                    viewName + ":" + PASS_NAME + ":Atrous2",
                    scratch1, gi, worldPos, normal, 2, 2.5f);
        }
    }

    /** 本视口 GI 降噪历史（ping-pong 代；读哪一代与帧奇偶一致——写走另一代反查） */
    private Texture denoiseHistFor(int index) {
        return renderingSystem.rtDenoiseHistFor(
                lastViewNameFor(DENOISE_USAGE, index), DENOISE_USAGE, index);
    }

    /** temporal 读代选择：本 Pass 每帧单一视口场景下记录最近视口名（多视口各自 addToGraph 互不干扰） */
    private String lastViewNameFor(String usage, int index) {
        return lastViewNames.computeIfAbsent(usage + index, n -> currentViewName);
    }

    private boolean ensurePipeline() {
        if (pipeline != null) {
            return true;
        }
        if (assetManager == null) {
            return false;
        }
        ComputeShader shader = assetManager.loadAsset(SHADER, ComputeShader.class);
        if (shader == null || !shader.isValid()) {
            if (!assetsWarned) {
                assetsWarned = true;
                log.error("光追 GI 着色器缺失或无效: {}（RTGI 档将不出图，环境项回落）", SHADER);
            }
            return false;
        }
        setDesc = new DescriptorSetLayoutDesc(List.of(
                new DescriptorSetLayoutDesc.Binding(0, DescriptorType.ACCELERATION_STRUCTURE, 1,
                        ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(1, DescriptorType.STORAGE_IMAGE, 1,
                        ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(2, DescriptorType.COMBINED_IMAGE_SAMPLER, 1,
                        ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(3, DescriptorType.COMBINED_IMAGE_SAMPLER, 1,
                        ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(4, DescriptorType.STORAGE_BUFFER, 1,
                        ShaderStage.COMPUTE)));
        setLayout = device.createDescriptorSetLayout(setDesc);
        pipeline = device.createComputePipeline(new ComputePipelineDesc(
                new ShaderDesc(ShaderStage.COMPUTE, shader.getSpirv()), List.of(setDesc), PUSH_BYTES));
        log.info("光追 GI Pass 就绪: {}（半分辨率 {} spp，Lumen-lite L1 材质代理表），push {}B",
                SHADER, SPP, PUSH_BYTES);
        return true;
    }

    /** set0：0 加速结构 / 1 GI 图（storage） / 2 世界位置 / 3 法线 / 4 材质代理表 SSBO；任一身份变化即换新集 */
    private DescriptorSet setFor(RayTracingScene scene, Texture gi, Texture worldPos,
                                 Texture normal, Buffer proxy) {
        Tlas tlas = scene.tlas();
        if (set != null && boundTlas == tlas && boundGi == gi && boundWorldPos == worldPos
                && boundNormal == normal && boundProxy == proxy) {
            return set;
        }
        if (setLayout == null) {
            setLayout = device.createDescriptorSetLayout(setDesc);
        }
        if (set != null) {
            DescriptorSet old = set;
            renderingSystem.retireResource(old::dispose);
        }
        set = device.createDescriptorSet(setLayout);
        set.update(DescriptorUpdate.accelerationStructure(0, tlas),
                DescriptorUpdate.storageTexture(1, gi),
                DescriptorUpdate.sampledTexture(2, worldPos, renderingSystem.gbufferSampler()),
                DescriptorUpdate.sampledTexture(3, normal, renderingSystem.gbufferSampler()),
                DescriptorUpdate.storageBuffer(4, proxy));
        boundTlas = tlas;
        boundGi = gi;
        boundWorldPos = worldPos;
        boundNormal = normal;
        boundProxy = proxy;
        return set;
    }
}
