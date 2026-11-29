#version 450

// Lumen Card Capture 顶点着色器（Engine_Lumen_Plan §9.4/U2，P-H 专设捕获 shader）。
// 手写全声明（覆盖制，ShadowPass 同链路——不消费材质 Pass 声明，用户 shader 零负担）。
// push 布局（CardCapturePass 专属 240B；std430 实际偏移，经 spirv-dis 反查——
// vec3 触发 16B 对齐，CPU packPush 按同偏移填垫）：
//   captureViewProj@0(64B)：card 局部正交 世界→裁剪（CPU 按逐 card OBB 构造）
//   model@64(64B)：每物体世界矩阵
//   mainColor@128(16B)：材质 _Color（无声明 = 白）
//   emissive@144(16B)：_EmissiveColor.rgb × _EmissiveIntensity（CPU 预乘；无声明 = 0）
//   cutoff@160(4B)：_AlphaCutoff（无声明/0 = 不裁剪）
//   [164~176)：12B 对齐垫片（vec3 cardMin 的 16B 对齐）
//   cardMin@176(12B+4 垫)：card OBB 世界下界（深度/法线局部化基准）
//   cardAxisV@192(16B)：card 法线轴世界向量（单位；深度 = 命中点沿该轴的投影）
//   cardAxisU@208(16B)：card plane 第一轴世界向量（单位；法线局部 x 基）
//   axisScale@224(16B)：x = axisU 跨度倒数, y = axisV 跨度倒数（axisV = axisU×法线轴；
//                      局部 uv → card 局部坐标）, z = 厚度倒数（世界深度 → 归一化）, w = 垫片
// set0 binding0：材质 _MainTex（无贴图/无 UV0 时绑 1×1 白图）
// MRT 四输出（P-I）：albedo(RGBA8) / normal(RG8_SNORM card 局部) /
//                   emissive(R11G11B10F) / depth(R16_SFLOAT 线性归一)。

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

layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNormal;
layout(location = 3) in vec2 aUV;

layout(location = 0) out vec2 vUV;
layout(location = 1) out vec3 vWorldNormal;
layout(location = 2) out vec3 vWorldPos;

void main() {
    vec4 world = spc.model * vec4(aPos, 1.0);
    gl_Position = spc.captureViewProj * world;
    vUV = aUV;
    // 世界法线插值（fs 里投影到 card 局部轴系——vs 无法线矩阵需求，捕获正交无剪切）
    vWorldNormal = mat3(spc.model) * aNormal;
    vWorldPos = world.xyz;
}
