Shader "Emissive"
{
    // 自发光（Lumen-lite L3，Engine_Lumen_Plan.md §3.2）：Unlit 直出 _EmissiveColor×强度，
    // 不参与受光。材质代理表取同名属性进 RTGI/反射命中项——发光体照亮周围（REND-23-E）。
    // 自身 HDR 值（>1）由 Tonemap 肩部压回；发光体自身直出不经 LightingPass，
    // GBuffer 无 emissive 通道，RTGI 不从发光体像素发射（作为命中目标照别人）。
    LightingModel Unlit

    Properties
    {
        // 漫反射基色：GI/反射命中本物体时的受光份额（代理表 baseColor 同源）
        _Color ("Main Color", Color) = (1, 1, 1, 1)
        _EmissiveColor ("Emissive Color", Color) = (1, 1, 1, 1)
        // 强度=辐射亮度：照亮能力 = 亮度×发光面对受光点的立体角，小物体要大值
        //（球 r0.25 在 1.5m 外 ≈ 0.05 sr，8 只够贴脸一圈——上限 64 照得开半盒）
        _EmissiveIntensity ("Emissive Intensity", Range(0, 64)) = 1
    }

    Pass Forward
    {
        Cull Back
        ZWrite On
        ZTest LEqual
        Blend Off

        vs {
            #version 450
            layout(location = 0) in vec3 aPos;
            void main() {
                gl_Position = cam.viewProj * pc.model * vec4(aPos, 1.0);
            }
        }
        fs {
            #version 450
            layout(location = 0) out vec4 fragColor;
            void main() {
                fragColor = vec4(material._EmissiveColor.rgb * material._EmissiveIntensity, 1.0);
            }
        }
    }
}
