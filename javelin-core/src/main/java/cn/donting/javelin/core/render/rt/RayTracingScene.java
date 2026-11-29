package cn.donting.javelin.core.render.rt;

import cn.donting.javelin.core.render.RenderObject;
import cn.donting.javelin.core.render.material.Material;
import cn.donting.javelin.core.render.material.MaterialProperty;
import cn.donting.javelin.core.render.material.MaterialPropertyType;
import cn.donting.javelin.core.render.mesh.Mesh;
import cn.donting.javelin.core.render.mesh.VertexAttribute;
import cn.donting.javelin.rhi.Buffer;
import cn.donting.javelin.rhi.CommandBuffer;
import cn.donting.javelin.rhi.DescriptorSet;
import cn.donting.javelin.rhi.DescriptorSetLayout;
import cn.donting.javelin.rhi.DescriptorUpdate;
import cn.donting.javelin.rhi.Device;
import cn.donting.javelin.rhi.Tlas;
import cn.donting.javelin.rhi.desc.BufferDesc;
import cn.donting.javelin.rhi.desc.DescriptorSetLayoutDesc;
import cn.donting.javelin.rhi.desc.TlasInstance;
import cn.donting.javelin.rhi.types.BufferUsage;
import cn.donting.javelin.rhi.types.DescriptorType;
import cn.donting.javelin.rhi.desc.MemoryPreference;
import cn.donting.javelin.rhi.types.ShaderStage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 光追场景（P4-06 B2b）：把当前帧可见 {@link RenderObject} 装配成 TLAS。
 *
 * <p>每个对象首次出现时惰性建 BLAS（缓存在 {@link Mesh} 上，网格共享的实例只建一次）；
 * 对象 → 实例按身份表复用 {@link TlasInstance}（每帧只改世界变换）。自定义索引在首次
 * 分配后保持不变，{@link #objectAt(int)} 供 B3 的求交结果反查对象。</p>
 *
 * <p><b>材质代理表（Lumen-lite L1）</b>：{@link #build} 同步刷新 {@code customIndex}
 * 对齐 indexTable 的 SSBO（baseColor 常量反照率 + 预留槽），命中点材质真值源世界
 * 空间化（`Engine_Lumen_Plan.md` §3）——屏幕反查路径随之退役。</p>
 *
 * <p><b>调用时机</b>：{@link #build} 需在渲染录制期、上一帧已 fence 等之后调用（实例缓冲
 * 单份不双缓冲）；B3 接入 RenderGraph Pass 后由该 Pass 每帧调用。</p>
 */
public final class RayTracingScene {

    private static final Logger LOGGER = LoggerFactory.getLogger(RayTracingScene.class);
    private static final int MIN_CAPACITY = 16;

    private final Device device;
    private final Map<RenderObject, TlasInstance> slots = new IdentityHashMap<>();
    private final List<TlasInstance> instances = new ArrayList<>();
    private final List<RenderObject> indexTable = new ArrayList<>();
    private Tlas tlas;
    private DescriptorSet tlasSet;
    private DescriptorSetLayout tlasSetLayout;
    /** 描述符集缓存的 TLAS 身份（TLAS 换代即重建） */
    private Tlas setTlas;

    public RayTracingScene(Device device) {
        if (device == null || !device.rayQueryEnabled()) {
            throw new IllegalStateException("设备无光追能力，不能建光追场景");
        }
        this.device = device;
    }

    /**
     * 实例掩码口径（2026-11-28 拍板，与 CSM 施法者口径对齐）：
     * 位 0 = 参与光传输遮挡（不透明且 castShadow——阴影/GI 射线只打这类）；
     * 位 1 = 反射可见（透明物、castShadow=false 的不透明物——只进反射，不挡光）。
     * 透明物不挡光的依据同 CSM（透明不投影，Unity 口径）；反射看得见透明物（玻璃）。
     */
    public static final int MASK_LIGHT_OCCLUDER = 0x01;
    public static final int MASK_REFLECT_VISIBLE = 0x02;
    /** 反射/调试射线 cull mask（两位全要） */
    public static final int MASK_ALL = MASK_LIGHT_OCCLUDER | MASK_REFLECT_VISIBLE;

    /** 材质代理属性名（Lumen-lite L1 常量反照率来源；无此属性的 shader 走回退灰） */
    private static final String BASE_COLOR_PROPERTY = "_Color";
    /** 粗糙度/金属度属性名（L2a，反射 lobe 与 GI 无消费；无此属性走缺省值） */
    private static final String ROUGHNESS_PROPERTY = "_Roughness";
    private static final String METALLIC_PROPERTY = "_Metallic";
    /** 自发光属性名（L3，Engine_Lumen_Plan §3.2）：颜色×强度预乘进代理表；无属性 = 不发光 */
    private static final String EMISSIVE_COLOR_PROPERTY = "_EmissiveColor";
    private static final String EMISSIVE_INTENSITY_PROPERTY = "_EmissiveIntensity";
    /**
     * 代理表行字节数（80B）：baseColor vec4 + shading vec4（x=roughness y=metallic zw 预留）
     * + emissive vec4（rgb=自发光颜色×强度，a 预留，L3）+ vertexAddr uvec2 + indexAddr uvec2
     * + meta uvec4（stride/normalOffset/uvOffset/flags）
     */
    private static final int PROXY_BYTES = 80;
    /** flags bit0：索引缓冲为 UINT16（shader 按 uint 字拆半读，体素化 compute 同口径） */
    private static final int PROXY_FLAG_INDEX16 = 1;

    private Buffer proxyBuffer;
    private ByteBuffer proxyPack;
    private int proxyCapacity;

    /**
     * 重建 TLAS。
     *
     * @param cmd       录制态命令缓冲
     * @param renderers 本帧候选对象（未上传/无索引三角形/无包围盒的会被跳过）
     * @return 实际写入的实例数
     */
    public int build(CommandBuffer cmd, List<RenderObject> renderers) {
        instances.clear();
        for (RenderObject object : renderers) {
            Mesh mesh = object.mesh();
            if (mesh == null || !mesh.isUploaded() || !mesh.hasTriangles()) {
                continue;
            }
            TlasInstance instance = slots.get(object);
            if (instance == null) {
                // BLAS 缓存在 Mesh 上（共享网格只建一次）
                instance = new TlasInstance(mesh.blas(device));
                instance.customIndex(indexTable.size());
                slots.put(object, instance);
                indexTable.add(object);
            }
            instance.transform(object.world());
            instance.mask(!object.isTransparent() && object.isCastShadow()
                    ? MASK_LIGHT_OCCLUDER : MASK_REFLECT_VISIBLE);
            instances.add(instance);
        }
        ensureCapacity(instances.size());
        tlas.build(cmd, instances);
        // 材质代理表（Lumen-lite L1/L2a/L3）：customIndex 对齐 indexTable 的 SSBO。内容随 build
        // 重打包上传——hostVisible 小表（80B/行）与 lightList 每帧同路径；材质色值编辑
        // 无版本号可比对（setColor 不自增 revision），低成本全量覆盖是唯一稳态口径。
        refreshProxyTable();
        return instances.size();
    }

    /**
     * 材质代理表（Lumen-lite L1/L2a/L3，Engine_Lumen_Plan.md §3）：shader 侧按命中
     * {@code instanceCustomIndex} 直查 {@code MaterialProxy}（baseColor 常量反照率 +
     * 粗糙度金属度 + emissive + 顶点直读地址），命中点材质真值源不再依赖屏幕反查。
     * 行数空即不留缓冲。
     */
    private void refreshProxyTable() {
        int rows = indexTable.size();
        if (rows == 0) {
            return;
        }
        if (proxyBuffer == null || rows > proxyCapacity) {
            int capacity = Math.max(MIN_CAPACITY,
                    Integer.highestOneBit(Math.max(rows, 1)) * 2);
            if (proxyBuffer != null) {
                proxyBuffer.dispose();   // 与 TLAS 扩容同口径：build 在上一帧 fence 之后调用
            }
            proxyBuffer = device.createBuffer(new BufferDesc(
                    (long) capacity * PROXY_BYTES,
                    Set.of(BufferUsage.STORAGE), MemoryPreference.hostVisibleCoherent()), null);
            proxyPack = ByteBuffer.allocateDirect(capacity * PROXY_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN);
            proxyCapacity = capacity;
            LOGGER.info("光追材质代理表重建容量: {}（本帧行数 {}）", capacity, rows);
        }
        proxyPack.clear();
        proxyPack.limit(rows * PROXY_BYTES);
        for (RenderObject object : indexTable) {
            float[] color = baseColorOf(object.material());
            proxyPack.putFloat(color[0]).putFloat(color[1]).putFloat(color[2])
                    .putFloat(color[3]);
            // shading：粗糙度/金属度（反射 lobe 用，GI 无消费）+ zw 预留
            proxyPack.putFloat(floatPropOf(object.material(), ROUGHNESS_PROPERTY, 0.5f))
                    .putFloat(floatPropOf(object.material(), METALLIC_PROPERTY, 0.0f))
                    .putFloat(0.0f).putFloat(0.0f);
            // emissive（L3）：自发光颜色×强度预乘，RTGI/反射命中点亮度加项；a 预留
            float[] emissive = emissiveOf(object.material());
            proxyPack.putFloat(emissive[0]).putFloat(emissive[1]).putFloat(emissive[2])
                    .putFloat(0.0f);
            // buffer_reference 直读用顶点/索引缓冲设备地址（uvec2 = 低 32 位 + 高 32 位）
            Mesh mesh = object.mesh();
            long vertexAddr = mesh.vertexBufferDeviceAddress();
            long indexAddr = mesh.indexBufferDeviceAddress();
            proxyPack.putInt((int) (vertexAddr & 0xFFFFFFFFL))
                    .putInt((int) (vertexAddr >>> 32));
            proxyPack.putInt((int) (indexAddr & 0xFFFFFFFFL))
                    .putInt((int) (indexAddr >>> 32));
            // meta：stride / NORMAL / UV0 字节偏移（-1 = 无该属性，shader 走回退）/ flags
            proxyPack.putInt(mesh.vertexStride())
                    .putInt(mesh.attributeByteOffset(VertexAttribute.NORMAL))
                    .putInt(mesh.attributeByteOffset(VertexAttribute.UV0))
                    .putInt(mesh.indexIsUint16() ? PROXY_FLAG_INDEX16 : 0);
        }
        proxyPack.flip();
        proxyBuffer.update(0, proxyPack);
    }

    /** 代理表常量反照率：shader 声明了数值型 {@code _Color} 才取，否则回退中性灰 0.5 */
    private static float[] baseColorOf(Material material) {
        if (material.getShader() != null) {
            MaterialProperty p = material.getShader().findProperty(BASE_COLOR_PROPERTY);
            if (p != null && (p.getType() == MaterialPropertyType.COLOR
                    || p.getType() == MaterialPropertyType.VECTOR)) {
                return material.getColor(BASE_COLOR_PROPERTY);
            }
        }
        return new float[]{0.5f, 0.5f, 0.5f, 1.0f};
    }

    /** 代理表数值属性：shader 声明了 FLOAT/RANGE 型同名属性才取，否则走缺省值 */
    private static float floatPropOf(Material material, String name, float fallback) {
        if (material.getShader() != null) {
            MaterialProperty p = material.getShader().findProperty(name);
            if (p != null && (p.getType() == MaterialPropertyType.FLOAT
                    || p.getType() == MaterialPropertyType.RANGE)) {
                return material.getFloat(name);
            }
        }
        return fallback;
    }

    /**
     * 代理表自发光（L3）：声明了 COLOR/VECTOR 型 {@code _EmissiveColor} 才取
     * （强度 {@code _EmissiveIntensity} 缺省 1 预乘），否则黑 = 不发光。
     */
    private static float[] emissiveOf(Material material) {
        if (material.getShader() != null) {
            MaterialProperty p = material.getShader().findProperty(EMISSIVE_COLOR_PROPERTY);
            if (p != null && (p.getType() == MaterialPropertyType.COLOR
                    || p.getType() == MaterialPropertyType.VECTOR)) {
                float[] color = material.getColor(EMISSIVE_COLOR_PROPERTY);
                float intensity = floatPropOf(material, EMISSIVE_INTENSITY_PROPERTY, 1.0f);
                return new float[]{color[0] * intensity, color[1] * intensity,
                        color[2] * intensity, 0.0f};
            }
        }
        return new float[]{0.0f, 0.0f, 0.0f, 0.0f};
    }


    private void ensureCapacity(int count) {
        if (tlas != null && count <= tlas.capacity()) {
            return;
        }
        int capacity = Math.max(MIN_CAPACITY, Integer.highestOneBit(Math.max(count, 1)) * 2);
        if (tlas != null) {
            tlas.dispose();
        }
        tlas = device.createTlas(capacity);
        LOGGER.info("光追场景 TLAS 重建容量: {}（本帧实例 {}）", capacity, count);
    }

    /** 当前 TLAS（未 build 过为 null） */
    public Tlas tlas() {
        return tlas;
    }

    /**
     * TLAS 的 compute 侧描述符集（set0 binding0 = 加速结构，P4-06 B3）。
     *
     * <p>TLAS 换代（容量扩张）时自动重建集并重指；调用方须在 {@link #build} 之后取，
     * 否则还没有可绑的加速结构。</p>
     */
    public DescriptorSet tlasDescriptorSet() {
        if (tlas == null) {
            throw new IllegalStateException("TLAS 尚未构建，不能取加速结构描述符集");
        }
        if (tlasSet != null && setTlas == tlas) {
            return tlasSet;
        }
        if (tlasSetLayout == null) {
            tlasSetLayout = device.createDescriptorSetLayout(new DescriptorSetLayoutDesc(List.of(
                    new DescriptorSetLayoutDesc.Binding(0, DescriptorType.ACCELERATION_STRUCTURE, 1,
                            ShaderStage.COMPUTE))));
        }
        if (tlasSet != null) {
            tlasSet.dispose();
        }
        tlasSet = device.createDescriptorSet(tlasSetLayout);
        tlasSet.update(DescriptorUpdate.accelerationStructure(0, tlas));
        setTlas = tlas;
        return tlasSet;
    }

    /** 本帧实例数 */
    public int instanceCount() {
        return instances.size();
    }

    /** 自定义索引反查对象（B3 求交结果映射用；越界返回 null） */
    public RenderObject objectAt(int customIndex) {
        if (customIndex < 0 || customIndex >= indexTable.size()) {
            return null;
        }
        return indexTable.get(customIndex);
    }

    /** 材质代理表 SSBO（Lumen-lite L1；indexTable 为空或尚未 build 时为 null） */
    public Buffer materialProxyBuffer() {
        return proxyBuffer;
    }

    /** 代理表行数（= indexTable 大小，shader 侧 customIndex 上界） */
    public int proxyCount() {
        return indexTable.size();
    }

    /** 释放 TLAS 与其描述符集（Mesh 上的 BLAS 归 Mesh 自己管） */
    public void dispose() {
        if (tlas != null) {
            tlas.dispose();
            tlas = null;
        }
        if (tlasSet != null) {
            tlasSet.dispose();
            tlasSet = null;
        }
        if (tlasSetLayout != null) {
            tlasSetLayout.dispose();
            tlasSetLayout = null;
        }
        if (proxyBuffer != null) {
            proxyBuffer.dispose();
            proxyBuffer = null;
        }
        proxyPack = null;
        proxyCapacity = 0;
        setTlas = null;
        slots.clear();
        instances.clear();
        indexTable.clear();
    }
}
