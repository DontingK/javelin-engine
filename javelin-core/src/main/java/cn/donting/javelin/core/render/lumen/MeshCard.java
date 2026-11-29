package cn.donting.javelin.core.render.lumen;

import cn.donting.javelin.ast.annotation.Reflective;
import cn.donting.javelin.core.serialize.InputCapsule;
import cn.donting.javelin.core.serialize.OutputCapsule;
import cn.donting.javelin.core.serialize.Serializable;

/**
 * Lumen Mesh Card（Engine_Lumen_Plan §9.3/U1）：网格本地空间一片轴对齐矩形
 * （card 平面 = 轴 0/1，法线 = 轴 2），携带捕获分辨率与面朝向。
 *
 * <p>card 只存「壳」——分辨率、轴、四至、单双面；texel 级深度/反照率是运行期
 * Card Capture（U2）现画的，不进资产（导入期算好、随 Mesh 产物序列化，P-E=C）。
 * 字段非 final：反序列化需回写（AGENTS.md 红线 9）。</p>
 */
@Reflective
public final class MeshCard implements Serializable {

    /** card 法线轴（0=+X 面、1=+X 面（side 反转）、2=±Y、4=±Z，见 MeshCardBuilder） */
    private int axis;
    /** 法线朝向：true = 轴正侧、false = 轴负侧（双面 card 两侧都捕获） */
    private boolean side;
    /** card 平面第一轴的下标（0/1/2，≠ axis；第二轴 = 3 - axis - axisU） */
    private int axisU;
    /** card 覆盖的本地空间区域（min = 平面两轴下界 + 法线轴最近距离；max 同理） */
    private float minX;
    private float minY;
    private float minZ;
    private float maxX;
    private float maxY;
    private float maxZ;
    /** 捕获分辨率（axisU 轴 texel 数；pow2，MeshCardBuilder 按 mesh 尺度定） */
    private int resolution;
    /** card 深度沿法线轴的厚度（texel 深度存 [0, depth] 区间归一化） */
    private float depth;

    /** 反序列化用无参构造（ReflectiveFactory 重建） */
    public MeshCard() {
    }

    public MeshCard(int axis, boolean side, int axisU,
                    float minX, float minY, float minZ,
                    float maxX, float maxY, float maxZ,
                    int resolution, float depth) {
        this.axis = axis;
        this.side = side;
        this.axisU = axisU;
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.maxX = maxX;
        this.maxY = maxY;
        this.maxZ = maxZ;
        this.resolution = resolution;
        this.depth = depth;
    }

    @Override
    public void write(OutputCapsule output) {
        output.write("axis", axis);
        output.write("side", side);
        output.write("axisU", axisU);
        output.write("minX", minX);
        output.write("minY", minY);
        output.write("minZ", minZ);
        output.write("maxX", maxX);
        output.write("maxY", maxY);
        output.write("maxZ", maxZ);
        output.write("resolution", resolution);
        output.write("depth", depth);
    }

    @Override
    public void read(InputCapsule input) {
        axis = input.readInt("axis", 0);
        side = input.readBoolean("side", false);
        axisU = input.readInt("axisU", 0);
        minX = input.readFloat("minX", 0);
        minY = input.readFloat("minY", 0);
        minZ = input.readFloat("minZ", 0);
        maxX = input.readFloat("maxX", 0);
        maxY = input.readFloat("maxY", 0);
        maxZ = input.readFloat("maxZ", 0);
        resolution = input.readInt("resolution", 0);
        depth = input.readFloat("depth", 0);
    }

    public int getAxis() {
        return axis;
    }

    public boolean isFrontSide() {
        return side;
    }

    public int getAxisU() {
        return axisU;
    }

    /** card 覆盖区域下界（本地空间） */
    public float getMinX() {
        return minX;
    }

    public float getMinY() {
        return minY;
    }

    public float getMinZ() {
        return minZ;
    }

    public float getMaxX() {
        return maxX;
    }

    public float getMaxY() {
        return maxY;
    }

    public float getMaxZ() {
        return maxZ;
    }

    public int getResolution() {
        return resolution;
    }

    /** card 沿法线轴的厚度（texel 深度归一化区间宽） */
    public float getDepth() {
        return depth;
    }
}
