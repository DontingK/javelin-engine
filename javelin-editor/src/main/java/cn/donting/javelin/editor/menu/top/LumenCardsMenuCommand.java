package cn.donting.javelin.editor.menu.top;

import cn.donting.javelin.editor.debug.LumenCardDebugAppState;

/**
 * Lumen Cards 直显切换项（工具菜单「Lumen Cards」子菜单，Engine_Lumen_Plan §9.4/U1）。
 *
 * <p>两个实例 = 关闭 / 显示，单选勾选；执行只写意图，实际绘制由
 * {@link LumenCardDebugAppState} 经 DebugLineAppState 代提交。</p>
 */
public final class LumenCardsMenuCommand extends TopMenuCommand {

    private final String id;
    private final int mode;

    public LumenCardsMenuCommand(String id, int mode) {
        this.id = id;
        this.mode = mode;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public Boolean checked() {
        return LumenCardDebugAppState.getMode() == mode;
    }

    @Override
    public void execute() {
        LumenCardDebugAppState.requestMode(mode);
    }
}
