package cn.donting.javelin.core.scene.component;

import cn.donting.javelin.ast.annotation.Reflective;
import cn.donting.javelin.core.inspector.InsField;
import cn.donting.javelin.core.inspector.InsFieldGroup;
import cn.donting.javelin.core.inspector.InsHeader;
import cn.donting.javelin.core.render.AmbientMode;
import cn.donting.javelin.core.render.texture.CubemapImage;
import cn.donting.javelin.core.scene.Component;
import cn.donting.javelin.core.scene.component.annotation.UniqueComponent;
import cn.donting.javelin.core.serialize.InputCapsule;
import cn.donting.javelin.core.serialize.OutputCapsule;

/**
 * 环境设置组件（2026-11-08）：场景级环境参数的单一归属。
 *
 * <p>挂在节点上的普通组件（编辑器经层级右键菜单创建，创建后选中节点即在节点检查器
 * 编辑），额外带 {@code @UniqueComponent(scene = true)} —— 全场景至多一个实例，
 * 重复添加即抛（{@link cn.donting.javelin.core.scene.GameScene} 校验）。</p>
 *
 * <p>v0.1 只装场景级天空盒（原 {@code GameScene.skybox} 字段迁入——退出场景级散字段）。
 * 四期环境类参数（后处理/环境光/雾）随该期各批增量加字段，不预置未生效占位。消费方：
 * SceneRenderBridge 每帧读 skybox 推 RenderingSystem（无环境组件/无 skybox = 视口回退
 * 纯色清屏，正常域空状态）。</p>
 *
 * <p>v0.2（四期 P4-04 步骤一）：加环境光模式 {@link #ambientMode}——{@code OFF}（纯黑，
 * 与三期基线一致）/ {@code CONSTANT}（颜色 + 强度常量环境项）；同样由 SceneRenderBridge
 * 每帧推送（无环境组件或未激活 = OFF）。</p>
 *
 * <p>v0.3（P4-06 B7 修复，2026-11-28）：RTGI 档加 GI 天光源 {@link #giSkySetting}——
 * 与常量环境项分字段：RTGI 档常量项清零（消费端整项替换，不参与求和），共用字段会让
 * GI 的天光输入断供、环境项只剩 binary 太阳弹射（实测「阴影不对」即此症状）。</p>
 *
 * @author Javelin Engine Team
 * @since 1.0.0
 */
@Reflective
@InsHeader(label = "ins.environment", icon = "environment")
@UniqueComponent(scene = true)
public class Environment extends Component {

    /** 场景级天空盒（多视口共享；null = 未挂，SKYBOX 视口回退纯色清屏） */
    @InsField(label = "ins.environment.skybox")
    private CubemapImage skybox;

    /**
     * 环境光模式（四期 P4-04 步骤一）：选「直接环境光」时下方内联展开 {@link #ambientSetting}
     * （颜色 + 强度）；选「光追 GI」时内联展开 {@link #giSkySetting}（GI 计算的天光源，
     * 见类注释 v0.3）。
     */
    @InsField(label = "ins.environment.ambientMode")
    @InsFieldGroup(keys = {"OFF", "CONSTANT", "RTGI"}, value = {"", "ambientSetting", "giSkySetting"},
            label = "ins.environment.ambientSetting")
    private AmbientMode ambientMode = AmbientMode.OFF;

    /** 常量环境光参数组（不受 @InsField 闸门：只作为 ambientMode 的条件子组内联出现） */
    private AmbientSetting ambientSetting = new AmbientSetting();

    /** GI 天光参数组（RTGI 档生效：GI 计算的天光源；默认非零——零值即断供复现） */
    private AmbientSetting giSkySetting = new AmbientSetting();

    /**
     * 光追档位（P4-06）已于 2026-11-30 整体退役：RTShadowPass / RTReflectPass 删除，
     * 主光阴影回归 CSM+PCSS、环境镜面等 Lumen U4 命中采样重建。原 {@code rtShadowPercent}
     * / {@code rtReflectionPercent}（0~100 百分比）两个检查器字段随之移除，不再序列化。
     */

    public CubemapImage getSkybox() {
        return skybox;
    }

    public void setSkybox(CubemapImage skybox) {
        this.skybox = skybox;
    }

    public AmbientMode getAmbientMode() {
        return ambientMode;
    }

    public void setAmbientMode(AmbientMode ambientMode) {
        this.ambientMode = ambientMode != null ? ambientMode : AmbientMode.OFF;
    }

    /**
     * 常量环境光参数组（颜色 + 强度；Inspector 内经 {@code @InsFieldGroup} 条件展开）
     */
    public AmbientSetting getAmbientSetting() {
        return ambientSetting;
    }

    public void setAmbientSetting(AmbientSetting ambientSetting) {
        this.ambientSetting = ambientSetting != null ? ambientSetting : new AmbientSetting();
    }

    /** GI 天光参数组（RTGI 档生效项；Inspector 内经 {@code @InsFieldGroup} 条件展开） */
    public AmbientSetting getGiSkySetting() {
        return giSkySetting;
    }

    public void setGiSkySetting(AmbientSetting giSkySetting) {
        this.giSkySetting = giSkySetting != null ? giSkySetting : new AmbientSetting();
    }

    /**
     * 序列化数据面：skybox 走框架 @guid 分流（cubemap 资产引用；enabled 在基类）。
     * 光追两档（rtShadowPercent / rtReflectionPercent）随 P4-06 退役删除，旧场景残留键
     * 读入时忽略（{@link #read} 不再读）。
     */
    @Override
    public void write(OutputCapsule output) {
        super.write(output);
        output.write("skybox", skybox);
        output.write("ambientMode", ambientMode);
        output.write("ambientSetting", ambientSetting);
        output.write("giSkySetting", giSkySetting);
    }

    @Override
    public void read(InputCapsule input) {
        super.read(input);
        skybox = input.readSerializable("skybox", CubemapImage.class);
        // 缺键保字段初值（旧场景无环境光字段 = 关闭，与三期基线一致）
        ambientMode = input.readEnum("ambientMode", AmbientMode.class, AmbientMode.OFF);
        AmbientSetting group = input.readSerializable("ambientSetting", AmbientSetting.class);
        if (group != null) {
            ambientSetting = group;
        }
        // 缺键保字段初值（旧场景无 GI 天光键 = 默认中性灰，非零起步）
        AmbientSetting giSky = input.readSerializable("giSkySetting", AmbientSetting.class);
        if (giSky != null) {
            giSkySetting = giSky;
        }
        // P4-06 光追两档 2026-11-30 退役：旧场景残留的 rtShadowPercent / rtReflectionPercent
        // 键不再读入（InputCapsule 按需取键，多余键无副作用）。
    }
}
