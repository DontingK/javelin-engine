package cn.donting.javelin.core.render.lumen;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lumen Surface Cache 装载调度器（Engine_Lumen_Plan §9.4/U2，v0.16 P-H/P-I/P-J）。
 *
 * <p>纯 CPU 数据面：消费 {@link SurfacePageAllocator}（页分配/淘汰）与 {@link CardPageTable}
 * （槽登记），维护「card 待装载队列 + 每帧捕获预算」——300 页/帧新页优先、12.5% 配额滚换
 * 重捕材质脏页（UE 常数照抄，机制 = 计数截断而非页轮转）。单线程（对齐主循环）。
 * 帧执行侧（捕获 Pass 与 atlas copy）由 {@code CardCapturePass} 消费本类的每帧快照。</p>
 */
public final class LumenSurfaceCache {

    private static final Logger LOGGER = LoggerFactory.getLogger(LumenSurfaceCache.class);

    /** 每帧捕获页预算（UE `CardCapturesPerFrame = 300` 照抄） */
    public static final int PAGES_PER_FRAME = 300;
    /** 材质重捕配额（UE `CardCaptureRefreshFraction = 12.5%`：每帧预算留给脏页重捕的份额） */
    public static final float REFRESH_FRACTION = 0.125f;

    /** 装载请求（快照后本帧要捕获的 card；已含页槽） */
    public static final class CaptureRequest {
        public final String meshGuid;
        public final int cardIndex;
        public final SurfacePageAllocator.Slot slot;

        CaptureRequest(String meshGuid, int cardIndex, SurfacePageAllocator.Slot slot) {
            this.meshGuid = meshGuid;
            this.cardIndex = cardIndex;
            this.slot = slot;
        }
    }

    /** 已装载 card 的调度态（脏标记 + 重捕世代） */
    private static final class LoadedCard {
        final String meshGuid;
        final int cardIndex;
        final int bucket;
        SurfacePageAllocator.Slot slot;
        /** 脏标记（材质变化置位；重捕完成清位） */
        boolean dirty;
        /** 重捕世代（调试读数用：该 card 历史重捕次数） */
        int recaptures;

        boolean slotValid(SurfacePageAllocator allocator) {
            Integer gen = allocator.pageGenerationOf(slot.page);
            return gen != null && gen == slot.pageGeneration;
        }

        LoadedCard(String meshGuid, int cardIndex, int bucket, SurfacePageAllocator.Slot slot) {
            this.meshGuid = meshGuid;
            this.cardIndex = cardIndex;
            this.bucket = bucket;
            this.slot = slot;
        }
    }

    private final SurfacePageAllocator allocator;
    private final CardPageTable table = new CardPageTable();
    /** 已装载 card 表（key = meshGuid + ':' + cardIndex） */
    private final Map<String, LoadedCard> loaded = new HashMap<>();
    /** 新装载待捕获队列（FIFO；分配即入队，捕获完成才转 loaded） */
    private final Deque<LoadedCard> pending = new ArrayDeque<>();
    /** 脏页重捕轮换队列（FIFO 滚配额，未入帧的留队下帧续） */
    private final Deque<LoadedCard> refresh = new ArrayDeque<>();
    /** 每帧捕获快照（buildFrame 返回值；帧执行侧消费） */
    private final List<CaptureRequest> frameRequests = new ArrayList<>();

    public LumenSurfaceCache(int atlasSize) {
        this.allocator = new SurfacePageAllocator(atlasSize);
    }

    /**
     * 登记 mesh 的全部 card（mesh 装载/进相机域时调用；分配失败（atlas 满且无可淘汰页）
     * 整 mesh 跳过——hit lighting 回退域，不静默降级）。
     *
     * @param cards  card 列表（Mesh.cards；分辨率取 card.getResolution()）
     * @param bucket 距离桶（mesh 世界 AABB 距主相机对数桶；喂 U1 分配器淘汰优先级）
     */
    public void addMesh(String meshGuid, List<MeshCard> cards, int bucket) {
        if (meshGuid == null || cards == null || cards.isEmpty() || loadedMesh(meshGuid)) {
            return;
        }
        boolean allAllocated = true;
        List<LoadedCard> batch = new ArrayList<>(cards.size());
        for (int i = 0; i < cards.size(); i++) {
            int res = cards.get(i).getResolution();
            if (res > SurfacePageAllocator.PAGE_SIZE) {
                // 页槽上限：>128 的 card 装不进 128² 页（P-F：多分辨率页不做）——
                // 分配失败同款原子性，整 mesh 走 hit lighting 回退域
                LOGGER.warn("card 分辨率 {} 超页槽上限 {}，mesh 走 hit lighting 回退: {} card#{}",
                        res, SurfacePageAllocator.PAGE_SIZE, meshGuid, i);
                allAllocated = false;
                break;
            }
            SurfacePageAllocator.Slot slot = allocator.allocate(res, res, bucket);
            if (slot == null) {
                allAllocated = false;
                break;
            }
            batch.add(new LoadedCard(meshGuid, i, bucket, slot));
            table.put(meshGuid, i, slot);
        }
        if (!allAllocated) {
            // 半分配回滚（整 mesh 原子性：要么全装载要么全走 hit lighting——半挂态
            // 会让「部分 card 有缓存部分没有」的 GI 混档，排障不可判）
            for (LoadedCard c : batch) {
                table.remove(meshGuid, c.cardIndex);
            }
            return;
        }
        for (LoadedCard c : batch) {
            loaded.put(key(meshGuid, c.cardIndex), c);
            pending.add(c);
        }
        dropEvicted();
    }

    /** 摘除 mesh（卸载；槽随距离桶淘汰自然回收或直留页——atlas 满才淘汰，不主动 free） */
    public void removeMesh(String meshGuid) {
        if (meshGuid == null) {
            return;
        }
        for (int i = 0; table.get(meshGuid, i) != null; i++) {
            loaded.remove(key(meshGuid, i));
        }
        table.removeAll(meshGuid);
        pending.removeIf(c -> c.meshGuid.equals(meshGuid));
        refresh.removeIf(c -> c.meshGuid.equals(meshGuid));
    }

    /** 标脏 mesh 全部已装载 card（材质变化；滚进重捕配额刷新） */
    public void markDirty(String meshGuid) {
        if (meshGuid == null) {
            return;
        }
        for (int i = 0; ; i++) {
            LoadedCard c = loaded.get(key(meshGuid, i));
            if (c == null) {
                break;
            }
            if (!c.dirty) {
                c.dirty = true;
                refresh.add(c);
            }
        }
    }

    /**
     * 组装本帧捕获快照：新装载优先吃满预算的 87.5%，余量滚给脏页重捕（配额语义）；
     * 新装载不足额时剩余预算也滚给重捕（UE 口径：配额是「至多」不是「恰好」）。
     *
     * @return 本帧捕获请求（捕获 Pass + atlas copy 消费；帧内不变）
     */
    public List<CaptureRequest> buildFrame() {
        frameRequests.clear();
        int newBudget = PAGES_PER_FRAME - Math.round(PAGES_PER_FRAME * REFRESH_FRACTION);
        int refreshBudget = PAGES_PER_FRAME - newBudget;
        // 新装载（FIFO；不足额时余量并入重捕预算）
        int taken = 0;
        while (taken < newBudget && !pending.isEmpty()) {
            frameRequests.add(toRequest(pending.poll()));
            taken++;
        }
        refreshBudget += newBudget - taken;
        // 脏页重捕（FIFO 滚换；一帧吃不完留队下帧续）
        taken = 0;
        while (taken < refreshBudget && !refresh.isEmpty()) {
            LoadedCard c = refresh.peek();
            if (c.dirty) {
                frameRequests.add(toRequest(c));
                refresh.poll();
                c.dirty = false;
                c.recaptures++;
                taken++;
            } else {
                // 重复入队守卫（重捕完成/卸载清脏后残留队首）：出队丢弃
                refresh.poll();
            }
        }
        return frameRequests;
    }

    /** card 的当前页槽（null = 未装载/已淘汰；帧执行侧与 U4 采样侧消费） */
    public CardPageTable.Entry slotOf(String meshGuid, int cardIndex) {
        CardPageTable.Entry e = table.get(meshGuid, cardIndex);
        return e != null && e.valid(allocator) ? e : null;
    }

    /** 已装载 card 数（满载率读数用） */
    public int loadedCardCount() {
        return loaded.size();
    }

    /** 调度读数（DebugText 行用）：装载/待捕/脏队/页数/世代 */
    public String statsLine() {
        return "cards=" + loaded.size() + " pending=" + pending.size()
                + " refresh=" + refresh.size() + " pages=" + allocator.activePageCount()
                + "/" + allocator.totalPages() + " gen=" + allocator.currentGeneration();
    }

    SurfacePageAllocator allocator() {
        return allocator;
    }

    CardPageTable table() {
        return table;
    }

    private boolean loadedMesh(String meshGuid) {
        return loaded.containsKey(key(meshGuid, 0));
    }

    /**
     * 淘汰联动：新装载触发整页淘汰后，已装载 card 的槽可能被判废（页世代推进）——
     * 这些 card 从装载表/队列摘除转 hit lighting 回退（页表条目留旧世代自然判废，
     * 不主动清）。本帧已发的捕获快照不受影响（槽在快照期有效）。
     */
    private void dropEvicted() {
        loaded.values().removeIf(c -> !c.slotValid(allocator));
        pending.removeIf(c -> !c.slotValid(allocator));
        refresh.removeIf(c -> !c.slotValid(allocator));
    }

    private CaptureRequest toRequest(LoadedCard c) {
        return new CaptureRequest(c.meshGuid, c.cardIndex, c.slot);
    }

    private static String key(String meshGuid, int cardIndex) {
        return meshGuid + ':' + cardIndex;
    }
}
