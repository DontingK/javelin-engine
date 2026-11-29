package cn.donting.javelin.core.render.mesh;

import cn.donting.javelin.ast.annotation.Reflective;
import cn.donting.javelin.core.assets.AbsAsset;
import cn.donting.javelin.core.physics.collision.Aabb;
import cn.donting.javelin.core.render.lumen.MeshCard;
import cn.donting.javelin.core.render.lumen.MeshCardBuilder;
import cn.donting.javelin.core.serialize.InputCapsule;
import cn.donting.javelin.core.serialize.OutputCapsule;
import cn.donting.javelin.rhi.AccelerationStructure;
import cn.donting.javelin.rhi.Buffer;
import cn.donting.javelin.rhi.Device;
import cn.donting.javelin.rhi.VertexLayout;
import cn.donting.javelin.rhi.desc.BlasDesc;
import cn.donting.javelin.rhi.types.Format;
import cn.donting.javelin.rhi.types.IndexType;
import cn.donting.javelin.rhi.types.PrimitiveTopology;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 网格资产（Engine_Assets_Design.md 2 节最小实现，render.mesh 包）。
 *
 * <p>per-attribute 数据（Unity 式）+ 数据驱动属性推断；<b>纯 CPU 数据容器，
 * 零 GPU 代码</b>——上传在 {@link MeshUpload}（用户侧不碰 GPU 资源，
 * 与 Texture2D/TextureUpload 同一原则）：</p>
 * <ul>
 *   <li>给了哪些数组 → 就有哪些属性（无需显式声明）；set 时防御性拷贝；</li>
 *   <li>布局规范序：内置 POSITION &lt; NORMAL &lt; TANGENT &lt; UV0 &lt; COLOR，
 *       自定义属性排其后按 name 字典序；location = 规范序索引，stride = 各属性字节和；</li>
 *   <li>上传后冻结（再 set 抛异常），默认释放 CPU 副本；</li>
 *   <li>GPU 缓冲句柄持于资产（package-private），生命周期：GC 不可达 → Cleaner（RHI 17 节）。</li>
 * </ul>
 *
 * <p>序列化（Capsule 二进制协议，.smesh 导入产物，2026-09-26 落地；重构拍板：
 * <b>字段类型即序列化实体类型，存储形态 = 序列化形态，零转换零重建</b>）——
 * CPU 数据 = {@code attributes}（{@link MeshAttributeData} 节点列表，name 唯一）+
 * {@code indices}；uploaded/layout/GPU 句柄等运行态不落盘。write/read 调
 * super 内嵌 guid/lastModified（2026-10-04 拍板修正：<b>产物自描述 guid、
 * 与 Shader 同款</b>——加载实例自带 guid，字段引用序列化走对象 guid 分流；
 * 曾按「不调 super、产物不内嵌 guid」落，致空壳坑，见 Engine_Scene_Design
 * §9.3）。</p>
 *
 * <p>资产身份（用户拍板 2026-09-26）：extends {@link AbsAsset} 后即为 {@code Asset}，
 * 产物可经 AssetManager 按路径/GUID 加载（"core/mesh/plane.smesh" 等）。</p>
 *
 * <p>v0.1 取舍：hostVisibleCoherent 内存（Buffer staging 上传未实现，RHI 遗留），
 * deviceLocal 化待 staging 路径落地；AABB/bounds 与视锥剔除属引擎优化点，后置
 * （用户拍板 2026-09-25）；~~recalculateNormals~~（2026-09-26 落地，索引绘制
 * TRIANGLE_LIST）；submesh（2026-10-29 落地：单索引数组 + {@link SubMesh}
 * 区间列表，Unity subMeshCount/SetTriangles 语义）；.mesh 格式属 P2 未实现。</p>
 */
@Reflective
public class Mesh extends AbsAsset {

    /** 顶点属性列表（name 唯一；序列化直通字段；package-private：MeshUpload 消费） */
    ArrayList<MeshAttributeData> attributes = new ArrayList<>();
    /** 索引数据（null = 无索引绘制）；序列化直通字段 */
    int[] indices;
    /** 子网格区间列表（区间指向 indices；序列化直通字段；空 = 单一隐式全量子网格）；
     *  package-private：MeshUpload 校验消费；draw 期消费（区间持久，上传清理顶点数据时保留） */
    ArrayList<SubMesh> submeshes = new ArrayList<>();
    /** 图元拓扑（默认三角列表；PSO 图元类型来源，随产物序列化） */
    private PrimitiveTopology topology = PrimitiveTopology.TRIANGLE_LIST;
    /** Lumen Mesh Cards（Engine_Lumen_Plan §9.3/U1，P-E=C：导入期构建、随产物序列化；
     *  null/空 = 无有效 card（构建失败/薄板/镂空），消费侧 hit lighting 回退；
     *  read 只回写引用（红线 10），getter 不惰性算——重算是 {@link #recalculateCards()} 的显式动作 */
    private ArrayList<MeshCard> cards;

    // 以下运行态字段 package-private：MeshUpload/MeshDraw 同包消费（用户侧零 GPU 暴露）；
    // 非 final：序列化反序列化需回写（AGENTS.md 红线 9）
    int indexCount;
    /** 上传期钉死的顶点数（BLAS/绘制消费；CPU 副本释放后 positions() 为 null，运行态不落盘） */
    int uploadedVertexCount;
    Buffer vertexBuffer;
    Buffer indexBuffer;
    IndexType indexType;
    VertexLayout layout;
    /** 规范序缓存（上传打包用；属性 set 时失效） */
    List<MeshAttributeData> canonicalAttributes;
    boolean uploaded;
    boolean keepCpuCopy;
    /** 本地包围盒（POSITION set 即失效清除+有效数据即算；运行态不落盘——read 路径不可派生（红线 10），
     *  导入产物首次 getBounds 惰性算，MeshUpload 释放 CPU 副本前钉死，碰撞档 §5） */
    private Aabb bounds;
    /** BLAS 缓存（P4-06 B2；运行态不落盘，首次 {@link #blas(Device)} 惰性构建，
     *  重新上传/释放后作废） */
    private AccelerationStructure blas;

    // ═══ 序列化（字段直通，read 只回写引用——红线 10） ═══

    /**
     * 产物格式（2026-10-04 拍板修正）：super（guid/lastModified）+ attributes/
     * indices/submeshes/topology/keepCpuCopy——与 Shader 同款，产物自描述 guid。
     * 旧格式产物无 guid 键：super.read 优雅回 null（等价旧行为），删产物重导即迁移；
     * 旧产物无 submeshes 键：read 空表 = 单一隐式全量子网格（向后兼容）。
     */
    @Override
    public void write(OutputCapsule output) {
        super.write(output);
        output.write("attributes", attributes);
        output.write("indices", indices);
        output.write("submeshes", submeshes);
        output.write("topology", topology);
        output.write("cards", cards);
        output.write("keepCpuCopy", keepCpuCopy);
    }

    @Override
    public void read(InputCapsule input) {
        super.read(input);
        ArrayList<MeshAttributeData> nodes = input.readArrayList("attributes", MeshAttributeData.class);
        attributes = nodes != null ? nodes : new ArrayList<>();
        indices = input.readIntArray("indices");
        ArrayList<SubMesh> subs = input.readArrayList("submeshes", SubMesh.class);
        submeshes = subs != null ? subs : new ArrayList<>();
        topology = input.readEnum("topology", PrimitiveTopology.class,
                PrimitiveTopology.TRIANGLE_LIST);
        ArrayList<MeshCard> cardList = input.readArrayList("cards", MeshCard.class);
        cards = cardList != null && !cardList.isEmpty() ? cardList : null;
        keepCpuCopy = input.readBoolean("keepCpuCopy", false);
    }

    // ═══ 数据填充（上传前；防御性拷贝） ═══

    public void setPositions(float[] positions) {
        setAttribute(VertexAttribute.POSITION, positions);
    }

    public void setNormals(float[] normals) {
        setAttribute(VertexAttribute.NORMAL, normals);
    }

    public void setTangents(float[] tangents) {
        setAttribute(VertexAttribute.TANGENT, tangents);
    }

    public void setUVs(float[] uvs) {
        setAttribute(VertexAttribute.UV0, uvs);
    }

    public void setColors(float[] colors) {
        setAttribute(VertexAttribute.COLOR, colors);
    }

    public void setIndices(int[] indices) {
        checkMutable();
        if (indices == null) {
            throw new IllegalArgumentException("indices must not be null");
        }
        this.indices = indices.clone();
    }

    /** 属性通用入口（内置 setXxx / 自定义属性同机制），同名替换、新名追加 */
    public void setAttribute(VertexAttribute attribute, float[] data) {
        checkMutable();
        if (attribute == null || data == null) {
            throw new IllegalArgumentException("attribute / data must not be null");
        }
        MeshAttributeData node = new MeshAttributeData(attribute.name(),
                attribute.components(), attribute.format(), data.clone());
        int existing = indexOfAttribute(attribute.name());
        if (existing >= 0) {
            attributes.set(existing, node);
        } else {
            attributes.add(node);
        }
        canonicalAttributes = null;
        if (VertexAttribute.POSITION.name().equals(attribute.name())) {
            // set 即失效：先清除旧缓存（空/短数据 setFromPoints 不改变当前盒——不得残留旧盒），
            // 数据有效则随即重算
            bounds = null;
            float[] positions = node.getData();
            if (positions.length >= 3) {
                bounds = new Aabb().setFromPoints(positions);
            }
        }
    }

    public boolean isUploaded() {
        return uploaded;
    }

    /** 上传后保留 CPU 副本（物理/编辑器需要时显式开启，默认释放省内存，2.7） */
    public void setKeepCpuCopy(boolean keepCpuCopy) {
        this.keepCpuCopy = keepCpuCopy;
    }

    // ═══ 图元拓扑 ═══

    /** 图元拓扑（PSO 图元类型来源；默认三角列表） */
    public PrimitiveTopology getTopology() {
        return topology;
    }

    public void setTopology(PrimitiveTopology topology) {
        checkMutable();
        if (topology == null) {
            throw new IllegalArgumentException("topology must not be null");
        }
        this.topology = topology;
    }

    // ═══ 子网格（Unity subMeshCount / SetTriangles 语义，2026-10-29 拍板） ═══

    /**
     * 子网格三角形批量设置（Unity SetTriangles 批量形式）：每个 {@code int[]} 一个
     * 子网格，内部按序拼接为 indices 并记录区间；调用后 indices 为拼接结果
     * （等价 setIndices(拼接) + 区间，setIndices/setAttribute 仍可先行单独调用）。
     *
     * @throws IllegalArgumentException 列表为空或某子网格索引为空
     */
    public void setSubmeshes(List<int[]> submeshes) {
        checkMutable();
        if (submeshes == null || submeshes.isEmpty()) {
            throw new IllegalArgumentException("submeshes must not be empty");
        }
        int total = 0;
        for (int[] sub : submeshes) {
            if (sub == null || sub.length == 0) {
                throw new IllegalArgumentException("每个子网格索引必须非空");
            }
            total += sub.length;
        }
        int[] merged = new int[total];
        this.submeshes.clear();
        int offset = 0;
        for (int[] sub : submeshes) {
            System.arraycopy(sub, 0, merged, offset, sub.length);
            this.submeshes.add(new SubMesh(offset, sub.length));
            offset += sub.length;
        }
        this.indices = merged;
        canonicalAttributes = null;
    }

    /** 子网格数（Unity subMeshCount 语义：无显式子网格 = 1 隐式全量） */
    public int getSubmeshCount() {
        return submeshes.isEmpty() ? 1 : submeshes.size();
    }

    /** 子网格 i 区间起点（上传前后均可用；越界抛 IllegalArgumentException） */
    public int getSubmeshFirstIndex(int submesh) {
        checkSubmeshIndex(submesh);
        return submeshes.isEmpty() ? 0 : submeshes.get(submesh).getFirstIndex();
    }

    /** 子网格 i 索引数（隐式全量：uploaded ? indexCount : indices.length；越界抛） */
    public int getSubmeshIndexCount(int submesh) {
        checkSubmeshIndex(submesh);
        if (submeshes.isEmpty()) {
            return uploaded ? indexCount : (indices != null ? indices.length : 0);
        }
        return submeshes.get(submesh).getIndexCount();
    }

    private void checkSubmeshIndex(int submesh) {
        int count = getSubmeshCount();
        if (submesh < 0 || submesh >= count) {
            throw new IllegalArgumentException("子网格序号越界: " + submesh + "（共 " + count + "）");
        }
    }

    /**
     * 自动计算顶点法线（按三角形面法线加权累加后归一化，写入 NORMAL 属性）。
     *
     * <p>引擎绘制为索引路径（MeshUpload 强制 setIndices），故只支持索引数据；
     * v0.1 拓扑只实现 TRIANGLE_LIST（STRIP 等拓扑后续按需补）。</p>
     */
    public void recalculateNormals() {
        checkMutable();
        if (topology != PrimitiveTopology.TRIANGLE_LIST) {
            throw new UnsupportedOperationException(
                    "recalculateNormals 暂只支持 TRIANGLE_LIST，实际拓扑: " + topology);
        }
        float[] positions = positions();
        if (positions == null) {
            throw new IllegalStateException("recalculateNormals 需要 setPositions");
        }
        if (indices == null || indices.length == 0) {
            throw new IllegalStateException("recalculateNormals 需要 setIndices（索引绘制路径）");
        }

        int vertexCount = positions.length / 3;
        float[] normals = new float[vertexCount * 3];
        for (int i = 0; i + 2 < indices.length; i += 3) {
            int i0 = indices[i] * 3;
            int i1 = indices[i + 1] * 3;
            int i2 = indices[i + 2] * 3;
            // 叉积 (p1-p0)×(p2-p0) —— CCW 绕序朝正面
            float ax = positions[i1] - positions[i0];
            float ay = positions[i1 + 1] - positions[i0 + 1];
            float az = positions[i1 + 2] - positions[i0 + 2];
            float bx = positions[i2] - positions[i0];
            float by = positions[i2 + 1] - positions[i0 + 1];
            float bz = positions[i2 + 2] - positions[i0 + 2];
            float nx = ay * bz - az * by;
            float ny = az * bx - ax * bz;
            float nz = ax * by - ay * bx;
            normals[i0] += nx;
            normals[i0 + 1] += ny;
            normals[i0 + 2] += nz;
            normals[i1] += nx;
            normals[i1 + 1] += ny;
            normals[i1 + 2] += nz;
            normals[i2] += nx;
            normals[i2 + 1] += ny;
            normals[i2 + 2] += nz;
        }
        for (int i = 0; i < vertexCount; i++) {
            int off = i * 3;
            float len = (float) Math.sqrt(normals[off] * normals[off]
                    + normals[off + 1] * normals[off + 1]
                    + normals[off + 2] * normals[off + 2]);
            if (len > 1e-6f) {
                float inv = 1.0f / len;
                normals[off] *= inv;
                normals[off + 1] *= inv;
                normals[off + 2] *= inv;
            }
        }
        setNormals(normals);
    }

    // ═══ Lumen Mesh Cards（Engine_Lumen_Plan §9.3/U1，P-E=C） ═══

    /**
     * Lumen Mesh Cards（导入期构建、随产物序列化；网格本地空间轴对齐矩形壳层）。
     *
     * <p>null / 空 = 无有效 card（构建失败 / 薄板 / 镂空），消费侧 hit lighting 回退
     * （计划 §9.6）。getter 不惰性算——重算是 {@link #recalculateCards()} 的显式动作，
     * 不藏进读取路径（与 bounds 惰性算的差别即此：bounds 可由顶点直接派生，
     * cards 是昂贵的射线构建）。</p>
     */
    public List<MeshCard> cards() {
        return cards;
    }

    /**
     * 显式重算 Mesh Cards（先例 {@link #recalculateNormals()}——运行时改内存实例；
     * 持久化走「保存 → 写回源 → 重导」）。
     *
     * @return 实际写入的 card 数（0 = 无有效层，cards 置 null）
     * @throws UnsupportedOperationException 拓扑非 TRIANGLE_LIST（构建不支持）
     */
    public int recalculateCards() {
        checkMutable();
        if (topology != PrimitiveTopology.TRIANGLE_LIST) {
            throw new UnsupportedOperationException(
                    "recalculateCards 暂只支持 TRIANGLE_LIST，实际拓扑: " + topology);
        }
        float[] positions = positions();
        if (positions == null) {
            throw new IllegalStateException("recalculateCards 需要 setPositions");
        }
        if (indices == null || indices.length == 0) {
            throw new IllegalStateException("recalculateCards 需要 setIndices（索引绘制路径）");
        }
        List<MeshCard> built = MeshCardBuilder.build(positions, indices);
        if (built.isEmpty()) {
            cards = null;
            return 0;
        }
        cards = built instanceof ArrayList<MeshCard> raw ? raw : new ArrayList<>(built);
        return cards.size();
    }

    /** 导入器装配期直写（同包；绕过 checkMutable 的构建失败置 null 口径由调用方保证） */
    void setCards(List<MeshCard> cards) {
        this.cards = cards == null || cards.isEmpty() ? null
                : (cards instanceof ArrayList<MeshCard> raw ? raw : new ArrayList<>(cards));
    }

    // ═══ 访问器 ═══

    /**
     * 顶点布局（上传后可用；VertexLayout 是不可变描述值，PSO 缓存键——
     * 公开语义同 Texture2D.format 元数据，非 GPU 句柄）。
     */
    public VertexLayout layout() {
        checkUploaded();
        return layout;
    }

    // ═══ 光追代理（Lumen-lite L2，render.rt 消费——顶点/索引缓冲 buffer_reference 直读用） ═══

    /** 顶点缓冲设备地址（上传后可用；创建即挂 SHADER_DEVICE_ADDRESS） */
    public long vertexBufferDeviceAddress() {
        checkUploaded();
        return vertexBuffer.deviceAddress();
    }

    /** 索引缓冲设备地址（上传后可用；UINT32 索引，与 BLAS 构建输入同一口径） */
    public long indexBufferDeviceAddress() {
        checkUploaded();
        return indexBuffer.deviceAddress();
    }

    /** 顶点 stride（字节，全 FLOAT 紧凑排列，上传后可用） */
    public int vertexStride() {
        checkUploaded();
        return layout.stride();
    }

    /** 指定内置属性在顶点缓冲里的字节偏移（-1 = 无该属性，上传后可用） */
    public int attributeByteOffset(VertexAttribute attribute) {
        checkUploaded();
        List<MeshAttributeData> canonical = canonicalAttributes();
        List<VertexLayout.Attribute> attrs = layout.attributes();
        for (int i = 0; i < canonical.size(); i++) {
            if (canonical.get(i).getName().equals(attribute.name())) {
                return attrs.get(i).offset();
            }
        }
        return -1;
    }

    /** 索引缓冲是否 16 位（buffer_reference 直读时按 uint 字拆半；体素化 compute uint 字读同口径） */
    public boolean indexIsUint16() {
        checkUploaded();
        return indexType == IndexType.UINT16;
    }

    /** 顶点数（上传前也可由 POSITION 推得） */
    public int vertexCount() {
        float[] positions = positions();
        // 上传后 CPU 副本默认释放（attributes 清空）：回退到上传期钉死的缓存值
        return positions == null ? uploadedVertexCount : positions.length / 3;
    }

    /**
     * 本地空间包围盒（POSITION 扫描缓存，Mesh.bounds 回归——碰撞档 §5）。
     *
     * <p>setPositions 即失效清除+有效数据即算（空/短数据 → null，不残留旧盒）；
     *  导入产物（read 不派生——红线 10 嵌套字段此时可未
     * populate）首次取时惰性计算（CPU 副本尚在）；MeshUpload 释放 CPU 副本前
     * 调用钉死。无 POSITION 且 CPU 副本已释放时返回 null。</p>
     */
    public Aabb getBounds() {
        if (bounds == null) {
            float[] positions = positions();
            if (positions != null && positions.length >= 3) {
                bounds = new Aabb().setFromPoints(positions);
            }
        }
        return bounds;
    }

    // ═══ 光追（P4-06 B2） ═══

    /**
     * 本网格的 BLAS（惰性构建、整网格一条几何；P4-06 B2）。
     *
     * <p>子网格不拆分成多条 BLAS（B3 求交可视化只需整体命中）；网格重新上传后必须先
     * {@link #disposeBlas()}。设备无光追能力时由 {@code createBlas} 显性抛错（红线 15），
     * 调用方应先用 {@code device.rayQueryEnabled()} 门控。</p>
     */
    public AccelerationStructure blas(Device device) {
        checkUploaded();
        if (blas != null) {
            return blas;
        }
        if (indexBuffer == null || indexCount < 3) {
            throw new IllegalStateException("网格无索引或索引数不足 3，不能建 BLAS");
        }
        if (indexCount % 3 != 0) {
            throw new IllegalStateException("索引数不是 3 的整数倍（非三角形列表？）: " + indexCount);
        }
        VertexLayout.Attribute position = null;
        for (VertexLayout.Attribute attribute : layout.attributes()) {
            if (attribute.location() == 0) {
                position = attribute;
                break;
            }
        }
        if (position == null || position.format() != Format.R32G32B32_SFLOAT) {
            throw new IllegalStateException(
                    "BLAS 需要 location0 的 POSITION 为 R32G32B32_SFLOAT，实际: "
                            + (position == null ? "缺失" : position.format()));
        }
        blas = device.createBlas(new BlasDesc(vertexBuffer, indexBuffer, layout.stride(),
                position.offset(), vertexCount(), indexCount, indexType));
        return blas;
    }

    /** 释放 BLAS（网格重新上传或销毁前调用；重复调用安全） */
    public void disposeBlas() {
        if (blas != null) {
            blas.dispose();
            blas = null;
        }
    }

    /**
     * 是否具备建 BLAS 的条件（P4-06 B2b 场景装配用）。看 GPU 侧索引缓冲——上传后默认
     * 释放 CPU 副本（indices 置 null），不能拿它判；BLAS 构建走顶点/索引缓冲设备地址。
     */
    public boolean hasTriangles() {
        return uploaded && indexBuffer != null && indexCount >= 3 && indexCount % 3 == 0;
    }

    // ═══ 包内共享（MeshUpload/MeshDraw 消费；勿跨包使用） ═══

    float[] positions() {
        return data(VertexAttribute.POSITION.name());
    }

    /** 按属性名取顶点数据（线性查找；Mesh 属性数为个位数），没有返回 null */
    float[] data(String name) {
        MeshAttributeData node = findAttribute(name);
        return node != null ? node.getData() : null;
    }

    /** 规范序属性节点列表（内置序在前，自定义按 name 字典序；缓存到下次 set） */
    List<MeshAttributeData> canonicalAttributes() {
        if (canonicalAttributes != null) {
            return canonicalAttributes;
        }
        Map<String, MeshAttributeData> customs = new TreeMap<>();
        List<MeshAttributeData> result = new ArrayList<>(attributes.size());
        for (VertexAttribute builtin : VertexAttribute.BUILTIN_ORDER) {
            MeshAttributeData node = findAttribute(builtin.name());
            if (node != null) {
                result.add(node);
            }
        }
        for (MeshAttributeData node : attributes) {
            if (!node.toVertexAttribute().isBuiltin()) {
                customs.put(node.getName(), node);
            }
        }
        result.addAll(customs.values());
        canonicalAttributes = Collections.unmodifiableList(result);
        return canonicalAttributes;
    }

    Buffer vertexBuffer() {
        checkUploaded();
        return vertexBuffer;
    }

    Buffer indexBuffer() {
        checkUploaded();
        return indexBuffer;
    }

    IndexType indexType() {
        checkUploaded();
        return indexType;
    }

    int indexCount() {
        checkUploaded();
        return indexCount;
    }

    // ═══ 内部 ═══

    private MeshAttributeData findAttribute(String name) {
        for (MeshAttributeData node : attributes) {
            if (node.getName().equals(name)) {
                return node;
            }
        }
        return null;
    }

    private int indexOfAttribute(String name) {
        for (int i = 0; i < attributes.size(); i++) {
            if (attributes.get(i).getName().equals(name)) {
                return i;
            }
        }
        return -1;
    }

    private void checkMutable() {
        if (uploaded) {
            throw new IllegalStateException("Mesh 已上传冻结，不可再修改（Engine_Assets_Design 2.1/2.7）");
        }
    }

    private void checkUploaded() {
        if (!uploaded) {
            throw new IllegalStateException("Mesh 未上传：先经 MeshUpload.upload(device, mesh)（lazy 由渲染系统触发）");
        }
    }
}
