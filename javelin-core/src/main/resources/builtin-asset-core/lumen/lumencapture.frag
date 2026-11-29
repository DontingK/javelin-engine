#version 450

// Lumen Card Capture 片元着色器（Engine_Lumen_Plan §9.4/U2，P-H/P-I）。
// 材质求值 = MaterialBlock 约定属性（与 Standard GBuffer fs 同源同值）：
//   albedo   = _MainTex × _Color（无贴图常量 _Color；a 通道 = 不透明度）
//   normal   = 几何法线 → card 局部（axisU/axisV/法线轴内积；gl_FrontFacing 翻转 → z≥0 半球）
//   emissive = _EmissiveColor.rgb × _EmissiveIntensity 直出（不乘 albedo，L3 口径）
//   depth    = 命中点沿 card 法线轴的投影 → 归一化 [0,1]（texel 深度区间宽 = card 厚度）
// 已知边界（P-H 拍板存档）：用户 shader fs 手写非常规逻辑（程序化纹理等）捕获不到——
// 约定属性之外的效果不进 surface cache（UE 专设 LumenCardPS 同此边界）。

layout(push_constant) uniform CapturePushBlock {
    mat4 captureViewProj;
    mat4 model;
    vec4 mainColor;
    vec4 emissive;
    float cutoff;
    vec3 cardMin;
    vec4 cardAxisV;   // xyz = 法线轴单位向量
    vec4 cardAxisU;   // xyz = plane 第一轴单位向量
    vec4 axisScale;   // x = 1/axisU 跨度, y = 1/axisV 跨度, z = 1/厚度, w = 垫片
} spc;

layout(set = 0, binding = 0) uniform sampler2D albedoTex;

layout(location = 0) in vec2 vUV;
layout(location = 1) in vec3 vWorldNormal;
layout(location = 2) in vec3 vWorldPos;

// MRT 四输出（P-I；格式由子区间描述符定，此处写 vec4）
layout(location = 0) out vec4 fragAlbedo;
layout(location = 1) out vec4 fragNormal;
layout(location = 2) out vec4 fragEmissive;
layout(location = 3) out vec4 fragDepth;

void main() {
    vec4 tex = texture(albedoTex, vUV);
    if (spc.cutoff > 0.0 && tex.a < spc.cutoff) {
        discard;   // alpha 裁剪（REND-21-A 同阈值语义）
    }
    fragAlbedo = vec4(spc.mainColor.rgb * tex.rgb, spc.mainColor.a * tex.a);

    // 法线 → card 局部：card 轴系（axisU / axisV = axisU×法线轴 / 法线轴），
    // gl_FrontFacing 翻转保证 z≥0（card 单面视向约定，双面渲染翻回观察侧半球）
    vec3 n = normalize(vWorldNormal);
    if (!gl_FrontFacing) {
        n = -n;
    }
    float nx = dot(n, spc.cardAxisU.xyz);
    float ny = dot(n, cross(spc.cardAxisV.xyz, spc.cardAxisU.xyz));
    float nz = dot(n, spc.cardAxisV.xyz);
    fragNormal = vec4(nx, ny, nz, 1.0);

    fragEmissive = vec4(spc.emissive.rgb, 1.0);

    // 深度：命中点沿 card 法线轴的投影（cardMin 为基准）→ 厚度归一化
    float d = dot(vWorldPos - spc.cardMin, spc.cardAxisV.xyz) * spc.axisScale.z;
    fragDepth = vec4(d, 0.0, 0.0, 1.0);
}
