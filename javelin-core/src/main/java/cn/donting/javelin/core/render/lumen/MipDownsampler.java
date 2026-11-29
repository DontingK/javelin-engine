package cn.donting.javelin.core.render.lumen;

import cn.donting.javelin.core.assets.AssetManager;
import cn.donting.javelin.core.render.RenderingSystem;
import cn.donting.javelin.core.render.compute.ComputeShader;
import cn.donting.javelin.rhi.ComputePipeline;
import cn.donting.javelin.rhi.DescriptorSet;
import cn.donting.javelin.rhi.DescriptorSetLayout;
import cn.donting.javelin.rhi.DescriptorUpdate;
import cn.donting.javelin.rhi.Device;
import cn.donting.javelin.rhi.RenderGraphBuilder;
import cn.donting.javelin.rhi.Texture;
import cn.donting.javelin.rhi.TextureView;
import cn.donting.javelin.rhi.desc.ComputePipelineDesc;
import cn.donting.javelin.rhi.desc.DescriptorSetLayoutDesc;
import cn.donting.javelin.rhi.desc.ShaderDesc;
import cn.donting.javelin.rhi.desc.TextureViewDesc;
import cn.donting.javelin.rhi.types.DescriptorType;
import cn.donting.javelin.rhi.types.ShaderStage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * mip 生成执行器（Lumen U0 / P-A=B）：宿主纹理 mipN-1 → mipN 逐级降采样。
 *
 * <p>着色器 {@code core/lumen/mipdown.compute}（13-tap 三角核）；per-mip 子区间视图
 * （{@link RenderingSystem#rtgiSampler()} LINEAR 读上级 + storage 写本级）。

 * 持有方（U3 供给链）在 FinalLighting atlas 更新后调用
 * {@link #addChain} 追加整链——级间屏障由图执行器按「storage 写 → 采样读」声明自动插入。
 * 视图与段描述符集按（宿主纹理身份 + 级序）缓存；供给链 atlas 起步常驻不换代
 * （P-F），宿主换代由调用方 {@link #close()} 后重建。</p>
 */
public final class MipDownsampler {

    private static final Logger log = LoggerFactory.getLogger(MipDownsampler.class);

    private static final String SHADER = "core/lumen/mipdown.compute";
    private static final int WORKGROUP = 8;

    private final Device device;
    private final RenderingSystem renderingSystem;
    private final AssetManager assetManager;

    private ComputePipeline pipeline;
    private DescriptorSetLayoutDesc setDesc;
    private DescriptorSetLayout setLayout;
    private boolean assetsWarned;
    /** per-mip 视图：key = 宿主纹理身份 + "#" + 级序 */
    private final Map<String, TextureView> views = new HashMap<>();
    /** per-mip 段描述符集：key = 宿主纹理身份 + "#" + 级序 */
    private final Map<String, DescriptorSet> sets = new HashMap<>();

    public MipDownsampler(Device device, RenderingSystem renderingSystem, AssetManager assetManager) {
        this.device = device;
        this.renderingSystem = renderingSystem;
        this.assetManager = assetManager;
    }

    /** 就绪判定（着色器缺失/坏产物时 false，调用方整链不进图） */
    public boolean ready() {
        return ensurePipeline();
    }

    /**
     * 追加整条降采样链：mip1 .. mipLevels-1 逐级各一 compute Pass。
     *
     * <p>mip0 的布局转换由调用方的更新 Pass（storage 写声明）负责；本链只管 1+。
     * Pass 名 = graphName + ":Mip" + 级序（graphName 须帧图内唯一）。</p>
     */
    public void addChain(String graphName, RenderGraphBuilder graph, Texture host) {
        if (!ensurePipeline()) {
            return;
        }
        int mips = host.desc().mipLevels();
        for (int mip = 1; mip < mips; mip++) {
            final int level = mip;
            graph.addComputePass(graphName + ":Mip" + level, pass -> {
                pass.setPipeline(pipeline);
                // 布局声明走宿主纹理（引擎布局跟踪按整纹理记，子区间视图不单独跟踪）；
                // 描述符绑定侧（setFor）才按 per-mip 视图取句柄
                pass.addTextureRead(host);
                pass.addTextureStorageWrite(host);
                pass.setRenderCallback(cmd -> {
                    cmd.bindPipeline(pipeline);
                    cmd.bindDescriptorSet(0, setFor(host, level), 0, null);
                    int w = Math.max(1, host.desc().width() >> level);
                    int h = Math.max(1, host.desc().height() >> level);
                    cmd.dispatch((w + WORKGROUP - 1) / WORKGROUP,
                            (h + WORKGROUP - 1) / WORKGROUP, 1);
                });
            });
        }
    }

    /** 释放（须 device waitIdle 后）；视图与段描述符集随本执行器 */
    public void close() {
        sets.values().forEach(DescriptorSet::dispose);
        sets.clear();
        views.values().forEach(TextureView::dispose);
        views.clear();
        if (setLayout != null) {
            setLayout.dispose();
            setLayout = null;
        }
        if (pipeline != null) {
            pipeline.dispose();
            pipeline = null;
        }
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
                log.error("Lumen mip 生成着色器缺失或无效: {}（降采样链不进图）", SHADER);
            }
            return false;
        }
        setDesc = new DescriptorSetLayoutDesc(List.of(
                new DescriptorSetLayoutDesc.Binding(0, DescriptorType.COMBINED_IMAGE_SAMPLER, 1,
                        ShaderStage.COMPUTE),
                new DescriptorSetLayoutDesc.Binding(1, DescriptorType.STORAGE_IMAGE, 1,
                        ShaderStage.COMPUTE)));
        setLayout = device.createDescriptorSetLayout(setDesc);
        pipeline = device.createComputePipeline(new ComputePipelineDesc(
                new ShaderDesc(ShaderStage.COMPUTE, shader.getSpirv()), List.of(setDesc), 0));
        log.info("Lumen mip 生成 Pass 就绪: {}（13-tap 三角核，per-mip 视图写入）", SHADER);
        return true;
    }

    /** per-mip 子区间视图（缓存；0 级也给采样用） */
    private TextureView viewFor(Texture host, int mip) {
        String key = System.identityHashCode(host) + "#" + mip;
        return views.computeIfAbsent(key, k -> device.createTextureView(host,
                new TextureViewDesc(host.desc().type(), host.desc().format(), mip, 1, 0,
                        host.desc().arrayLayers())));
    }

    /** 段描述符集（per-mip 缓存；宿主换代即整组退役重建——close 后重链） */
    private DescriptorSet setFor(Texture host, int mip) {
        String key = System.identityHashCode(host) + "#" + mip;
        DescriptorSet cached = sets.get(key);
        if (cached != null) {
            return cached;
        }
        if (setLayout == null) {
            setLayout = device.createDescriptorSetLayout(setDesc);
        }
        DescriptorSet created = device.createDescriptorSet(setLayout);
        created.update(DescriptorUpdate.sampledTextureView(0, viewFor(host, mip - 1),
                        renderingSystem.rtgiSampler()),
                DescriptorUpdate.storageTextureView(1, viewFor(host, mip)));
        sets.put(key, created);
        return created;
    }
}
