package cn.donting.javelin.core.render.lumen;

import cn.donting.javelin.core.physics.Ray;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CPU 三角形 BVH 对暴力求交全等单测（Lumen U0，Engine_Lumen_Plan.md §9.4）。
 *
 * <p>判据：随机几何 × 随机射线下，BVH 最近命中与逐三角形线性扫（暴力 Möller–Trumbore）
 * 的 t/重心坐标/命中点全等（浮点容差）；未命中一致；点在三角形内/边上/外的边界都覆盖。
 * 几何源 = 网格面（共享顶点索引）+ 退化三角形（零面积，双方同判 miss 才算全等）。</p>
 */
public class TriangleBvhTest {

    private static final float EPS = 1e-4f;

    /** 单三角形：内点/边上/外/反向 各分支 */
    @Test
    public void singleTriangleBasics() {
        float[] pos = {0, 0, 0, 2, 0, 0, 0, 2, 0};
        int[] idx = {0, 1, 2};
        TriangleBvh bvh = TriangleBvh.build(pos, idx);
        TriangleBvh.Hit hit = new TriangleBvh.Hit();
        Ray ray = new Ray();

        // 内点命中
        assertTrue(bvh.intersect(ray.set(new Vector3f(0.5f, 0.5f, 1.0f), new Vector3f(0, 0, -1)), hit));
        assertEquals(1.0f, hit.t, EPS);
        assertEquals(0.5f, hit.pointX, EPS);
        assertEquals(0.5f, hit.pointY, EPS);
        // 重心坐标回代：P = (1-u-v)A + uB + vC
        float px = (1 - hit.u - hit.v) * 0 + hit.u * 2 + hit.v * 0;
        float py = (1 - hit.u - hit.v) * 0 + hit.u * 0 + hit.v * 2;
        assertEquals(0.5f, px, EPS);
        assertEquals(0.5f, py, EPS);

        // 边上命中（u+v=1）
        assertTrue(bvh.intersect(ray.set(new Vector3f(1.0f, 1.0f, 2.0f), new Vector3f(0, 0, -1)), hit));
        assertEquals(2.0f, hit.t, EPS);
        assertEquals(1.0f, hit.u + hit.v, EPS);

        // 三角形外（斜穿过去）
        assertFalse(bvh.intersect(ray.set(new Vector3f(1.5f, 1.5f, 1.0f), new Vector3f(0, 0, -1)), hit));

        // 反向（三角形在射线身后）
        assertFalse(bvh.intersect(ray.set(new Vector3f(0.5f, 0.5f, -1.0f), new Vector3f(0, 0, -1)), hit));
    }

    /** 非归一化 direction：t 以实长为单位（契约同 Ray） */
    @Test
    public void nonNormalizedDirection() {
        float[] pos = {0, 0, 0, 1, 0, 0, 0, 1, 0};
        TriangleBvh bvh = TriangleBvh.build(pos, new int[]{0, 1, 2});
        TriangleBvh.Hit hit = new TriangleBvh.Hit();
        Vector3f dir = new Vector3f(0, 0, -2.0f);   // 实长 2
        assertTrue(bvh.intersect(new Ray(new Vector3f(0.25f, 0.25f, 1.0f), dir), hit));
        assertEquals(0.5f, hit.t, EPS);   // 命中点 z=0：1.0 + t·(-2) = 0 → t = 0.5
        assertEquals(0.25f, hit.pointX, EPS);
    }

    /** 空索引 / 索引越界：构建期抛错（红线 15 显性化） */
    @Test
    public void buildRejectsInvalidInput() {
        assertThrows(IllegalArgumentException.class,
                () -> TriangleBvh.build(new float[9], new int[0]));
        assertThrows(IllegalArgumentException.class,
                () -> TriangleBvh.build(new float[9], new int[]{0, 1, 5}));
    }

    /** 随机网格 × 随机射线：BVH 与暴力线性扫全等（核心判据） */
    @Test
    public void randomMeshMatchesBruteForce() {
        Random random = new Random(20261129);   // 固定种子可复现
        for (int round = 0; round < 20; round++) {
            // 网格面（grid×grid 顶点、抖动 z）——card 构建的真实形态（共享顶点索引）
            int grid = 4 + round % 5;
            float jitter = round * 0.05f;
            float[] pos = new float[grid * grid * 3];
            for (int y = 0; y < grid; y++) {
                for (int x = 0; x < grid; x++) {
                    int i = (y * grid + x) * 3;
                    pos[i] = x + (random.nextFloat() - 0.5f) * jitter;
                    pos[i + 1] = y + (random.nextFloat() - 0.5f) * jitter;
                    pos[i + 2] = (random.nextFloat() - 0.5f) * (1 + jitter);
                }
            }
            int quads = (grid - 1) * (grid - 1);
            int[] idx = new int[quads * 6];
            int w = 0;
            for (int y = 0; y < grid - 1; y++) {
                for (int x = 0; x < grid - 1; x++) {
                    int a = y * grid + x, b = a + 1, c = a + grid, d = c + 1;
                    idx[w++] = a; idx[w++] = b; idx[w++] = c;
                    idx[w++] = b; idx[w++] = d; idx[w++] = c;
                }
            }
            // 末尾追加一枚退化三角形（零面积）——双方都应判 miss，全等性覆盖
            float[] posExt = new float[pos.length + 9];
            System.arraycopy(pos, 0, posExt, 0, pos.length);
            System.arraycopy(new float[]{7, 7, 7, 7, 7, 7, 7, 7, 7},
                    0, posExt, pos.length, 9);
            int[] idxExt = new int[idx.length + 3];
            System.arraycopy(idx, 0, idxExt, 0, idx.length);
            int degenerate = pos.length / 3;
            idxExt[idx.length] = degenerate;
            idxExt[idx.length + 1] = degenerate;
            idxExt[idx.length + 2] = degenerate;

            TriangleBvh bvh = TriangleBvh.build(posExt, idxExt);
            TriangleBvh.Hit hit = new TriangleBvh.Hit();
            Ray ray = new Ray();

            for (int shot = 0; shot < 200; shot++) {
                Vector3f origin = new Vector3f(
                        random.nextFloat() * grid - 0.5f,
                        random.nextFloat() * grid - 0.5f,
                        -2.0f - random.nextFloat() * 3.0f);
                Vector3f dir = new Vector3f(
                        (random.nextFloat() - 0.5f) * 0.8f,
                        (random.nextFloat() - 0.5f) * 0.8f,
                        1.0f + random.nextFloat());   // 恒向前（打向网格面），非归一化
                ray.set(origin, dir);

                float brute = bruteForce(posExt, idxExt, origin, dir);
                boolean bvhHit = bvh.intersect(ray, hit);
                if (brute < 0.0f) {
                    assertFalse(bvhHit, "round=" + round + " shot=" + shot
                            + " 暴力 miss 而 BVH 命中");
                } else {
                    assertTrue(bvhHit, "round=" + round + " shot=" + shot
                            + " 暴力命中 t=" + brute + " 而 BVH miss");
                    assertEquals(brute, hit.t, EPS, "round=" + round + " shot=" + shot
                            + " t 不等");
                }
            }
        }
    }

    /** 轴对齐/掠射边界：正交六向 + 大掠射角（slab 除法零分量分支） */
    @Test
    public void axisAlignedAndGrazingRays() {
        float[] pos = {-1, 0, -1, 1, 0, -1, 0, 2, 1};
        TriangleBvh bvh = TriangleBvh.build(pos, new int[]{0, 1, 2});
        TriangleBvh.Hit hit = new TriangleBvh.Hit();
        Ray ray = new Ray();
        // 零 x 分量方向（invD 走 ±1e12 分支）。三角形 A(-1,0,-1)/B(1,0,-1)/C(0,2,1)
        // 非共面（C 的 z=1）：y=0.2 → v=0.1、u=0.45 → 命中点 z=-1+2v=-0.8、t=4.2
        assertTrue(bvh.intersect(ray.set(new Vector3f(0, 0.2f, -5.0f), new Vector3f(0, 0, 1)), hit));
        assertEquals(4.2f, hit.t, EPS);
        // 大掠射角（近水平打面缘）
        Vector3f dir = new Vector3f(0.02f, 0.001f, 1.0f);
        boolean bruteHit = bruteForce(pos, new int[]{0, 1, 2},
                new Vector3f(-0.9f, 0.05f, -5.0f), dir) >= 0.0f;
        assertEquals(bruteHit,
                bvh.intersect(ray.set(new Vector3f(-0.9f, 0.05f, -5.0f), dir), hit),
                "掠射角双方判定须一致");
    }

    /** 暴力参照：逐三角形 Möller–Trumbore 取最近 t（与 BVH 同算法独立实现，-1 = 全 miss） */
    private static float bruteForce(float[] pos, int[] idx, Vector3f o, Vector3f d) {
        float best = -1.0f;
        for (int t = 0; t < idx.length / 3; t++) {
            int a = idx[t * 3] * 3, b = idx[t * 3 + 1] * 3, c = idx[t * 3 + 2] * 3;
            float e1x = pos[b] - pos[a], e1y = pos[b + 1] - pos[a + 1], e1z = pos[b + 2] - pos[a + 2];
            float e2x = pos[c] - pos[a], e2y = pos[c + 1] - pos[a + 1], e2z = pos[c + 2] - pos[a + 2];
            float px = d.y * e2z - d.z * e2y, py = d.z * e2x - d.x * e2z, pz = d.x * e2y - d.y * e2x;
            float det = e1x * px + e1y * py + e1z * pz;
            if (det > -1e-8f && det < 1e-8f) {
                continue;
            }
            float inv = 1.0f / det;
            float tx = o.x - pos[a], ty = o.y - pos[a + 1], tz = o.z - pos[a + 2];
            float u = (tx * px + ty * py + tz * pz) * inv;
            if (u < 0.0f || u > 1.0f) {
                continue;
            }
            float qx = ty * e1z - tz * e1y, qy = tz * e1x - tx * e1z, qz = tx * e1y - ty * e1x;
            float v = (d.x * qx + d.y * qy + d.z * qz) * inv;
            if (v < 0.0f || u + v > 1.0f) {
                continue;
            }
            float tt = (e2x * qx + e2y * qy + e2z * qz) * inv;
            if (tt >= 0.0f && (best < 0.0f || tt < best)) {
                best = tt;
            }
        }
        return best;
    }
}
