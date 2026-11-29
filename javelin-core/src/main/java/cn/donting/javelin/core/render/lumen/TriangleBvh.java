package cn.donting.javelin.core.render.lumen;

import cn.donting.javelin.core.physics.Ray;

import java.util.ArrayList;
import java.util.List;

/**
 * CPU 三角形 BVH（Lumen Mesh Cards 构建求交器，Engine_Lumen_Plan.md §9.3/U0）。
 *
 * <p>构建：自顶向下中位数切分（按最大跨度轴排序取中位）——card 构建是离线一次性成本，
 * 切分质量要求低于路径追踪，SAH 不值得；叶子按 {@link #LEAF_MAX_TRIANGLES} 封口。
 * 求交：Möller–Trumbore + 显式栈遍历（零分配，热路径规矩）。</p>
 *
 * <p>t 契约同 {@link Ray}（direction 实长为单位、t&ge;0 半直线）；返回最近命中。
 * 单线程使用（对齐引擎主循环线程模型）。输入为网格本地空间三角形
 * （card 构建在本地空间做，实例变换由调用方在上层处理）。</p>
 */
public final class TriangleBvh {

    /** 叶子三角形数上限（card 构建的典型网格密度下，16 是遍历深度与叶子线性扫的平衡点） */
    private static final int LEAF_MAX_TRIANGLES = 16;
    /** 求交遍历栈深上限（中位切分树深 ~log2(N/16)，百万三角形也就 ~16 层；128 冗余安全） */
    private static final int MAX_DEPTH = 128;
    /** 浮点平行判定阈值（det 接近 0） */
    private static final float EPSILON = 1e-8f;

    // ── 构建产物 ──
    // nodeBounds: 每节点 6 float（min.xyz + max.xyz）
    // nodeMeta:   每节点 2 int——内部节点 {左子下标, 轴}；叶子节点 {~triStart, 三角形数}
    private final float[] nodeBounds;
    private final int[] nodeMeta;
    private final int nodeCount;
    /** 三角形顶点（每三角 9 float，按叶子归属重排） */
    private final float[] triangles;

    // ── 求交内部缓冲（单线程每查复用零分配） ──
    private final int[] stack = new int[MAX_DEPTH];
    private final float[] e1 = new float[3];
    private final float[] e2 = new float[3];
    private final float[] pvec = new float[3];
    private final float[] tvec = new float[3];
    private final float[] qvec = new float[3];

    private TriangleBvh(float[] nodeBounds, int[] nodeMeta, int nodeCount, float[] triangles) {
        this.nodeBounds = nodeBounds;
        this.nodeMeta = nodeMeta;
        this.nodeCount = nodeCount;
        this.triangles = triangles;
    }

    /**
     * 从网格数据构建（positions 每顶点 3 float；indices 每 3 个一组为三角形）。
     *
     * @throws IllegalArgumentException 三角形数为 0 或索引越界
     */
    public static TriangleBvh build(float[] positions, int[] indices) {
        int triCount = indices.length / 3;
        if (triCount == 0) {
            throw new IllegalArgumentException("三角形数为 0，无法构建 BVH");
        }
        for (int i : indices) {
            if (i < 0 || i * 3 + 2 >= positions.length) {
                throw new IllegalArgumentException("索引越界: " + i);
            }
        }
        // 先按原序展开三角形，再按构建窗口重排（重排在完整拷贝上做——避免分治窗口
        // 边写边读的覆盖竞态；离线一次性成本）
        float[] src = new float[triCount * 9];
        for (int t = 0; t < triCount; t++) {
            for (int v = 0; v < 3; v++) {
                int s = indices[t * 3 + v] * 3;
                int d = (t * 3 + v) * 3;
                src[d] = positions[s];
                src[d + 1] = positions[s + 1];
                src[d + 2] = positions[s + 2];
            }
        }
        int[] triOrder = new int[triCount];
        for (int t = 0; t < triCount; t++) {
            triOrder[t] = t;
        }
        Builder b = new Builder(src, triOrder);
        List<float[]> boundsList = new ArrayList<>();
        List<int[]> metaList = new ArrayList<>();
        b.buildNode(0, triCount, boundsList, metaList);
        // 重排落盘：按叶子窗口序把 src 拷进 triangles
        float[] triangles = new float[triCount * 9];
        for (int i = 0; i < triCount; i++) {
            System.arraycopy(src, triOrder[i] * 9, triangles, i * 9, 9);
        }
        int n = boundsList.size();
        float[] nodeBounds = new float[n * 6];
        int[] nodeMeta = new int[n * 2];
        for (int i = 0; i < n; i++) {
            System.arraycopy(boundsList.get(i), 0, nodeBounds, i * 6, 6);
            nodeMeta[i * 2] = metaList.get(i)[0];
            nodeMeta[i * 2 + 1] = metaList.get(i)[1];
        }
        return new TriangleBvh(nodeBounds, nodeMeta, n, triangles);
    }

    /**
     * 最近命中求交（半直线 t&ge;0；direction 不要求归一化，t 以其实长为单位）。
     *
     * @param hitOut 命中输出（复用传入实例；未命中时不写）
     * @return 命中 true / 未命中 false
     */
    public boolean intersect(Ray ray, Hit hitOut) {
        float ox = ray.getOrigin().x;
        float oy = ray.getOrigin().y;
        float oz = ray.getOrigin().z;
        float dx = ray.getDirection().x;
        float dy = ray.getDirection().y;
        float dz = ray.getDirection().z;
        // 1/direction 预算（slab 除转乘；零分量按 ±1e12 大数——零分量方向轴上的
        // 有限 slab 区间退化成 ±Inf 比较，恒通过，即「该轴不裁剪」）
        float invDx = Math.abs(dx) < 1e-12f ? (dx >= 0 ? 1e12f : -1e12f) : 1.0f / dx;
        float invDy = Math.abs(dy) < 1e-12f ? (dy >= 0 ? 1e12f : -1e12f) : 1.0f / dy;
        float invDz = Math.abs(dz) < 1e-12f ? (dz >= 0 ? 1e12f : -1e12f) : 1.0f / dz;

        float bestT = Float.MAX_VALUE;
        float bestU = 0.0f;
        float bestV = 0.0f;
        int bestTri = -1;

        int sp = 0;
        stack[sp++] = 0;   // 根节点
        while (sp > 0) {
            int node = stack[--sp];
            int b = node * 6;
            // ── slab AABB 测试 ──
            float t0 = (nodeBounds[b] - ox) * invDx;
            float t1 = (nodeBounds[b + 3] - ox) * invDx;
            float tNear = Math.min(t0, t1);
            float tFar = Math.max(t0, t1);
            t0 = (nodeBounds[b + 1] - oy) * invDy;
            t1 = (nodeBounds[b + 4] - oy) * invDy;
            tNear = Math.max(tNear, Math.min(t0, t1));
            tFar = Math.min(tFar, Math.max(t0, t1));
            t0 = (nodeBounds[b + 2] - oz) * invDz;
            t1 = (nodeBounds[b + 5] - oz) * invDz;
            tNear = Math.max(tNear, Math.min(t0, t1));
            tFar = Math.min(tFar, Math.max(t0, t1));
            if (tNear > tFar || tFar < 0.0f || tNear > bestT) {
                continue;   // 盒外 / 身后 / 已有更近命中
            }
            int m0 = nodeMeta[node * 2];
            if (m0 >= 0) {
                // 内部节点：meta = {左子下标, 右子下标}（递归构建下右子不一定紧跟左子——
                // 左子树内部还追加了自己的子孙，右子下标必须显式存）
                stack[sp++] = nodeMeta[node * 2 + 1];
                stack[sp++] = m0;
            } else {
                // 叶子：线性扫三角形
                int start = ~m0;
                int count = nodeMeta[node * 2 + 1];
                for (int t = start; t < start + count; t++) {
                    int tb = t * 9;
                    float r = mollerTrumbore(tb, ox, oy, oz, dx, dy, dz, bestT);
                    if (r >= 0.0f) {
                        bestT = r;
                        bestTri = t;
                        bestU = mtU;
                        bestV = mtV;
                    }
                }
            }
        }
        if (bestTri < 0) {
            return false;
        }
        hitOut.t = bestT;
        hitOut.u = bestU;
        hitOut.v = bestV;
        hitOut.triangleIndex = bestTri;
        hitOut.pointX = ox + dx * bestT;
        hitOut.pointY = oy + dy * bestT;
        hitOut.pointZ = oz + dz * bestT;
        return true;
    }

    /** Möller–Trumbore 最近命中输出（单线程副作用字段——省掉数组分配） */
    private float mtU;
    private float mtV;

    /** 单三角形求交（tb = 三角形顶点起始下标；返回 t，负 = 未命中/劣于 maxT） */
    private float mollerTrumbore(int tb, float ox, float oy, float oz,
                                 float dx, float dy, float dz, float maxT) {
        float ax = triangles[tb], ay = triangles[tb + 1], az = triangles[tb + 2];
        e1[0] = triangles[tb + 3] - ax;
        e1[1] = triangles[tb + 4] - ay;
        e1[2] = triangles[tb + 5] - az;
        e2[0] = triangles[tb + 6] - ax;
        e2[1] = triangles[tb + 7] - ay;
        e2[2] = triangles[tb + 8] - az;
        // p = d × e2
        pvec[0] = dy * e2[2] - dz * e2[1];
        pvec[1] = dz * e2[0] - dx * e2[2];
        pvec[2] = dx * e2[1] - dy * e2[0];
        float det = e1[0] * pvec[0] + e1[1] * pvec[1] + e1[2] * pvec[2];
        if (det > -EPSILON && det < EPSILON) {
            return -1.0f;   // 平行（含共面）
        }
        float invDet = 1.0f / det;
        tvec[0] = ox - ax;
        tvec[1] = oy - ay;
        tvec[2] = oz - az;
        float u = (tvec[0] * pvec[0] + tvec[1] * pvec[1] + tvec[2] * pvec[2]) * invDet;
        if (u < 0.0f || u > 1.0f) {
            return -1.0f;
        }
        // q = t × e1
        qvec[0] = tvec[1] * e1[2] - tvec[2] * e1[1];
        qvec[1] = tvec[2] * e1[0] - tvec[0] * e1[2];
        qvec[2] = tvec[0] * e1[1] - tvec[1] * e1[0];
        float v = (dx * qvec[0] + dy * qvec[1] + dz * qvec[2]) * invDet;
        if (v < 0.0f || u + v > 1.0f) {
            return -1.0f;
        }
        float t = (e2[0] * qvec[0] + e2[1] * qvec[1] + e2[2] * qvec[2]) * invDet;
        if (t < 0.0f || t >= maxT) {
            return -1.0f;
        }
        mtU = u;
        mtV = v;
        return t;
    }

    /** 三角形总数（{@link Hit#triangleIndex} 对应本类内部重排序） */
    public int triangleCount() {
        return triangles.length / 9;
    }

    /** 三角形顶点直读（每三角 9 float；card 构建读命中面数据用） */
    public float[] triangleVertices() {
        return triangles;
    }

    /** 命中结果（可变数据类，调用方持有复用） */
    public static final class Hit {
        /** 命中距离（direction 实长为单位） */
        public float t;
        /** 重心坐标 u/v（第 1/2 顶点权重；第 0 顶点 = 1-u-v） */
        public float u;
        public float v;
        /** 命中点（构建空间）坐标 */
        public float pointX;
        public float pointY;
        public float pointZ;
        /** 命中三角形序号（内部重排序；配合 {@link #triangleVertices} 读顶点） */
        public int triangleIndex;
    }

    /** 构建期辅助（triOrder 分治排序——只排 triOrder，不动三角形本体） */
    private static final class Builder {
        private final float[] triangles;
        private final int[] triOrder;
        /** 每三角形中心（中位切分排序键） */
        private final float[] centers;

        Builder(float[] triangles, int[] triOrder) {
            this.triangles = triangles;
            this.triOrder = triOrder;
            int n = triOrder.length;
            this.centers = new float[n * 3];
            for (int t = 0; t < n; t++) {
                int b = t * 9;
                centers[t * 3] = (triangles[b] + triangles[b + 3] + triangles[b + 6]) / 3.0f;
                centers[t * 3 + 1] = (triangles[b + 1] + triangles[b + 4] + triangles[b + 7]) / 3.0f;
                centers[t * 3 + 2] = (triangles[b + 2] + triangles[b + 5] + triangles[b + 8]) / 3.0f;
            }
        }

        /**
         * 递归构建节点（triStart/triCount 为 triOrder 活动窗口；节点按生成序追加）。
         *
         * @return 本节点下标
         */
        int buildNode(int triStart, int triCount, List<float[]> boundsList, List<int[]> metaList) {
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
            for (int i = triStart; i < triStart + triCount; i++) {
                int b = triOrder[i] * 9;
                for (int v = 0; v < 3; v++) {
                    float x = triangles[b + v * 3];
                    float y = triangles[b + v * 3 + 1];
                    float z = triangles[b + v * 3 + 2];
                    minX = Math.min(minX, x); maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y); maxY = Math.max(maxY, y);
                    minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
                }
            }
            int selfIndex = boundsList.size();
            boundsList.add(new float[]{minX, minY, minZ, maxX, maxY, maxZ});
            metaList.add(null);   // 占位，子节点建完回填

            if (triCount <= LEAF_MAX_TRIANGLES) {
                metaList.set(selfIndex, new int[]{~triStart, triCount});
                return selfIndex;
            }
            // 最大跨度轴
            int axis = 0;
            float spanX = maxX - minX, spanY = maxY - minY, spanZ = maxZ - minZ;
            if (spanY >= spanX && spanY >= spanZ) {
                axis = 1;
            } else if (spanZ >= spanX && spanZ >= spanY) {
                axis = 2;
            }
            sortByAxis(triStart, triStart + triCount, axis);
            int mid = triStart + triCount / 2;
            int left = buildNode(triStart, mid - triStart, boundsList, metaList);
            int right = buildNode(mid, triStart + triCount - mid, boundsList, metaList);
            metaList.set(selfIndex, new int[]{left, right});
            return selfIndex;
        }

        /** 窗口插入排序（按三角形中心轴值；离线构建，万级窗口成本可接受） */
        private void sortByAxis(int from, int to, int axis) {
            for (int i = from + 1; i < to; i++) {
                int t = triOrder[i];
                float key = centers[t * 3 + axis];
                int j = i - 1;
                while (j >= from && centers[triOrder[j] * 3 + axis] > key) {
                    triOrder[j + 1] = triOrder[j];
                    j--;
                }
                triOrder[j + 1] = t;
            }
        }
    }
}
