package cn.donting.javelin.rhi;

import cn.donting.javelin.rhi.desc.TextureViewDesc;
import cn.donting.javelin.rhi.exception.VulkanException;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkImageSubresourceRange;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * TextureView 实现（Lumen U0 / P-A=B）：宿主 {@link VulkanTexture} 的
 * mip/layer 子区间 VkImageView。视图句柄独立注册 Cleaner；image/内存归宿主纹理
 * （统计面不另设计数位——派生资源，纹理计数归宿主）。
 */
final class VulkanTextureView implements TextureView {

    private final TextureViewDesc viewDesc;
    private final VulkanTexture owner;
    private final long viewHandle;
    private final CleanerRegistry.Registration registration;
    private volatile boolean disposed;

    VulkanTextureView(VulkanDevice device, VulkanTexture owner, TextureViewDesc viewDesc) {
        // 区间越界校验（创建期 fail-fast，同 TextureDesc 口径）
        if (viewDesc.baseMipLevel() + viewDesc.levelCount() > owner.desc().mipLevels()) {
            throw new IllegalArgumentException("mip 区间越界: base=" + viewDesc.baseMipLevel()
                    + " +" + viewDesc.levelCount() + " 超出宿主 mipLevels=" + owner.desc().mipLevels());
        }
        if (viewDesc.baseLayer() + viewDesc.layerCount() > owner.desc().arrayLayers()) {
            throw new IllegalArgumentException("layer 区间越界: base=" + viewDesc.baseLayer()
                    + " +" + viewDesc.layerCount() + " 超出宿主 arrayLayers=" + owner.desc().arrayLayers());
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack);
            viewInfo.sType$Default();
            viewInfo.image(owner.imageHandle());
            viewInfo.viewType(VulkanTexture.viewTypeOf(viewDesc.type()));
            viewInfo.format(VulkanTexture.toVkFormat(viewDesc.format()));
            viewInfo.subresourceRange(VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VulkanTexture.aspectMaskOf(viewDesc.format()))
                    .baseMipLevel(viewDesc.baseMipLevel())
                    .levelCount(viewDesc.levelCount())
                    .baseArrayLayer(viewDesc.baseLayer())
                    .layerCount(viewDesc.layerCount()));
            LongBuffer viewBuf = stack.mallocLong(1);
            int result = vkCreateImageView(device.vkDevice(), viewInfo, null, viewBuf);
            if (result != VK_SUCCESS) {
                throw new VulkanException(result, "Failed to create image view");
            }
            this.viewHandle = viewBuf.get(0);
        }
        this.viewDesc = viewDesc;
        this.owner = owner;
        this.registration = CleanerRegistry.register(this, device, viewHandle,
                CleanerRegistry.ResourceType.IMAGE_VIEW);
    }

    @Override
    public TextureViewDesc viewDesc() {
        return viewDesc;
    }

    @Override
    public Texture ownerTexture() {
        return owner;
    }

    @Override
    public long handle() {
        return viewHandle;
    }

    @Override
    public void dispose() {
        if (disposed) return;
        disposed = true;
        registration.dispose();
    }
}
