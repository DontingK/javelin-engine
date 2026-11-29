#version 450
// 后处理链尾 Tonemap 片元着色器（Engine_PostProcess_Design §3.5）：读链输入（HDR 场景色，
// RGBA16F）经高光肩部压到 LDR 写显示目标。set0 = 本 Pass 专属布局 binding0 组合采样器
// （TonemapPass 自建，不占相机/光照/材质 set 契约）。
layout(set = 0, binding = 0) uniform sampler2D srcColor;

// params.x = KNEE（肩部起点，运行期可由「项目设置」调，2026-11-14 常量改 push）；
// y/z/w 未用。
layout(push_constant) uniform TonemapPush {
    vec4 params;
} pc;

layout(location = 0) out vec4 outColor;

// 肩部起点：≤KNEE 逐像素不变（保住既有画面的对比与纯度），>KNEE 指数肩部压向 1.0 上限。
//
// 为何不用 ACES 等电影曲线（2026-11-13 实机反馈「开了发灰、不纯」后换装）：ACES 的中调
// 是抬亮的（本曲线口径下 0.18→0.27、0.5→0.62、1.0→0.80），而当前场景内容几乎全 ≤1、
// 又是未经 sRGB 线性工作流的显示态值（sRGB 真解 = AST-03 / P4-09 后置）——于是"压高光"
// 的收益拿不到，"提中调 + 逐通道去饱和"的副作用全吃下，观感即发灰、不纯。
// 换装后正常亮度区与原画面一致，仅 >KNEE 的高光平滑压入 1.0（C1 连续、永不硬截白）。
vec3 highlightShoulder(vec3 x, float knee) {
    vec3 over = max(x - vec3(knee), vec3(0.0));
    return min(x, vec3(knee))
            + (1.0 - knee) * (1.0 - exp(-over / (1.0 - knee)));
}

void main() {
    // 链输入与帧缓冲同尺寸、按同一 viewport/scissor 栅格化（分屏时内容落在各自的
    // 绝对帧缓冲位置）——故按 gl_FragCoord 绝对坐标换算纹理 UV，1:1 取回本像素
    vec2 uv = gl_FragCoord.xy / vec2(textureSize(srcColor, 0));
    vec3 hdr = texture(srcColor, uv).rgb;
    vec3 color = highlightShoulder(hdr, pc.params.x);
    // 暗部色阶断层抑制（2026-11-28）：输出目标是 8-bit，暗区 HDR 值经 tonemap 后相邻
    // 色阶之间的间隔远大于局部渐变步长——大片同色 + 阶梯边界，边界再被 TAA 的累积与
    // 钳制带着来回漂移，观感就是「水纹/水流」（盒内纯间接光暗区实机实锤，且关掉 GI/反射
    // 都无效——因为它在最终量化这一步）。加 ±0.5 LSB 三角分布抖动把台阶打散成细噪，
    // 均值不变；TAA 打开时细噪再被平均掉，静止画面不会留下可见噪点
    float d1 = fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453);
    float d2 = fract(sin(dot(gl_FragCoord.xy + vec2(37.0, 17.0), vec2(12.9898, 78.233)))
            * 43758.5453);
    float tpdf = d1 + d2 - 1.0;   // 三角分布，[-1, 1]，期望 0
    outColor = vec4(clamp(color + tpdf / 255.0, 0.0, 1.0), 1.0);
}
