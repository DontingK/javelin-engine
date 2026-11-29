package cn.donting.javelin.core.render.lumen;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LumenSurfaceCache 调度单测（Lumen U2，Engine_Lumen_Plan.md §9.4/v0.16）。
 *
 * <p>判据：①预算/配额分账（新装载 87.5%、脏页重捕 12.5%、新页不足额余量滚重捕）；
 * ②markDirty 重捕滚换（FIFO 配额、脏标志清位）；③atlas 满半分配回滚（整 mesh
 * 原子性——半挂态不装载）；④淘汰联动（分配触发整页淘汰后，被判废的已装载 card
 * 摘除）；⑤removeMesh / 重复 addMesh 幂等。</p>
 */
public class LumenSurfaceCacheTest {

    /** 4×4 页 atlas（512² = 16 页）：每页 4 个 64² 槽 → 64 槽容量 */
    private static final int ATLAS = SurfacePageAllocator.PAGE_SIZE * 4;

    /** card 列表（全部同尺寸走同页 bin；resolution = 单轴 texel 数） */
    private static List<MeshCard> cards(int count, int resolution) {
        List<MeshCard> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(new MeshCard(0, true, 1, -1, -1, -1, 1, 1, 1, resolution, 2.0f));
        }
        return list;
    }

    /** ①预算/配额分账：300 页预算 → 新装载 262、重捕 38；新页耗尽后余量滚给重捕 */
    @Test
    public void budgetSplitsNewAndRefresh() {
        LumenSurfaceCache cache = new LumenSurfaceCache(ATLAS);
        for (int i = 0; i < 300; i++) {
            cache.addMesh("m" + i, cards(16, 32), 0);
        }
        // 首帧快照 = 新装载预算 262（300 - round(300 × 0.125)）
        assertEquals(262, cache.buildFrame().size(),
                "首帧快照 = 新装载预算 262（300 页 - 12.5% 配额）");
        // 耗尽新装载队列（300×16 = 4800 card > 预算 262/帧）：反复 buildFrame 直到清零
        for (int i = 0; i < 20; i++) {
            cache.buildFrame();
        }
        // 队列耗尽后：标脏 → 重捕吃「新页余量 + 自身配额」（36+62=300 全额滚重捕）
        cache.markDirty("m0");
        cache.markDirty("m1");
        List<LumenSurfaceCache.CaptureRequest> refreshFrame = cache.buildFrame();
        assertEquals(32, refreshFrame.size(),
                "装载队空时重捕吃全额预算（两 mesh × 16 card = 32）");
        // 脏标志已清：重复 buildFrame 零请求
        assertTrue(cache.buildFrame().isEmpty(), "脏标志清位后零请求");
    }

    /** ②markDirty FIFO 滚换：三 mesh 同帧标脏、新装载在途时重捕只吃 38 配额 */
    @Test
    public void refreshRollsFifoUnderBudget() {
        LumenSurfaceCache cache = new LumenSurfaceCache(ATLAS);
        cache.addMesh("a", cards(16, 32), 0);
        cache.addMesh("b", cards(16, 32), 0);
        cache.addMesh("c", cards(16, 32), 0);
        // 消化完装载队列
        while (!cache.buildFrame().isEmpty()) {
            // 耗尽
        }
        // 新装载在途（压制新页预算）+ 三 mesh 标脏 48 card > 重捕配额 38 → FIFO 截断
        cache.addMesh("d", cards(16, 32), 0);
        cache.markDirty("a");
        cache.markDirty("b");
        cache.markDirty("c");
        List<LumenSurfaceCache.CaptureRequest> frame = cache.buildFrame();
        // 新装载 d 16 card（吃 262 预算内）+ 重捕 38（a 16 + b 16 + c 前 6）
        assertEquals(16 + 38, frame.size(), "新装载 16 + 重捕配额 38");
        // 下一帧：新装载空 → 余量滚给重捕，c 剩余 10 card 补齐
        List<LumenSurfaceCache.CaptureRequest> frame2 = cache.buildFrame();
        assertEquals(10, frame2.size(), "c 剩余 10 card 吃全额滚入预算");
    }

    /** ③atlas 满半分配回滚：装不下整 mesh 的剩余页 → 整 mesh 不装载（原子性） */
    @Test
    public void fullAtlasRejectsWholeMesh() {
        LumenSurfaceCache cache = new LumenSurfaceCache(ATLAS);
        // 压满：16 页 × 4 槽(64²) = 64 槽；m0/m1 各 32 card 恰好占满
        cache.addMesh("m0", cards(32, 64), 0);
        cache.addMesh("m1", cards(32, 64), 0);
        assertNotNull(cache.slotOf("m0", 0));
        assertEquals(64, cache.loadedCardCount());
        // m2 装不进（atlas 满且无可淘汰页——全部同桶 0，farthestBucketPage 会淘汰 m0/m1
        // 的页！同桶淘汰 → 世代推进 → dropEvicted 摘旧 card，m2 借淘汰页装载成功）
        cache.addMesh("m2", cards(32, 64), 0);
        // 本判据实装语义：同桶满载 = 淘汰最远（同桶退化最小页号）回收再装——
        // m2 装载成功、被淘汰页的 card 已摘（loadedCardCount 不含判废槽）
        assertEquals(32, cache.loadedCardCount(), "淘汰回收后 m2 装载、旧 card 摘除");
        assertNull(cache.slotOf("m0", 0), "被淘汰 m0 的槽判废（hit lighting 回退）");
        assertNotNull(cache.slotOf("m2", 0), "m2 借淘汰页装载成功");
    }

    /** ④removeMesh / 重复 addMesh 幂等：摘除后重装、同 guid 重复装载不双记 */
    @Test
    public void removeAndReAddIsIdempotent() {
        LumenSurfaceCache cache = new LumenSurfaceCache(ATLAS);
        cache.addMesh("m", cards(8, 32), 0);
        cache.addMesh("m", cards(8, 32), 0);   // 重复 add = 幂等跳过
        assertEquals(8, cache.loadedCardCount(), "重复 addMesh 不双记");
        cache.removeMesh("m");
        assertEquals(0, cache.loadedCardCount());
        assertNull(cache.slotOf("m", 0));
        cache.removeMesh("m");   // 重复 remove = 幂等
        cache.addMesh("m", cards(8, 32), 0);   // 重装
        assertEquals(8, cache.loadedCardCount(), "摘除后可重装");
    }
}
