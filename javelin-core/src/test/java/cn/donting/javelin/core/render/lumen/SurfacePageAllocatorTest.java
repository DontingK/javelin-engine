package cn.donting.javelin.core.render.lumen;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SurfacePageAllocator / CardPageTable 单测（Lumen U1，Engine_Lumen_Plan.md §9.4）。
 *
 * <p>判据：①槽 UV 区间不重叠（同页同尺寸光栅序 + 跨页不交）；②页容量边界
 * （页满开新页 / atlas 满整页淘汰）；③满载淘汰优先淘汰最远桶（bucket 语义）；
 * ④淘汰后旧槽句柄经页世代判废（CardPageTable Entry.valid）；⑤非法尺寸/
 * 非法 atlas 边长显性抛错（红线 15）。</p>
 */
public class SurfacePageAllocatorTest {

    /** 同页光栅序分配：同尺寸槽 UV 互不重叠、单页恰好装满（128/32=4×4=16 槽） */
    @Test
    public void sameSizeSlotsDoNotOverlap() {
        SurfacePageAllocator allocator = new SurfacePageAllocator(SurfacePageAllocator.PAGE_SIZE);
        int slotsPerPage = 16;   // 128/32 × 128/32
        float[][] rects = new float[slotsPerPage][];
        for (int i = 0; i < slotsPerPage; i++) {
            SurfacePageAllocator.Slot s = allocator.allocate(32, 32, 0);
            rects[i] = new float[]{s.u0, s.v0, s.u1, s.v1};
        }
        for (int i = 0; i < slotsPerPage; i++) {
            for (int j = i + 1; j < slotsPerPage; j++) {
                boolean overlap = rects[i][0] < rects[j][2] && rects[j][0] < rects[i][2]
                        && rects[i][1] < rects[j][3] && rects[j][1] < rects[i][3];
                assertTrue(!overlap, "槽 " + i + " 与 " + j + " 重叠");
            }
        }
        // 16 槽恰好装满 1 页（第 16 次开新页的话 activePageCount 会是 2）
        assertEquals(1, allocator.activePageCount());
    }

    /** 页满开新页；atlas 满从最大桶整页淘汰后仍可分配 */
    @Test
    public void evictsFarthestBucketWhenFull() {
        // 4 页 atlas（256² = 2×2 页阵）：每页装 4 个 64×64 槽
        SurfacePageAllocator allocator = new SurfacePageAllocator(SurfacePageAllocator.PAGE_SIZE * 2);
        assertEquals(4, allocator.totalPages());
        // 近桶（0）占满 3 页
        for (int i = 0; i < 12; i++) {
            assertNotNull(allocator.allocate(64, 64, 0));
        }
        // 远桶（3）占满最后 1 页（远桶单页——整页淘汰的目标确定）
        SurfacePageAllocator.Slot farSlot = null;
        for (int i = 0; i < 4; i++) {
            farSlot = allocator.allocate(64, 64, 3);
            assertNotNull(farSlot);
        }
        assertEquals(4, allocator.activePageCount());
        // 再分配：无空闲页 → 整页淘汰（远桶页被回收，页世代 +1）
        SurfacePageAllocator.Slot evicted = allocator.allocate(64, 64, 0);
        assertNotNull(evicted);
        assertEquals(1, allocator.currentGeneration());
        // 旧远桶槽句柄判废：其页世代已推进
        Integer gen = allocator.pageGenerationOf(farSlot.page);
        assertNotNull(gen);
        assertTrue(gen > farSlot.pageGeneration, "被淘汰页的世代应已推进");
    }

    /** CardPageTable：登记/查询/摘除 + 淘汰世代判废 */
    @Test
    public void pageTableTracksAndInvalidates() {
        SurfacePageAllocator allocator = new SurfacePageAllocator(SurfacePageAllocator.PAGE_SIZE * 2);
        CardPageTable table = new CardPageTable();
        // 近桶 12 槽（3 页）+ 远桶 4 槽（1 页）占满 4 页 atlas
        for (int i = 0; i < 12; i++) {
            table.put("meshA", i, allocator.allocate(64, 64, 0));
        }
        for (int i = 0; i < 4; i++) {
            table.put("meshB", i, allocator.allocate(64, 64, 3));
        }
        assertEquals(16, table.size());
        assertNotNull(table.get("meshA", 0));
        assertTrue(table.get("meshB", 3).valid(allocator));
        // atlas 满再分配 → 远桶整页淘汰：meshB 的槽全部判废，meshA 不受影响
        assertNotNull(allocator.allocate(64, 64, 0));
        assertNull(table.get("meshA", 99));
        // meshB 槽世代判废（Entry.valid = false），meshA 槽仍有效
        for (int i = 0; i < 4; i++) {
            CardPageTable.Entry e = table.get("meshB", i);
            assertTrue(!e.valid(allocator), "远桶被整页淘汰，槽应判废");
        }
        for (int i = 0; i < 12; i++) {
            assertTrue(table.get("meshA", i).valid(allocator), "近桶页未被淘汰，槽应仍有效");
        }
        // 单 mesh 摘除
        table.removeAll("meshA");
        assertEquals(4, table.size());
        table.clear();
        assertEquals(0, table.size());
    }

    /** 非法输入：atlas 边长非页整数倍 / 非 pow2 尺寸 / 超页尺寸 / 负桶——显性抛错 */
    @Test
    public void rejectsInvalidArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> new SurfacePageAllocator(100));
        assertThrows(IllegalArgumentException.class,
                () -> new SurfacePageAllocator(0));
        SurfacePageAllocator allocator = new SurfacePageAllocator(SurfacePageAllocator.PAGE_SIZE);
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocate(48, 32, 0));   // 非 2 的幂
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocate(256, 32, 0));  // 超 PAGE_SIZE
        assertThrows(IllegalArgumentException.class,
                () -> allocator.allocate(32, 32, -1));  // 负桶
        assertThrows(IllegalArgumentException.class,
                () -> new CardPageTable().put(null, 0, allocator.allocate(32, 32, 0)));
        assertThrows(IllegalArgumentException.class,
                () -> new CardPageTable().put("mesh", 0, null));
    }
}
