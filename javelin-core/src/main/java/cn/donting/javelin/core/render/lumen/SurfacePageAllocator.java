package cn.donting.javelin.core.render.lumen;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * Lumen 物理 atlas 页分配器（Engine_Lumen_Plan §9.4/U1）。
 *
 * <p>CPU 分配、GPU 不感知——分配结果由 U2 Card Capture 消费。atlas 网格化
 * 成 2^logPages 的页阵，每页内部按 card 尺寸做 sub-page bin 子分配（UE 同款
 * 口径：同尺寸 card 共页，页余量尽用）。「同 card 多分辨率页共存」不做
 * （P-F 拍板：捕获分辨率一次定死、页永不换代）。距离 bucket 淘汰 = 分配满时
 * 从最远 bucket 逐页整页回收（页内全部 sub-page 一并作废，简单可预测）。</p>
 *
 * <p>线程模型：引擎线程单线程（对齐主循环）。分配失败（atlas 满、无可淘汰页）
 * 返回 {@code null}，调用方走 hit lighting 回退——不静默降级到别处（红线 15）。</p>
 */
public final class SurfacePageAllocator {

    /** 页边长（texel，pow2；atlas 页对齐 128²——P-A 选 B 的 mip 链页边界完整前提） */
    public static final int PAGE_SIZE = 128;

    private final int pagesPerSide;
    private final int totalPages;
    /** 空闲整页栈（LIFO：先回收的后分配，局部性好） */
    private final Deque<Integer> freePages = new ArrayDeque<>();
    /** 活动页：页号 → 该页的 sub-page bin（尺寸 → 槽序号发生器；同尺寸 card 共页） */
    private final Map<Integer, SubPageBin> activeBins = new HashMap<>();
    /** 页号 → bucket 序号（淘汰优先级：桶大 = 距离远 = 先淘汰） */
    private final Map<Integer, Integer> pageBucket = new HashMap<>();
    /** 页号 → 页世代（整页淘汰重分配时自增；页内槽句柄世代判废用——未淘汰页不受影响） */
    private final Map<Integer, Integer> pageGeneration = new HashMap<>();
    /** 世代计数（整页淘汰次数；{@code Slot.pageGeneration} 快照比对用） */
    private int generation;

    /**
     * @param atlasSize atlas 边长（texel，须为 PAGE_SIZE 整数倍）
     */
    public SurfacePageAllocator(int atlasSize) {
        if (atlasSize <= 0 || atlasSize % PAGE_SIZE != 0) {
            throw new IllegalArgumentException(
                    "atlas 边长须为 " + PAGE_SIZE + " 的正整数倍: " + atlasSize);
        }
        this.pagesPerSide = atlasSize / PAGE_SIZE;
        this.totalPages = pagesPerSide * pagesPerSide;
        for (int i = totalPages - 1; i >= 0; i--) {
            freePages.push(i);
        }
    }

    /** 分配结果（归一化 UV，origin 左上） */
    public static final class Slot {
        public final int page;
        /** 归一化 UV 区间（0~1，相对整张 atlas） */
        public final float u0;
        public final float v0;
        public final float u1;
        public final float v1;
        /** 分配时的页世代（页被整页淘汰重分配即 +1；世代不符 = 句柄作废） */
        public final int pageGeneration;

        Slot(int page, float u0, float v0, float u1, float v1, int pageGeneration) {
            this.page = page;
            this.u0 = u0;
            this.v0 = v0;
            this.u1 = u1;
            this.v1 = v1;
            this.pageGeneration = pageGeneration;
        }

        /** 页内像素 X（U2 捕获渲染 setViewport 用；atlas 列 × 页宽） */
        public int pixelX(int pagesPerSide) {
            return (page % pagesPerSide) * PAGE_SIZE;
        }

        /** 页内像素 Y（同上） */
        public int pixelY(int pagesPerSide) {
            return (page / pagesPerSide) * PAGE_SIZE;
        }
    }

    /**
     * 分配一个 card 尺寸的槽（宽高可不等，均须 2 的幂 ≤ PAGE_SIZE）。
     *
     * @param bucket  距离桶（0=最近；满时从最大桶逐页淘汰）
     * @return 槽；atlas 满且无可淘汰页 = null（hit lighting 回退）
     */
    public Slot allocate(int width, int height, int bucket) {
        if (width <= 0 || height <= 0 || width > PAGE_SIZE || height > PAGE_SIZE
                || Integer.bitCount(width) != 1 || Integer.bitCount(height) != 1) {
            throw new IllegalArgumentException(
                    "宽高须为 2 的幂且 ≤ " + PAGE_SIZE + ": " + width + "×" + height);
        }
        if (bucket < 0) {
            throw new IllegalArgumentException("bucket 须 ≥ 0: " + bucket);
        }
        // 1) 已有**同桶**页的下一个槽（页内顺序分配——同尺寸 card 共页；
        //    只复用同桶页：跨桶借槽会让远桶页的槽被近处分配偷走、远桶永远
        //    等不到被淘汰——远桶语义作废）
        for (Map.Entry<Integer, SubPageBin> e : activeBins.entrySet()) {
            if (pageBucket.get(e.getKey()) == null || pageBucket.get(e.getKey()) != bucket) {
                continue;
            }
            SubPageBin bin = e.getValue();
            Integer offset = bin.take();
            if (offset != null) {
                return slotOf(e.getKey(), offset, width, height);
            }
        }
        // 2) 开新整页装该尺寸
        if (!freePages.isEmpty()) {
            int page = freePages.pop();
            SubPageBin bin = new SubPageBin(width, height);
            activeBins.put(page, bin);
            pageBucket.put(page, bucket);
            pageGeneration.put(page, generation);
            Integer offset = bin.take();
            return slotOf(page, offset, width, height);
        }
        // 3) 满：从最大桶逐页整页回收（含跨尺寸——整页作废简单可预测）
        Integer evictPage = farthestBucketPage();
        if (evictPage == null) {
            return null;
        }
        activeBins.remove(evictPage);
        pageBucket.remove(evictPage);
        generation++;
        SubPageBin bin = new SubPageBin(width, height);
        activeBins.put(evictPage, bin);
        pageBucket.put(evictPage, bucket);
        pageGeneration.put(evictPage, generation);
        Integer offset = bin.take();
        return slotOf(evictPage, offset, width, height);
    }

    /** 页当前世代（null = 页非活动；世代不符的旧句柄即作废） */
    public Integer pageGenerationOf(int page) {
        return pageGeneration.get(page);
    }

    /** 当前分配页数（满载率统计 / DebugText 行用） */
    public int activePageCount() {
        return activeBins.size();
    }

    public int totalPages() {
        return totalPages;
    }

    /** 整页淘汰次数（全局世代；页级判废走 {@link #pageGenerationOf(int)}） */
    public int currentGeneration() {
        return generation;
    }

    private Slot slotOf(int page, Integer offset, int width, int height) {
        int cols = PAGE_SIZE / width;
        int cellX = offset % cols;
        int cellY = offset / cols;
        float pageU = (page % pagesPerSide) / (float) pagesPerSide;
        float pageV = (page / (float) pagesPerSide) / pagesPerSide;
        float cellW = width / (float) (pagesPerSide * PAGE_SIZE);
        float cellH = height / (float) (pagesPerSide * PAGE_SIZE);
        return new Slot(page,
                pageU + cellX * cellW,
                pageV + cellY * cellH,
                pageU + (cellX + 1) * cellW,
                pageV + (cellY + 1) * cellH,
                pageGeneration.get(page));
    }

    /** 最大桶里最小页号（同桶先回收小页号——确定性好复现） */
    private Integer farthestBucketPage() {
        int bestBucket = -1;
        int bestPage = Integer.MAX_VALUE;
        for (Map.Entry<Integer, Integer> e : pageBucket.entrySet()) {
            if (e.getValue() > bestBucket || (e.getValue() == bestBucket && e.getKey() < bestPage)) {
                bestBucket = e.getValue();
                bestPage = e.getKey();
            }
        }
        return bestBucket < 0 ? null : bestPage;
    }

    /** 页内 sub-page bin：单一尺寸顺序分配（开页时定死——同尺寸 card 共页，页余量尽用） */
    private static final class SubPageBin {
        private final int capacity;
        private int next;

        SubPageBin(int width, int height) {
            this.capacity = (PAGE_SIZE / width) * (PAGE_SIZE / height);
        }

        /** 下一槽序号（null = 页满） */
        Integer take() {
            if (next >= capacity) {
                return null;
            }
            return next++;
        }
    }
}
