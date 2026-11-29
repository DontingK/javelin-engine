package cn.donting.javelin.editor.debug;

import cn.donting.javelin.core.JavelinEngine;
import cn.donting.javelin.core.appstate.AppStateManager;
import cn.donting.javelin.core.debug.DebugText;
import cn.donting.javelin.core.debug.DebugTextColor;
import cn.donting.javelin.core.math.Color;
import cn.donting.javelin.core.render.RenderObject;
import cn.donting.javelin.core.render.RenderingSystem;
import cn.donting.javelin.core.render.lumen.MeshCard;
import cn.donting.javelin.core.render.mesh.Mesh;
import cn.donting.javelin.core.scene.GameScene;
import cn.donting.javelin.core.scene.Scene;
import cn.donting.javelin.editor.appstate.AbsEditorAppState;
import cn.donting.javelin.editor.plugin.EditorLang;
import cn.donting.javelin.editor.scene.EditorScene;
import org.joml.Vector3f;

import java.util.List;

/**
 * Lumen Mesh Cards 直显（Engine_Lumen_Plan §9.4/U1 验收件，dbg 族）：
 * 编辑器里给场景全部带 card 的 mesh 画 card 矩形线框（每 card 十二条边）——
 * 验收判据「Cornell 盒六面 + 内壁都有 card、无空洞无错位」由此承载。
 *
 * <p><b>不走选中门控</b>（LightGizmo 同口径）：价值是「一眼看清全场景 card 覆盖」，
 * 每帧全量绘制。提交方式同 LightGizmo——不自行 clear，由
 * {@link DebugLineAppState} 每帧 clear 后调 {@link #emitCardLines(JavelinEngine)} 代提交。</p>
 *
 * <p><b>入口</b>：菜单「工具 | Lumen Cards」两项单选（BUG-14 口径：菜单为主）；
 * 状态行占 {@link #HINT_ROW}（RenderStats 0~9 / G-Buffer 10 / 阴影图 11 /
 * 光照 gizmo 12 / 光追直显 13 之后）。无 card 的 mesh 不画（hit lighting 回退域，
 * 状态行计数只统计有 card 的 mesh）。</p>
 */
public class LumenCardDebugAppState extends AbsEditorAppState {

    public static final int MODE_OFF = 0;
    public static final int MODE_ON = 1;

    /** 提示行：0~9 RenderStats / 10 G-Buffer / 11 阴影图 / 12 光照 gizmo / 13 光追直显 / 14 本状态 */
    private static final int HINT_ROW = 14;

    private static final Color CARD_COLOR = Color.fromBytes(0, 255, 210, 255);
    /** card 矩形沿法线轴的展开线（把壳层画成立体盒——比单平面矩形直观） */
    private static final Color CARD_EDGE_COLOR = Color.fromBytes(0, 150, 130, 255);

    private static volatile int desiredMode = MODE_OFF;
    /** 上一帧绘制的 card 数（状态行用，引擎帧写 EDT 读） */
    private static volatile int drawnCards;
    /** 上一帧跳过的无 card mesh 数（hit lighting 回退域计数，状态行提示用） */
    private static volatile int skippedMeshes;

    // 引擎帧复用缓冲（单线程）
    private static final Vector3f P0 = new Vector3f();
    private static final Vector3f P1 = new Vector3f();

    public static int getMode() {
        return desiredMode;
    }

    public static void requestMode(int mode) {
        desiredMode = mode == MODE_ON ? MODE_ON : MODE_OFF;
    }

    @Override
    public void update(float deltaTime) {
        super.update(deltaTime);
        refreshStatusRow();
    }

    private void refreshStatusRow() {
        if (desiredMode == MODE_OFF) {
            DebugText.clear(HINT_ROW);
            return;
        }
        DebugText.clear(HINT_ROW);
        DebugText.printf(HINT_ROW, EditorLang.text("tools.lumenCards.status",
                        String.valueOf(drawnCards), String.valueOf(skippedMeshes)),
                DebugTextColor.attr(DebugTextColor.CYAN, DebugTextColor.BLACK));
    }

    /**
     * 全场景 card 线框提交（世界空间）。
     *
     * <p>调用方是 {@link DebugLineAppState}——每帧 {@code clear()} 之后；
     * 本方法不得自行 clear。card 是 mesh 本地空间数据，世界矩阵取
     * RenderObject.world()（与渲染同一真值）。</p>
     */
    public static void emitCardLines(JavelinEngine engine) {
        if (desiredMode != MODE_ON || engine == null) {
            return;
        }
        Scene scene = engine.scene();
        if (!(scene instanceof EditorScene editorScene)) {
            return;
        }
        GameScene userScene = editorScene.getGameScene();
        if (userScene == null) {
            return;
        }
        RenderingSystem renderingSystem = engine.renderingSystem();
        int cards = 0;
        int skipped = 0;
        for (RenderObject object : renderingSystem.renderers()) {
            Mesh mesh = object.mesh();
            List<MeshCard> meshCards = mesh.cards();
            if (meshCards == null || meshCards.isEmpty()) {
                if (object.submesh() == 0) {
                    skipped++;   // 多子网格每 (renderer, 子网格) 一实例，只计一次
                }
                continue;
            }
            if (object.submesh() != 0) {
                continue;   // card 属整 mesh：多材质拆分的子网格实例只画一次（首实例）
            }
            for (MeshCard card : meshCards) {
                drawCard(card, object.world(), cards == 0 && object.submesh() == 0);
                cards++;
            }
        }
        drawnCards = cards;
        skippedMeshes = skipped;
    }

    /** 单 card 立体盒线框（本地矩形经 world 变换；壳层沿法线轴有厚度时画 12 边） */
    private static void drawCard(MeshCard card, org.joml.Matrix4f world, boolean first) {
        Color color = first ? CARD_COLOR : CARD_EDGE_COLOR;
        float[] min = {card.getMinX(), card.getMinY(), card.getMinZ()};
        float[] max = {card.getMaxX(), card.getMaxY(), card.getMaxZ()};
        // 8 角 → 12 边（盒线框）
        int[][] corners = new int[8][3];
        for (int i = 0; i < 8; i++) {
            corners[i][0] = (i & 1) == 0 ? 0 : 1;
            corners[i][1] = (i & 2) == 0 ? 0 : 1;
            corners[i][2] = (i & 4) == 0 ? 0 : 1;
        }
        int[][] edges = {{0, 1}, {0, 2}, {0, 4}, {1, 3}, {1, 5}, {2, 3},
                {2, 6}, {3, 7}, {4, 5}, {4, 6}, {5, 7}, {6, 7}};
        for (int[] edge : edges) {
            int[] a = corners[edge[0]];
            int[] b = corners[edge[1]];
            P0.set(min[0] + a[0] * (max[0] - min[0]),
                    min[1] + a[1] * (max[1] - min[1]),
                    min[2] + a[2] * (max[2] - min[2]));
            P1.set(min[0] + b[0] * (max[0] - min[0]),
                    min[1] + b[1] * (max[1] - min[1]),
                    min[2] + b[2] * (max[2] - min[2]));
            world.transformPosition(P0);
            world.transformPosition(P1);
            DebugDrawLine.line(P0, P1, color);
        }
    }

    @Override
    public void onDetach(AppStateManager stateManager) {
        DebugText.clear(HINT_ROW);
        super.onDetach(stateManager);
    }
}
