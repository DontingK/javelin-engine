package cn.donting.javelin.core.render.lumen;

import cn.donting.javelin.core.physics.Ray;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

/**
 * Mesh Cards 构建器（Engine_Lumen_Plan §9.3/U1，P-E=C：导入期算好随 Mesh 产物落盘）。
 *
 * <p>每轴一张 card：从轴正侧起，每 XY texel 打「1 主 + 4 抖动」射线并<b>沿轴逐层推进</b>
 * （命中后越过命中点续查，UE 同款——只取最近命中会漏掉闭合盒内壁，正是 Cornell
 * 验收要抓的面）；命中统计覆盖率与深度全跨度。覆盖率低于阈值的轴丢弃。
 * texel 级深度/反照率不在此算——那是 U2 Card Capture 运行期现画的，card 只存壳
 * （轴、四至、分辨率、深度区间）。</p>
 *
 * <p>与 UE 的差别（起步档，计划已注明）：抖动 5 条 vs UE 32 条；一层覆盖整 mesh
 * 不做 WeightedCoverage 聚类切多 card——薄壁内/外面在逐层推进下同列都命中，
 * 壳层深度区间天然含双侧。单线程（对齐引擎主循环线程模型）。</p>
 */
public final class MeshCardBuilder {

    /** card 层数上限（UE 同档预算 12；逐层推进下常规网格每轴 1 张，余量给聚类细分后置） */
    public static final int MAX_CARDS = 12;
    /** 每 texel 射线数：1 主 + 4 抖动 */
    private static final int JITTER_RAYS = 5;
    /** 单射线沿轴推进的命中层上限（闭合盒一列最多「外壁+内壁×2」几层；8 冗余安全） */
    private static final int MAX_LAYERS = 8;
    /** 轴保留的最低覆盖率（命中 texel 占比；低于即整轴丢弃——薄壁掠射轴常态） */
    private static final float MIN_AXIS_COVERAGE = 0.02f;
    /** 捕获分辨率目标 texel 尺寸（本地单位；pow2 取整向上） */
    private static final float TARGET_TEXEL_SIZE = 0.25f;
    /** 捕获分辨率上限（单 card 上限 512——计划 §9.3；&gt;{@code SurfacePageAllocator.PAGE_SIZE}
     *  的 card 装载需多页拼接，归 U2 页分配器扩展） */
    private static final int MAX_RESOLUTION = 512;
    /** 最小分辨率（再小的网格也保 4 texel，避免空 card） */
    private static final int MIN_RESOLUTION = 4;

    private MeshCardBuilder() {

    }

    /**
     * 构建一组 card（网格本地空间；每轴至多一张）。
     *
     * @return card 列表（可能为空 = 无有效轴，如无三角形网格）；调用方置 null 入 Mesh
     * @throws IllegalArgumentException 三角形数为 0 / 索引越界（TriangleBvh 构建）
     */
    public static List<MeshCard> build(float[] positions, int[] indices) {
        TriangleBvh bvh = TriangleBvh.build(positions, indices);
        List<MeshCard> cards = new ArrayList<>(3);
        for (int axis = 0; axis < 3 && cards.size() < MAX_CARDS; axis++) {
            buildAxis(bvh, axis, cards);
        }
        return cards;
    }

    /** 单轴试建：全跨度 → 分辨率 → 逐 texel 探测 → 覆盖率达标产出一张 card */
    private static void buildAxis(TriangleBvh bvh, int axis, List<MeshCard> out) {
        float[] bounds = meshBounds(bvh.triangleVertices());
        // card 平面两轴：U 取跨度更大的一轴（texel 更均匀）
        int axisU = (axis == 0) ? 1 : 0;
        int axisV = (axis == 2) ? 1 : 2;
        float spanU = bounds[3 + axisU] - bounds[axisU];
        float spanV = bounds[3 + axisV] - bounds[axisV];
        if (spanU < spanV) {
            int t = axisU;
            axisU = axisV;
            axisV = t;
        }
        float depthSpan = bounds[3 + axis] - bounds[axis];
        if (depthSpan <= 0.0f) {
            return;   // 平面网格在该轴无跨度（如 XY 平面之于 Z 轴）——本轴无 card
        }
        int resolution = resolutionFor(Math.max(spanU, spanV));

        // 从轴正侧探测（方向确定：单向即覆盖该轴全部表面——逐层推进含背面）
        float gate = bounds[3 + axis] + depthSpan * 0.05f;
        float rayLen = depthSpan * 1.1f + 1e-4f;
        float minU = bounds[axisU];
        float minV = bounds[axisV];

        Ray ray = new Ray();
        TriangleBvh.Hit hit = new TriangleBvh.Hit();
        int hitTexels = 0;
        float minT = Float.MAX_VALUE;
        float maxT = -Float.MAX_VALUE;
        for (int ty = 0; ty < resolution; ty++) {
            for (int tx = 0; tx < resolution; tx++) {
                boolean cellHit = false;
                for (int j = 0; j < JITTER_RAYS && !cellHit; j++) {
                    float du = (j == 0) ? 0.5f : frac(j * 0.397f);
                    float dv = (j == 0) ? 0.5f : frac(j * 0.618f);
                    float u = minU + (tx + du) / resolution * spanU;
                    float v = minV + (ty + dv) / resolution * spanV;
                    // 沿轴逐层推进：命中后按世界距离越过去续查（hit.t 以 direction
                    // 实长为单位（TriangleBvh t 契约），须乘 rayLen 换算；步进用 texel
                    // 半宽而非微量——微量会让起点永远压在前一命中面上方、芝诺式重复命中同一层
                    float march = gate;
                    float step = Math.max(spanU, spanV) / resolution * 0.5f;
                    for (int layer = 0; layer < MAX_LAYERS; layer++) {
                        setRay(ray, axis, axisU, axisV, march, u, v, rayLen);
                        if (!bvh.intersect(ray, hit)) {
                            break;
                        }
                        cellHit = true;
                        // 世界距离 = t × direction 实长
                        float dist = hit.t * rayLen;
                        minT = Math.min(minT, gate - dist);
                        maxT = Math.max(maxT, gate - dist);
                        march = march - dist - step;
                    }
                }
                if (cellHit) {
                    hitTexels++;
                }
            }
        }
        if (hitTexels == 0) {
            return;
        }
        float coverage = hitTexels / (float) (resolution * resolution);
        if (coverage < MIN_AXIS_COVERAGE) {
            return;   // 整轴丢弃
        }
        // minT/maxT 已是「沿 −axis 从 gate 到命中点的世界距离」：命中坐标 = gate − dist；
        // 覆盖最近/最远命中后钳制在网格包围盒内（gate 在盒外 5%，命中恒在盒内）
        float lo = clamp(bounds[axis], bounds[3 + axis], gate - maxT);
        float hi = clamp(bounds[axis], bounds[3 + axis], gate - minT);
        // 四至：平面两轴保持全跨度，法线轴收敛到命中跨度
        out.add(new MeshCard(axis, true, axisU,
                axis == 0 ? lo : bounds[0],
                axis == 1 ? lo : bounds[1],
                axis == 2 ? lo : bounds[2],
                axis == 0 ? hi : bounds[3],
                axis == 1 ? hi : bounds[4],
                axis == 2 ? hi : bounds[5],
                resolution, Math.max(1e-4f, hi - lo)));
    }

    /** 网格全跨度（三角形顶点扫；构建一次性成本） */
    private static float[] meshBounds(float[] triangles) {
        float[] bounds = new float[6];
        bounds[0] = bounds[1] = bounds[2] = Float.MAX_VALUE;
        bounds[3] = bounds[4] = bounds[5] = -Float.MAX_VALUE;
        for (int i = 0; i < triangles.length; i += 3) {
            bounds[0] = Math.min(bounds[0], triangles[i]);
            bounds[3] = Math.max(bounds[3], triangles[i]);
            bounds[1] = Math.min(bounds[1], triangles[i + 1]);
            bounds[4] = Math.max(bounds[4], triangles[i + 1]);
            bounds[2] = Math.min(bounds[2], triangles[i + 2]);
            bounds[5] = Math.max(bounds[5], triangles[i + 2]);
        }
        return bounds;
    }

    /** 分辨率：跨度 / 目标 texel 尺寸 → pow2 向上取整，钳 [4, 512] */
    private static int resolutionFor(float span) {
        if (span <= 0.0f) {
            return MIN_RESOLUTION;
        }
        int raw = (int) Math.ceil(span / TARGET_TEXEL_SIZE);
        int pow2 = MIN_RESOLUTION;
        while (pow2 < raw && pow2 < MAX_RESOLUTION) {
            pow2 <<= 1;
        }
        return Math.min(pow2, MAX_RESOLUTION);
    }

    /** 按轴组装射线（零分配复用传入 Ray；base = 法线轴起点、u/v = 平面两轴坐标） */
    private static void setRay(Ray ray, int axis, int axisU, int axisV,
                               float base, float u, float v, float len) {
        Vector3f origin = ray.getOrigin();
        Vector3f dir = ray.getDirection();
        origin.set(0, 0, 0);
        dir.set(0, 0, 0);
        setComponent(origin, axis, base);
        setComponent(origin, axisU, u);
        setComponent(origin, axisV, v);
        setComponent(dir, axis, -len);   // 恒从轴正侧向负侧推进
    }

    private static void setComponent(Vector3f vec, int axis, float value) {
        switch (axis) {
            case 0 -> vec.x = value;
            case 1 -> vec.y = value;
            default -> vec.z = value;
        }
    }

    private static float clamp(float lo, float hi, float v) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float frac(float v) {
        return v - (float) Math.floor(v);
    }
}
