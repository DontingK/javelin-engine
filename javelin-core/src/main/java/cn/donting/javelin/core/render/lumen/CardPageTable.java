package cn.donting.javelin.core.render.lumen;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lumen 虚拟页表（Engine_Lumen_Plan §9.4/U1）：card → 物理 atlas 槽的运行期映射。
 *
 * <p>纯 CPU 数据面——「card 装载进哪张 atlas 的哪个矩形」的唯一登记处，
 * U2 Card Capture 按表捕获、U4 命中采样按表查槽。槽世代随 {@link SurfacePageAllocator}
 * 整页淘汰推进，查表命中槽世代不符即视为未装载（该 card 走 hit lighting 回退）。</p>
 *
 * <p>键 = (mesh guid, card 序号)——card 是 Mesh 的不可变资产数据（导入期定死），
 * 序号在其生命周期内稳定。单线程（对齐主循环）。</p>
 */
public final class CardPageTable {

    /** card 键（mesh guid + card 序号；资产面稳定标识；非 record——红线 8） */
    public static final class CardKey {
        private final String meshGuid;
        private final int cardIndex;

        public CardKey(String meshGuid, int cardIndex) {
            this.meshGuid = meshGuid;
            this.cardIndex = cardIndex;
        }

        public String meshGuid() {
            return meshGuid;
        }

        public int cardIndex() {
            return cardIndex;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof CardKey other)) {
                return false;
            }
            return cardIndex == other.cardIndex && meshGuid.equals(other.meshGuid);
        }

        @Override
        public int hashCode() {
            return meshGuid.hashCode() * 31 + cardIndex;
        }
    }

    /** 表项：card → 槽 */
    public static final class Entry {
        public final SurfacePageAllocator.Slot slot;

        Entry(SurfacePageAllocator.Slot slot) {
            this.slot = slot;
        }

        /** 槽是否仍有效（页世代推进过 = 该槽曾随整页淘汰作废） */
        public boolean valid(SurfacePageAllocator allocator) {
            Integer current = allocator.pageGenerationOf(slot.page);
            return current != null && current == slot.pageGeneration;
        }
    }

    private final Map<CardKey, Entry> entries = new HashMap<>();

    /** 登记 card → 槽（重复登记覆盖——重装载即换代） */
    public void put(String meshGuid, int cardIndex, SurfacePageAllocator.Slot slot) {
        if (meshGuid == null || slot == null) {
            throw new IllegalArgumentException("meshGuid / slot must not be null");
        }
        entries.put(new CardKey(meshGuid, cardIndex), new Entry(slot));
    }

    /** 查 card 槽（null = 未装载 / 已被整页淘汰） */
    public Entry get(String meshGuid, int cardIndex) {
        return entries.get(new CardKey(meshGuid, cardIndex));
    }

    /** 摘除单 card（mesh 卸载 / card 回退 hit lighting 时） */
    public void remove(String meshGuid, int cardIndex) {
        entries.remove(new CardKey(meshGuid, cardIndex));
    }

    /** 摘除整 mesh 全部 card（mesh 卸载） */
    public void removeAll(String meshGuid) {
        if (meshGuid == null) {
            return;
        }
        entries.keySet().removeIf(k -> k.meshGuid.equals(meshGuid));
    }

    /** 当前装载 card 数（DebugText 行 / 满载率统计用） */
    public int size() {
        return entries.size();
    }

    /** 全部键快照（遍历期不改表的约定由单线程保证） */
    public List<CardKey> keys() {
        return new ArrayList<>(entries.keySet());
    }

    public void clear() {
        entries.clear();
    }
}
