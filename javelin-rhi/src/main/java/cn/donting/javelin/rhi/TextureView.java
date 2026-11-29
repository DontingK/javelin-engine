package cn.donting.javelin.rhi;

import cn.donting.javelin.rhi.desc.TextureViewDesc;

/**
 * 纹理视图（Lumen U0 / P-A=B）：宿主纹理的子区间视图——按 mip 区间
 * （baseMipLevel 起 + levelCount）绑定采样 / storage，供「写 mip1..n」的
 * downsample 与按 mip 读写的着色消费用。
 *
 * <p>与宿主 {@link Texture} 的关系：视图只持有 VkImageView，image/内存归宿主；
 * 视图 dispose 只释放本视图句柄，宿主生命周期由宿主纹理管理。</p>
 */
public interface TextureView extends GPUResource {

    /** 本视图描述（mip/layer 区间） */
    TextureViewDesc viewDesc();

    /** 宿主纹理（image 与内存由它持有） */
    Texture ownerTexture();

    /** Vulkan VkImageView 句柄（描述符绑定面） */
    long handle();
}
