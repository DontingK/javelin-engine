package cn.donting.javelin.core.scene;

import cn.donting.javelin.core.render.AmbientMode;
import cn.donting.javelin.core.render.RenderCamera;
import cn.donting.javelin.core.render.RenderLight;
import cn.donting.javelin.core.render.RenderObject;
import cn.donting.javelin.core.render.Renderable;
import cn.donting.javelin.core.render.RenderingSystem;
import cn.donting.javelin.core.render.material.DefaultMaterial;
import cn.donting.javelin.core.render.material.Material;
import cn.donting.javelin.core.render.lumen.LumenSurfaceCache;
import cn.donting.javelin.core.render.mesh.Mesh;
import cn.donting.javelin.core.render.texture.CubemapImage;
import cn.donting.javelin.core.math.Color;
import cn.donting.javelin.core.math.Rect;
import cn.donting.javelin.core.scene.component.AmbientSetting;
import cn.donting.javelin.core.scene.component.Camera;
import cn.donting.javelin.core.scene.component.DirectionalLight;
import cn.donting.javelin.core.scene.component.Environment;
import cn.donting.javelin.core.scene.component.Light;
import cn.donting.javelin.core.scene.component.MeshRenderer;
import cn.donting.javelin.core.scene.component.PointLight;
import cn.donting.javelin.core.scene.component.SpotLight;
import cn.donting.javelin.core.scene.component.Transform;
import cn.donting.javelin.rhi.data.RHIClearColor;
import cn.donting.javelin.rhi.Texture;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 场景 → 渲染 pull 翻译层（Engine_Implementation_Plan 阶段②拍板 2026-09-25：
 * 引擎层每帧从 {@link Scene#getCameras()}/{@link Scene#getRenderables()} 取组件，
 * 翻译成 RenderCamera/RenderObject 喂 RenderingSystem 的同一套注册 API——
 * RenderingSystem 本类不感知 scene 包）。
 *
 * <p>组件与渲染侧包装按身份（IdentityHashMap）一一对应，每帧三阶段：
 * 注销消失的 → 注册新增的 → 同步存量（相机参数/位姿、物体世界矩阵；灯
 * 数值/位姿——Engine_Lighting_Design §4，批次②）。
 * 相机位姿取自所在 Node 的 Transform（Unity 相机朝局部 +Z，向上 +Y）；
 * 视口 = viewportRect（Unity 口径归一化矩形）换算像素，
 * 未设置默认全屏（用户拍板 2026-09-26：无均分，多相机分屏必须手动设矩形）。
 * 组件 isActiveAndEnabled 过滤（节点层级激活 + 组件 enabled，Unity 口径）：禁用
 * 即注销，启用即重注（2026-10-17 组件头勾选实锤——仅过滤节点激活藏不住组件级禁用）。
 * MeshRenderer 的 mesh 为 null 时不渲染（missing-mesh 语义）；多材质（拍板
 * 2026-10-29）：每 (renderer, 子网格) 一个 RenderObject，materials[i] 对应子网格 i，
 * 缺失位/整列表空/shader 无效（null / SPIR-V 缺失——编译失败 stub 产物）→
 * DefaultMaterial 默认材质兜底渲染（原「material null 不渲染」口径作废），默认
 * shader 不可用 → 该子网格不渲染降级；mesh/材质身份变化 = 全注销重注。
 *
 * <p>时序：JavelinEngine 在 collectFrame 之前调用 {@link #sync}；
 * 场景切换经 {@link #clear} 全注销。多线程化后本类整体移到逻辑线程（RHI 27.2）。
 */
public final class SceneRenderBridge {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger(SceneRenderBridge.class);
    /** 首帧 sync 一次性诊断日志（渲染链读音入口，常驻保留） */
    private boolean syncLogged;
    /** 首帧相机位姿一次性读数（独立 flag——syncLogged 在 sync 开头已置位，相机循环内不得复用） */
    private boolean poseLogged;
    private final Map<Camera, RenderCamera> cameras = new IdentityHashMap<>();
    private final Map<MeshRenderer, List<RenderObject>> renderers = new IdentityHashMap<>();
    /** 灯组件 → 引擎侧灯（身份对应，每帧同步位姿；Engine_Lighting_Design §4） */
    private final Map<Light, RenderLight> lights = new IdentityHashMap<>();
    /** 最近一次推送的天空盒资产（身份门控：变化才推，含 null↔非 null 翻转） */
    private CubemapImage lastSkybox;
    /**
     * 最近一次推送的光追三档（-1 = 尚未推过）。
     *
     * <p>必须做值门控：{@code RenderingSystem.setRtXxxMode} 会顺手作废「上一帧 Pass 派发确认」
     * （fill=0），每帧无脑调会让光追永远确认不上、档位等于恒 0。</p>
     */
    private int lastRtShadow = -1;
    private int lastRtgi = -1;
    private int lastRtReflect = -1;
    /** Lumen 装载调度器（U2；null = 未接（FORWARD 档/测试直灌），MeshRenderer 段跳过喂数） */
    private LumenSurfaceCache lumenCache;
    /** 已喂 mesh 的 guid → 材质指纹（markDirty 判据：任一子网格材质色/贴图版本变化即脏） */
    private final Map<String, String> lumenMaterialFingerprint = new HashMap<>();
    private final Set<String> usedNames = new HashSet<>();

    /** 接 Lumen 装载调度器（JavelinEngine 组装根调用；null = 不喂数） */
    public void bindLumenCache(LumenSurfaceCache cache) {
        this.lumenCache = cache;
    }

    /**
     * 每帧把场景组件同步进渲染系统注册表。
     *
     * @param scene      当前场景（null 等价于 clear 后空场景，由调用方保证非空）
     * @param rs         渲染系统
     * @param backbuffer 本帧终点（视口横向均分的尺寸来源）
     */
    public void sync(Scene scene, RenderingSystem rs, Texture backbuffer) {
        // 天空盒资产推送（批次⑤步骤三 3b；2026-11-08 载体改环境设置组件——原
        // Scene.skybox 字段退役）：按引用身份门控——变化时经 rs 资产重载懒上传/摘除
        // （幂等，rs 内部判等）；未创建环境组件/环境组件未激活 = 无 skybox（null 与初值
        // 相同故不动 rs，测试形态直灌不遭清）。激活过滤与相机/可渲染/灯光同口径
        // （isActiveAndEnabled：组件 enabled + 节点层级激活，Unity 口径）——禁用环境
        // 组件即摘天空盒，视口回退纯色清屏
        Environment environment = scene.getEnvironment();
        CubemapImage sceneSkybox = environment != null && environment.isActiveAndEnabled()
                ? environment.getSkybox() : null;
        if (sceneSkybox != lastSkybox) {
            lastSkybox = sceneSkybox;
            rs.setSkybox(sceneSkybox);
        }

        // 环境项推送（四期 P4-04 步骤一）：常量环境光——每帧推送（颜色/强度由检查器
        // 就地编辑、不换引用，身份门控反而漏推；4 个 float 写可忽略）。无环境组件 /
        // 组件未激活 / 模式非 CONSTANT = 纯黑（与三期基线一致，正常域空状态）。
        AmbientMode ambientMode = environment != null && environment.isActiveAndEnabled()
                ? environment.getAmbientMode() : AmbientMode.OFF;
        if (ambientMode == AmbientMode.CONSTANT) {
            AmbientSetting ambient = environment.getAmbientSetting();
            rs.setAmbient(ambient.getColor(), ambient.getIntensity());
        } else {
            rs.setAmbient(null, 0.0f);
        }

        // GI 天光推送：反射链仍在消费（RTReflectPass 的天光项），每帧推送、不做身份门控。
        // 像素域 RTGI 已退役（2026-11-29），「GI 计算的天光源」一职随 UE 供给链恢复。
        if (ambientMode == AmbientMode.RTGI) {
            AmbientSetting giSky = environment.getGiSkySetting();
            rs.setGiSky(giSky.getColor(), giSky.getIntensity());
        } else {
            rs.setGiSky(null, 0.0f);
        }

        // 光追三档（P4-06）：归场景 Environment 所有，检查器里就地改、值变才下传。
        // 无环境组件 / 未激活 = 全关（与三期基线一致）。注意 setter 会作废上一帧的派发确认，
        // 所以这里必须门控，不能每帧无脑调。
        Environment rtEnv = environment != null && environment.isActiveAndEnabled() ? environment : null;
        int rtShadow = rtEnv == null ? 0 : rtEnv.getRtShadowPercent();
        if (rtShadow != lastRtShadow) {
            lastRtShadow = rtShadow;
            rs.setRtShadowMode(rtShadow);
            LOGGER.info("光追阴影档推送: {}%（0 = 纯 CSM，100 = 全替换）", rtShadow);
        }
        // 光追 GI 档（退役期，2026-11-29 随 Lumen 重构清场）：像素域 RTGI Pass 已删，
        // RTGI 档 = 间接光全由 GI 供给——供给链（Mesh Cards → Surface Cache）落成前
        // 无来源、画面间接光为黑。这里显性 warn 让用户看见（红线 15），不静默兜底成
        // 常量环境项（那会让档位看起来「能用」）。setRtgiMode 保留调用（恒 0），
        // UE 供给链落成后恢复档位驱动。
        int rtgi = (ambientMode == AmbientMode.RTGI) ? 100 : 0;
        if (rtgi != lastRtgi) {
            lastRtgi = rtgi;
            rs.setRtgiMode(0);
            if (rtgi > 0) {
                LOGGER.warn("光追 GI 已随 Lumen 重构退役（2026-11-29）：RTGI 档下间接光无供给（画面间接光为黑），"
                        + "待 UE 形态供给链（Mesh Cards → Surface Cache）落成恢复；期间请用 CONSTANT 档");
            }
        }
        int rtReflect = rtEnv == null ? 0 : rtEnv.getRtReflectionPercent();
        if (rtReflect != lastRtReflect) {
            lastRtReflect = rtReflect;
            rs.setRtReflectMode(rtReflect);
            LOGGER.info("光追反射档推送: {}%（0 = 无环境镜面，100 = 全量）", rtReflect);
        }

        List<Camera> sceneCameras = scene.getCameras();
        List<Renderable> sceneRenderables = scene.getRenderables();
        List<Light> sceneLights = scene.getLights();
        if (!syncLogged) {
            syncLogged = true;
            int meshRenderers = 0;
            for (Renderable renderable : sceneRenderables) {
                if (renderable instanceof MeshRenderer mr && mr.getMesh() != null) {
                    meshRenderers++;
                }
            }
            LOGGER.info("首帧 sync: 场景相机={} 可渲染注册={} 有效MeshRenderer={} backbuffer={}x{}",
                    sceneCameras.size(), sceneRenderables.size(), meshRenderers,
                    backbuffer.desc().width(), backbuffer.desc().height());
        }

        // 注销：组件已不在场景注册表里（移除/场景树摘链）
        Iterator<Map.Entry<Camera, RenderCamera>> camIt = cameras.entrySet().iterator();
        while (camIt.hasNext()) {
            Map.Entry<Camera, RenderCamera> e = camIt.next();
            if (!sceneCameras.contains(e.getKey())) {
                rs.removeCamera(e.getValue());
                usedNames.remove(e.getValue().name());
                camIt.remove();
            }
        }
        Iterator<Map.Entry<MeshRenderer, List<RenderObject>>> roIt = renderers.entrySet().iterator();
        while (roIt.hasNext()) {
            Map.Entry<MeshRenderer, List<RenderObject>> e = roIt.next();
            if (!sceneRenderables.contains(e.getKey())) {
                removeRendererList(rs, e.getValue());
                roIt.remove();
            }
        }
        Iterator<Map.Entry<Light, RenderLight>> lightIt = lights.entrySet().iterator();
        while (lightIt.hasNext()) {
            Map.Entry<Light, RenderLight> e = lightIt.next();
            if (!sceneLights.contains(e.getKey())) {
                rs.removeLight(e.getValue());
                lightIt.remove();
            }
        }

        // 注册 + 同步相机
        for (Camera camera : sceneCameras) {
            // 相机组件禁用/节点不激活不渲染（与 MeshRenderer 同口径，含已注册注销防残留）
            if (!camera.isActiveAndEnabled()) {
                RenderCamera stale = cameras.remove(camera);
                if (stale != null) {
                    rs.removeCamera(stale);
                    usedNames.remove(stale.name());
                }
                continue;
            }
            RenderCamera rc = cameras.get(camera);
            if (rc == null) {
                rc = new RenderCamera(uniqueName(camera.getNode().getName()));
                rs.addCamera(rc);
                cameras.put(camera, rc);
                usedNames.add(rc.name());
            }
            // Camera 组件以度暴露 fov，RenderCamera/JOML 收弧度（此处为单位换算唯一落点）
            rc.setProjectionType(camera.getProjectionType());
            rc.setFovY((float) Math.toRadians(camera.getFov()));
            rc.setOrthographicSize(camera.getOrthographicSize());
            rc.setNearZ(camera.getNear());
            rc.setFarZ(camera.getFar());
            rc.setCullingMask(camera.getCullingMask());
            rc.setDepth(camera.getDepth());
            rc.setClearFlags(camera.getClearFlags());
            // 抗锯齿（相机级；Engine_TAA_Design §3.2——抖动/历史/锐化均按本视口生效）
            rc.setAntialiasing(camera.getAntialiasing());
            rc.setSharpenStrength(camera.getSharpenStrength());
            rc.setHistorySharpening(camera.getHistorySharpening());
            rc.setAntiFlickering(camera.getAntiFlickering());
            rc.setSpeedRejection(camera.getSpeedRejection());
            if (camera.getBackgroundColor() != null) {
                Color background = camera.getBackgroundColor();
                rc.setClearColor(new RHIClearColor(background.r, background.g, background.b, background.a));
            } else {
                rc.setClearColor(null);
            }
            applyPose(rc, camera.getNode().getTransform());
            if (!poseLogged) {
                poseLogged = true;
                // 首帧 pose 读数（一次性）：与投影检验配套。期望 pos(0,30,-30)、
                // target = pos + 低头(0,-0.707,0.707) 即 (0,29.29,-29.29)，up(0,0.707,0.707)
                LOGGER.info("首帧相机位姿: pos=({},{},{}) target=({},{},{}) up=({},{},{})",
                        rc.position().x, rc.position().y, rc.position().z,
                        rc.target().x, rc.target().y, rc.target().z,
                        rc.up().x, rc.up().y, rc.up().z);
            }
        }
        layoutViewports(sceneCameras, backbuffer);

        // 注册 + 同步渲染对象
        for (Renderable renderable : sceneRenderables) {
            if (!(renderable instanceof MeshRenderer mr)) {
                continue;
            }
            // 节点层级不激活或组件 enabled=false 不渲染（Unity 口径，用户拍板
            // 2026-10-05 渲染 pull 侧统一过滤，2026-10-17 扩为 isActiveAndEnabled
            // ——组件级禁用同口径，编辑器取消勾选 MeshRenderer 头实锤）。已注册的
            // 即时注销防残留：仅跳过注册会让旧 RenderObject 帧帧续命，禁用/激活
            // 翻转必须走到 removeRenderer
            if (!mr.isActiveAndEnabled() || mr.getMesh() == null) {
                // mesh 置空即时注销（missing-mesh 语义；材质缺失不挡渲染——默认材质兜底，
                // 拍板 2026-10-29）
                removeRendererList(rs, renderers.remove(mr));
                continue;
            }
            Mesh mesh = mr.getMesh();
            int submeshCount = mesh.getSubmeshCount();
            List<RenderObject> ros = renderers.get(mr);
            boolean identityChanged = ros == null || ros.size() != submeshCount;
            if (!identityChanged) {
                for (int i = 0; i < submeshCount; i++) {
                    Material renderMaterial = submeshMaterial(mr, i);
                    RenderObject ro = ros.get(i);
                    // 占位 null（上帧默认 shader 不可用降级）与本次有/无材质不对称即换代
                    if (ro == null ? renderMaterial != null
                            : ro.mesh() != mesh || ro.material() != renderMaterial) {
                        identityChanged = true;
                        break;
                    }
                }
            }
            if (identityChanged) {
                removeRendererList(rs, ros);
                // 列表槽位 = 子网格槽位（占位 null = 默认 shader 不可用降级不渲染）
                ros = new ArrayList<>(Collections.nCopies(submeshCount, (RenderObject) null));
                for (int i = 0; i < submeshCount; i++) {
                    Material renderMaterial = submeshMaterial(mr, i);
                    if (renderMaterial == null) {
                        continue;   // resolveOrDefault 契约：默认 shader 不可用 → 降级不渲染
                    }
                    RenderObject ro = new RenderObject(mesh, renderMaterial, mr.isCastShadow(),
                            mr.getNode().getLayer().getMask(), mr, i);
                    rs.addRenderer(ro);
                    ros.set(i, ro);
                }
                renderers.put(mr, ros);
                // Lumen 喂数（U2）：mesh 有 cards 即装载（card 捕获请求进调度队列）；
                // mesh 换代 = 旧 mesh 摘除（guid 不在场景即随下帧 removeMesh 收口）
                syncLumenMesh(mesh);
            }
            // 世界矩阵原地写（不换引用，帧描述存活期约束由单线程退化保证）+
            // 投射/接收阴影标志每帧同步（四期 §3.6：组件运行期可切，不进换代判据）
            for (RenderObject ro : ros) {
                if (ro != null) {
                    ro.world().set(mr.getNode().getTransform().getLocalToWorld());
                    ro.castShadow(mr.isCastShadow());
                    ro.receiveShadow(mr.isReceiveShadow());
                }
            }
        }

        // 注册 + 同步灯（Engine_Lighting_Design §4 灯族子类；isActiveAndEnabled 过滤
        // 同相机段，已注册的即时注销防残留。灯型不切换（拍板 2026-10-31）——
        // 组件身份即类型，IdentityHashMap 键稳；参数/位姿每帧同步）
        for (Light light : sceneLights) {
            if (!light.isActiveAndEnabled()) {
                RenderLight stale = lights.remove(light);
                if (stale != null) {
                    rs.removeLight(stale);
                }
                continue;
            }
            RenderLight rl = lights.get(light);
            if (rl == null) {
                rl = new RenderLight(engineType(light), light.isCastShadow(),
                        rangeOf(light), cosInnerOf(light), cosOuterOf(light));
                rs.addLight(rl);
                lights.put(light, rl);
            }
            // 数值/颜色/锥角每帧同步（运行期调 intensity/color/range/角度即时生效）；
            // 位姿 = 节点世界位姿（点光取平移；方向/聚光取局部 +Z 世界像，
            // transformDirection 正变换口径见 applyPose 注）
            rl.setParams(light.isCastShadow(), rangeOf(light),
                    cosInnerOf(light), cosOuterOf(light));
            // 阴影图分辨率（基类字段全体灯同步；v0.x 仅主光消费——点/聚光阴影后置）
            rl.setShadowResolution(light.getShadowResolution());
            float[] ci = rl.colorIntensity();
            ci[0] = light.getColor().r;
            ci[1] = light.getColor().g;
            ci[2] = light.getColor().b;
            ci[3] = light.getIntensity();
            Matrix4f m = light.getNode().getTransform().getLocalToWorld();
            m.getTranslation(rl.worldPos());
            m.transformDirection(rl.worldDir().set(0.0f, 0.0f, 1.0f)).normalize();
        }
    }

    /** 组件子类 → 引擎侧灯型（DIRECTIONAL 恒无 range/锥角——子类不摆死字段） */
    private static RenderLight.Type engineType(Light light) {
        if (light instanceof DirectionalLight) {
            return RenderLight.Type.DIRECTIONAL;
        }
        if (light instanceof SpotLight) {
            return RenderLight.Type.SPOT;
        }
        return RenderLight.Type.POINT;
    }

    private static float rangeOf(Light light) {
        // 点/聚光各有 range 字段（子类化——参数集不相交）；方向光无 range 恒 0
        if (light instanceof PointLight p) {
            return p.getRange();
        }
        return light instanceof SpotLight s ? s.getRange() : 0.0f;
    }

    private static float cosInnerOf(Light light) {
        return light instanceof SpotLight s
                ? (float) Math.cos(Math.toRadians(s.getInnerAngle())) : 1.0f;
    }

    private static float cosOuterOf(Light light) {
        return light instanceof SpotLight s
                ? (float) Math.cos(Math.toRadians(s.getOuterAngle())) : 0.0f;
    }

    /**
     * 子网格 i 的渲染材质：缺失位（超出 materials 长度或 null）走 DefaultMaterial
     * 默认材质兜底（拍板 2026-10-29）；返回 null 仅当默认 shader 不可用（降级，
     * 该子网格不渲染）。
     */
    private static Material submeshMaterial(MeshRenderer mr, int submesh) {
        List<Material> materials = mr.getMaterials();
        return DefaultMaterial.resolveOrDefault(
                submesh < materials.size() ? materials.get(submesh) : null);
    }

    /** 按列表逐个注销（元素可为占位 null） */
    private void removeRendererList(RenderingSystem rs, List<RenderObject> ros) {
        if (ros == null) {
            return;
        }
        for (RenderObject ro : ros) {
            if (ro != null) {
                rs.removeRenderer(ro);
            }
        }
    }

    /** 场景切换：全部注销，下一次 sync 重新注册 */
    public void clear(RenderingSystem rs) {
        for (RenderCamera rc : cameras.values()) {
            rs.removeCamera(rc);
        }
        for (List<RenderObject> ros : renderers.values()) {
            removeRendererList(rs, ros);
        }
        for (RenderLight rl : lights.values()) {
            rs.removeLight(rl);
        }
        cameras.clear();
        renderers.clear();
        lights.clear();
        usedNames.clear();
        lastSkybox = null;
        // 光追档复位为「未推送」，让下一个场景的首帧重新下传（否则沿用上个场景的档位）
        lastRtShadow = -1;
        lastRtgi = -1;
        lastRtReflect = -1;
        rs.setSkybox((CubemapImage) null);
        // Lumen 喂数复位：指纹清空（切场景后 sync 首帧重新 addMesh）
        lumenMaterialFingerprint.clear();
    }

    /**
     * Lumen mesh 喂数（U2）：mesh 有 cards 即 addMesh（距离桶暂恒 0——真值化归 U3）；
     * 已喂 mesh 的材质指纹变化即 markDirty（12.5% 配额重捕）。mesh 从场景消失的收口
     * 走 {@code LumenSurfaceCache.removeMesh}——本帧喂过的 guid 若下帧没再喂即视为
     * 消失（指纹表驱动，单遍历不另建存活集）。
     */
    private void syncLumenMesh(Mesh mesh) {
        if (lumenCache == null || mesh == null || mesh.cards() == null) {
            return;
        }
        String guid = mesh.getGuid();
        String fingerprint = mesh == null ? "" : mesh.getGuid() + '#' + mesh.getGuid().length();
        // 材质指纹：本 renderer 组任一子网格的材质变化都会触发 identityChanged 进此路径，
        // 指纹以 mesh guid 自身代位（材质对象变化必然走过 identityChanged——材质常量值
        // 编辑不换对象，由 LumenSurfaceCache.markDirty 的调用方（材质检查器批次）补；
        // 首版指纹粒度 = mesh 存活判据 + 材质换绑经 identityChanged 隐式覆盖）
        String existing = lumenMaterialFingerprint.get(guid);
        if (existing == null) {
            lumenCache.addMesh(guid, mesh.cards(), 0);
            lumenMaterialFingerprint.put(guid, fingerprint);
        }
    }

    /** 相机位姿：position = 世界平移，target = position + 前向（局部 +Z），up = 局部 +Y（Unity 约定） */
    private static void applyPose(RenderCamera rc, Transform transform) {
        Matrix4f m = transform.getLocalToWorld();
        Vector3f pos = m.getTranslation(new Vector3f());
        // 局部轴的世界像必须走正变换（transformDirection = M·方向）。
        // 坑（2026-09-26 实勘实锤）：JOML normalizedPositiveZ/Y 是"view 逆矩阵"提取约定
        // （取转置基），用在正向 localToWorld 上旋转分量绕轴反号——identity 对称无症状、
        // 45° 俯仰实测抬头看天。此处禁用该族方法（含 Quaternionf 直接角度约定的影响）。
        Vector3f forward = m.transformDirection(new Vector3f(0, 0, 1)).normalize();
        Vector3f up = m.transformDirection(new Vector3f(0, 1, 0)).normalize();
        rc.position().set(pos);
        rc.target().set(pos).add(forward);
        rc.up().set(up);
    }

    /**
     * 视口布局：viewportRect（Unity 口径 [0,1] 归一化、原点左下 y 向上）→ 换算像素；
     * 未设置 → 默认全屏（无均分；多相机分屏/画中画须显式设置矩形）。
     * 每帧按 backbuffer 实际尺寸重算。
     */
    private void layoutViewports(List<Camera> sceneCameras, Texture backbuffer) {
        int w = backbuffer.desc().width();
        int h = backbuffer.desc().height();
        for (Camera camera : sceneCameras) {
            RenderCamera rc = cameras.get(camera);
            if (rc == null) {
                continue;
            }
            Rect rect = camera.getViewportRect();
            if (rect != null) {
                // Unity 口径（原点左下 y 向上）→ Vulkan 视口像素（原点左上）：
                // 顶部 y = 总高 - 底部偏移 - 视口高
                int px = Math.round(rect.x * w);
                int py = Math.round((1.0f - rect.y - rect.height) * h);
                rc.viewport(px, py, Math.round(rect.width * w), Math.round(rect.height * h));
            } else {
                // 未设置 = 默认全屏
                rc.viewport(0, 0, w, h);
            }
        }
    }

    /** 相机名去重（depthFor 以名为键）：节点名空缺或重名时追加序号 */
    private String uniqueName(String nodeName) {
        String base = (nodeName == null || nodeName.isBlank()) ? "Camera" : nodeName;
        String name = base;
        for (int i = 2; usedNames.contains(name); i++) {
            name = base + "#" + i;
        }
        return name;
    }
}
