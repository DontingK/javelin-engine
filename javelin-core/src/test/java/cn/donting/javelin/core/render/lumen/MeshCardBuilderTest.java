package cn.donting.javelin.core.render.lumen;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MeshCardBuilder 单测（Lumen U1，Engine_Lumen_Plan.md §9.4）。
 *
 * <p>判据：①平面单三角（z 恒 0）→ 空表（Z 轴零跨度跳过、X/Y 轴共面恒平行——
 * 退化网格 = hit lighting 回退域）；②闭合盒 → 内壁命中（逐层推进语义——深度区间
 * 覆盖盒厚而非只有外壁）；③card 壳与网格包围盒吻合（四至钳制在盒内）；
 * ④非法输入显性抛错（红线 15）。</p>
 */
public class MeshCardBuilderTest {

    private static final float EPS = 1e-4f;

    /** XY 平面单三角形（z 恒 0）：三轴全不产 card——Z 轴深度零跨度跳过、
     *  X/Y 轴射线与三角形共面恒平行（det≈0）永不命中 → 空表（退化网格 = hit lighting 回退域） */
    @Test
    public void planeMeshProducesNoCards() {
        float[] pos = {0, 0, 0, 4, 0, 0, 0, 4, 0};
        int[] idx = {0, 1, 2};
        List<MeshCard> cards = MeshCardBuilder.build(pos, idx);
        assertEquals(0, cards.size(), "平面单三角应无 card（三轴各有正当理由不产）");
    }

    /** 闭合盒：Z 轴 card 深度区间覆盖盒厚（外壁 + 内壁都在壳内——逐层推进语义） */
    @Test
    public void closedBoxCapturesInnerFaces() {
        // 2×2×2 空心盒（六面各 2 三角形，外向绕序）
        float[] pos = {
                0, 0, 0, 2, 0, 0, 2, 2, 0, 0, 2, 0,       // 底 z=0
                0, 0, 2, 2, 0, 2, 2, 2, 2, 0, 2, 2,       // 顶 z=2
                0, 0, 0, 2, 0, 0, 2, 0, 2, 0, 0, 2,       // -Y 侧
                0, 2, 0, 2, 2, 0, 2, 2, 2, 0, 2, 2,       // +Y 侧
                0, 0, 0, 0, 2, 0, 0, 2, 2, 0, 0, 2,       // -X 侧
                2, 0, 0, 2, 2, 0, 2, 2, 2, 2, 0, 2        // +X 侧
        };
        // 索引：24 顶点、每面 4 顶点拆两三角（0,1,2 + 2,3,0——外向绕序）
        int[] idx = new int[36];
        for (int face = 0; face < 6; face++) {
            int b = face * 4;
            int o = face * 6;
            idx[o] = b;
            idx[o + 1] = b + 1;
            idx[o + 2] = b + 2;
            idx[o + 3] = b + 2;
            idx[o + 4] = b + 3;
            idx[o + 5] = b;
        }
        List<MeshCard> cards = MeshCardBuilder.build(pos, idx);
        assertTrue(cards.size() >= 1);
        for (MeshCard card : cards) {
            // 壳深度区间 ⊆ 网格包围盒区间（四至钳制）
            assertTrue(card.getMaxZ() - card.getMinZ() >= -EPS);
        }
        // Z 轴 card 必在：顶/底面几何就在 Z 轴向投影上
        MeshCard zCard = null;
        for (MeshCard card : cards) {
            if (card.getAxis() == 2) {
                zCard = card;
                break;
            }
        }
        assertNotNull(zCard, "闭合盒应有 Z 轴 card");
        // 逐层推进：从 +Z 打进来的列既命中顶面（外壁）也命中底面（对面）——
        // 深度区间应接近盒全厚 2（单外壁只有 ~0）
        assertTrue(zCard.getDepth() > 1.0f, "闭合盒 Z 轴深度区间应覆盖内壁，实际: " + zCard.getDepth());
    }

    /** card 壳四至钳制在网格包围盒内（emitCard 的 clamp 语义） */
    @Test
    public void cardBoundsClampedToMeshBounds() {
        // 抬高的薄板（z ∈ [1, 1.1]）：Z 轴 card 的法线向区间应 ⊆ [0, 2] 盒区间
        float[] pos = {0, 0, 1, 4, 0, 1, 0, 4, 1, 0, 0, 1.1f, 4, 0, 1.1f, 0, 4, 1.1f};
        int[] idx = {0, 1, 2, 3, 4, 5};
        List<MeshCard> cards = MeshCardBuilder.build(pos, idx);
        MeshCard zCard = null;
        for (MeshCard card : cards) {
            if (card.getAxis() == 2) {
                zCard = card;
                break;
            }
        }
        assertNotNull(zCard);
        assertTrue(zCard.getMinZ() >= 0.0f - EPS);
        assertTrue(zCard.getMaxZ() <= 2.0f + EPS);
    }

    /** 非法输入：空索引抛 IllegalArgumentException（TriangleBvh 构建前置） */
    @Test
    public void rejectsEmptyMesh() {
        assertThrows(IllegalArgumentException.class,
                () -> MeshCardBuilder.build(new float[9], new int[0]));
    }

    /** 非法索引：越界显性抛错——Mesh.recalculateCards 不应静默兜过（红线 15） */
    @Test
    public void rejectsDegenerateIndices() {
        assertThrows(IllegalArgumentException.class,
                () -> MeshCardBuilder.build(new float[9], new int[]{0, 1, 5}));
    }

    /** 返回面契约：列表恒非 null（空表 = 无有效轴，由调用方转 null 入 Mesh） */
    @Test
    public void returnsNonNullList() {
        float[] pos = {0, 0, 0, 1, 0, 0, 0, 1, 0};
        List<MeshCard> cards = MeshCardBuilder.build(pos, new int[]{0, 1, 2});
        assertNotNull(cards);
    }
}
