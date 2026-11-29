package cn.donting.javelin.rhi;

import cn.donting.javelin.rhi.desc.TextureDesc;
import cn.donting.javelin.rhi.exception.VulkanException;
import cn.donting.javelin.rhi.types.Format;
import cn.donting.javelin.rhi.types.SampleCount;
import cn.donting.javelin.rhi.types.TextureType;
import cn.donting.javelin.rhi.types.TextureUsage;
import cn.donting.javelin.rhi.types.TextureLayout;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Texture 实现。
 * 对照设计文档第 26.2 节。
 */
final class VulkanTexture implements Texture {

    private final VulkanDevice device;
    private final TextureDesc desc;
    private final long imageHandle;
    private final long memoryHandle;
    private volatile long imageViewHandle = VK_NULL_HANDLE;
    /** 当前图像布局（24.3）：随资源持有、跨帧沿用；由 VulkanCommandBuffer.pipelineBarrier 与上传路径回写 */
    private volatile TextureLayout layout = TextureLayout.UNDEFINED;
    /** Cleaner 注册句柄：image（含 memory）；imageView 懒创建，未创建前为 null */
    private CleanerRegistry.Registration registration;
    private CleanerRegistry.Registration viewRegistration;
    private volatile boolean disposed;

    VulkanTexture(VulkanDevice device, TextureDesc desc) {
        this.device = device;
        this.desc = desc;
        // 创建期格式能力校验（RHI-15，2026-11-21）：usage 要的 feature 缺一个就抛，
        // 不把「STORAGE + RGBA16F」这类组合留给驱动兜底（失败点会漂到绘制期）
        validateFormatSupport(desc);

        VkDevice vkDevice = device.vkDevice();

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // 创建图像
            VkImageCreateInfo imageInfo = VkImageCreateInfo.calloc(stack);
            imageInfo.sType$Default();
            // cubemap 兼容位（批次⑤）：CUBE/CUBE_ARRAY 需此旗标，否则 CUBE 视图 validation 报错
            imageInfo.flags(toVkImageCreateFlags(desc.type()));
            imageInfo.imageType(toVkImageType(desc.type()));
            imageInfo.format(toVkFormat(desc.format()));
            imageInfo.extent(VkExtent3D.calloc(stack)
                    .width(desc.width())
                    .height(desc.height())
                    .depth(desc.depth()));
            imageInfo.mipLevels(desc.mipLevels());
            imageInfo.arrayLayers(desc.arrayLayers());
            imageInfo.samples(toVkSampleCount(desc.sampleCount()));
            imageInfo.tiling(VK_IMAGE_TILING_OPTIMAL);
            imageInfo.usage(toVkImageUsage(desc.usage()));
            imageInfo.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            imageInfo.initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);

            LongBuffer imgBuf = stack.mallocLong(1);
            int result = vkCreateImage(vkDevice, imageInfo, null, imgBuf);
            if (result != VK_SUCCESS) {
                throw new VulkanException(result, "Failed to create image");
            }
            this.imageHandle = imgBuf.get(0);

            // 内存需求
            VkMemoryRequirements memReqs = VkMemoryRequirements.malloc(stack);
            vkGetImageMemoryRequirements(vkDevice, imageHandle, memReqs);

            // 分配内存
            int memType = VulkanMemory.findMemoryType(
                    device.physicalDevice().device(),
                    memReqs.memoryTypeBits(),
                    desc.memory());

            this.memoryHandle = VulkanMemory.allocate(vkDevice, memReqs.size(), memType);

            // 绑定
            result = vkBindImageMemory(vkDevice, imageHandle, memoryHandle, 0);
            if (result != VK_SUCCESS) {
                throw new VulkanException(result, "Failed to bind image memory");
            }
        }

        // 注册 Cleaner（带配套显存：兜底销毁时 image 与 memory 一并释放）
        registration = CleanerRegistry.register(this, device, imageHandle, memoryHandle, CleanerRegistry.ResourceType.TEXTURE);
        device.stats().onTextureCreated();
    }

    @Override
    public TextureDesc desc() {
        return desc;
    }

    @Override
    public void update(TextureRegion region, ByteBuffer data) {
        // Stage 5 实现（需要 staging buffer + 命令缓冲）
        throw new UnsupportedOperationException("Texture update not yet implemented (Stage 5)");
    }

    @Override
    public ByteBuffer readback() {
        // P2
        throw new UnsupportedOperationException("Texture readback not yet implemented (P2)");
    }

    @Override
    public long handle() {
        return imageHandle;
    }

    long memoryHandle() {
        return memoryHandle;
    }

    /** 包内可见：子区间视图（{@link VulkanTextureView}）取宿主 image 句柄 */
    long imageHandle() {
        return imageHandle;
    }

    /** 包内可见：子区间视图的 VkImageViewType 映射（与 {@link #ensureView()} 默认视图同源） */
    static int viewTypeOf(cn.donting.javelin.rhi.types.TextureType type) {
        return switch (type) {
            case TYPE_1D -> VK_IMAGE_VIEW_TYPE_1D;
            case TYPE_2D -> VK_IMAGE_VIEW_TYPE_2D;
            case TYPE_2D_ARRAY -> VK_IMAGE_VIEW_TYPE_2D_ARRAY;
            case TYPE_3D -> VK_IMAGE_VIEW_TYPE_3D;
            case CUBE -> VK_IMAGE_VIEW_TYPE_CUBE;
            case CUBE_ARRAY -> VK_IMAGE_VIEW_TYPE_CUBE_ARRAY;
        };
    }

    /** 当前图像布局（包内可见：图执行器做屏障冗余消除、pipelineBarrier 回写） */
    TextureLayout layout() {
        return layout;
    }

    void setLayout(TextureLayout layout) {
        this.layout = layout;
    }

    /**
     * 获取或创建默认的 VkImageView（全尺寸、全 mip、全 layer）。
     * dynamic rendering 的附件需要 VkImageView 而非 VkImage。
     */
    long ensureView() {
        if (imageViewHandle == VK_NULL_HANDLE) {
            synchronized (this) {
                if (imageViewHandle == VK_NULL_HANDLE) {
                    imageViewHandle = createDefaultView();
                    viewRegistration = CleanerRegistry.register(this, device, imageViewHandle, CleanerRegistry.ResourceType.IMAGE_VIEW);
                }
            }
        }
        return imageViewHandle;
    }

    private long createDefaultView() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack);
            viewInfo.sType$Default();
            viewInfo.image(imageHandle);
            viewInfo.viewType(switch (desc.type()) {
                case TYPE_1D -> VK_IMAGE_VIEW_TYPE_1D;
                case TYPE_2D -> VK_IMAGE_VIEW_TYPE_2D;
                case TYPE_2D_ARRAY -> VK_IMAGE_VIEW_TYPE_2D_ARRAY;
                case TYPE_3D -> VK_IMAGE_VIEW_TYPE_3D;
                case CUBE -> VK_IMAGE_VIEW_TYPE_CUBE;
                case CUBE_ARRAY -> VK_IMAGE_VIEW_TYPE_CUBE_ARRAY;
            });
            viewInfo.format(toVkFormat(desc.format()));
            viewInfo.subresourceRange(VkImageSubresourceRange.calloc(stack)
                    .aspectMask(aspectMaskOf(desc.format()))
                    .baseMipLevel(0)
                    .levelCount(desc.mipLevels())
                    .baseArrayLayer(0)
                    .layerCount(desc.arrayLayers()));

            LongBuffer viewBuf = stack.mallocLong(1);
            int result = vkCreateImageView(device.vkDevice(), viewInfo, null, viewBuf);
            if (result != VK_SUCCESS) {
                throw new VulkanException(result, "Failed to create image view");
            }
            return viewBuf.get(0);
        }
    }

    static int aspectMaskOf(Format format) {
        return switch (format) {
            case D16_UNORM, D32_SFLOAT -> VK_IMAGE_ASPECT_DEPTH_BIT;
            case D24_UNORM_S8_UINT, D32_SFLOAT_S8_UINT -> VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;
            case S8_UINT -> VK_IMAGE_ASPECT_STENCIL_BIT;
            default -> VK_IMAGE_ASPECT_COLOR_BIT;
        };
    }

    @Override
    public void dispose() {
        if (disposed) return;
        disposed = true;
        device.stats().onTextureDisposed();
        if (viewRegistration != null) {
            viewRegistration.dispose();
        }
        registration.dispose();
    }

    /**
     * 格式能力校验（RHI-15）：按 desc.usage 逐项查 {@link FormatSupport}，
     * 缺 feature 直接抛——错误信息带设备名与缺失用途，便于定位机型/驱动差异。
     */
    private void validateFormatSupport(TextureDesc desc) {
        FormatSupport support = device.physicalDevice().formatSupport(desc.format());
        for (TextureUsage usage : desc.usage()) {
            if (!support.supports(usage)) {
                throw new IllegalStateException("纹理创建失败：格式 " + desc.format()
                        + " 在设备[" + device.physicalDevice().deviceName() + "] 上不支持用途 " + usage
                        + "（RHI-15 创建期格式能力校验；能力快照 = " + support + "）");
            }
        }
    }

    static int toVkFormat(Format format) {
        return switch (format) {
            case UNDEFINED -> VK_FORMAT_UNDEFINED;
            case R8_UNORM -> VK_FORMAT_R8_UNORM;
            case R8_SNORM -> VK_FORMAT_R8_SNORM;
            case R8_UINT -> VK_FORMAT_R8_UINT;
            case R8_SINT -> VK_FORMAT_R8_SINT;
            case R8G8_UNORM -> VK_FORMAT_R8G8_UNORM;
            case R8G8_SNORM -> VK_FORMAT_R8G8_SNORM;
            case R8G8_UINT -> VK_FORMAT_R8G8_UINT;
            case R8G8_SINT -> VK_FORMAT_R8G8_SINT;
            case R8G8B8A8_UNORM -> VK_FORMAT_R8G8B8A8_UNORM;
            case R8G8B8A8_SNORM -> VK_FORMAT_R8G8B8A8_SNORM;
            case R8G8B8A8_UINT -> VK_FORMAT_R8G8B8A8_UINT;
            case R8G8B8A8_SINT -> VK_FORMAT_R8G8B8A8_SINT;
            case R8G8B8A8_SRGB -> VK_FORMAT_R8G8B8A8_SRGB;
            case B8G8R8A8_UNORM -> VK_FORMAT_B8G8R8A8_UNORM;
            case B8G8R8A8_SRGB -> VK_FORMAT_B8G8R8A8_SRGB;
            case R16_SFLOAT -> VK_FORMAT_R16_SFLOAT;
            case R16G16_SFLOAT -> VK_FORMAT_R16G16_SFLOAT;
            case R16G16B16A16_SFLOAT -> VK_FORMAT_R16G16B16A16_SFLOAT;
            case R11G11B10_UFLOAT -> VK_FORMAT_B10G11R11_UFLOAT_PACK32;
            case R16_UINT -> VK_FORMAT_R16_UINT;
            case R16_SINT -> VK_FORMAT_R16_SINT;
            case R16G16_UINT -> VK_FORMAT_R16G16_UINT;
            case R16G16_SINT -> VK_FORMAT_R16G16_SINT;
            case R16G16B16A16_UINT -> VK_FORMAT_R16G16B16A16_UINT;
            case R16G16B16A16_SINT -> VK_FORMAT_R16G16B16A16_SINT;
            case R32_SFLOAT -> VK_FORMAT_R32_SFLOAT;
            case R32G32_SFLOAT -> VK_FORMAT_R32G32_SFLOAT;
            case R32G32B32_SFLOAT -> VK_FORMAT_R32G32B32_SFLOAT;
            case R32G32B32A32_SFLOAT -> VK_FORMAT_R32G32B32A32_SFLOAT;
            case R32_UINT -> VK_FORMAT_R32_UINT;
            case R32_SINT -> VK_FORMAT_R32_SINT;
            case R32G32_UINT -> VK_FORMAT_R32G32_UINT;
            case R32G32_SINT -> VK_FORMAT_R32G32_SINT;
            case R32G32B32A32_UINT -> VK_FORMAT_R32G32B32A32_UINT;
            case R32G32B32A32_SINT -> VK_FORMAT_R32G32B32A32_SINT;
            case D16_UNORM -> VK_FORMAT_D16_UNORM;
            case D32_SFLOAT -> VK_FORMAT_D32_SFLOAT;
            case D24_UNORM_S8_UINT -> VK_FORMAT_D24_UNORM_S8_UINT;
            case D32_SFLOAT_S8_UINT -> VK_FORMAT_D32_SFLOAT_S8_UINT;
            case S8_UINT -> VK_FORMAT_S8_UINT;
            case BC1_RGB_UNORM -> VK_FORMAT_BC1_RGB_UNORM_BLOCK;
            case BC1_RGB_SRGB -> VK_FORMAT_BC1_RGB_SRGB_BLOCK;
            case BC1_RGBA_UNORM -> VK_FORMAT_BC1_RGBA_UNORM_BLOCK;
            case BC1_RGBA_SRGB -> VK_FORMAT_BC1_RGBA_SRGB_BLOCK;
            case BC2_UNORM -> VK_FORMAT_BC2_UNORM_BLOCK;
            case BC2_SRGB -> VK_FORMAT_BC2_SRGB_BLOCK;
            case BC3_UNORM -> VK_FORMAT_BC3_UNORM_BLOCK;
            case BC3_SRGB -> VK_FORMAT_BC3_SRGB_BLOCK;
            case BC4_UNORM -> VK_FORMAT_BC4_UNORM_BLOCK;
            case BC4_SNORM -> VK_FORMAT_BC4_SNORM_BLOCK;
            case BC5_UNORM -> VK_FORMAT_BC5_UNORM_BLOCK;
            case BC5_SNORM -> VK_FORMAT_BC5_SNORM_BLOCK;
            case BC6H_UFLOAT -> VK_FORMAT_BC6H_UFLOAT_BLOCK;
            case BC6H_SFLOAT -> VK_FORMAT_BC6H_SFLOAT_BLOCK;
            case BC7_UNORM -> VK_FORMAT_BC7_UNORM_BLOCK;
            case BC7_SRGB -> VK_FORMAT_BC7_SRGB_BLOCK;
        };
    }

    private static int toVkImageType(TextureType type) {
        return switch (type) {
            case TYPE_1D -> VK_IMAGE_TYPE_1D;
            case TYPE_2D, TYPE_2D_ARRAY, CUBE, CUBE_ARRAY -> VK_IMAGE_TYPE_2D;
            case TYPE_3D -> VK_IMAGE_TYPE_3D;
        };
    }

    /** CUBE/CUBE_ARRAY 补 VK_IMAGE_CREATE_CUBE_COMPATIBLE_BIT（VkImageCreateInfo.flags） */
    private static int toVkImageCreateFlags(TextureType type) {
        return switch (type) {
            case CUBE, CUBE_ARRAY -> VK_IMAGE_CREATE_CUBE_COMPATIBLE_BIT;
            default -> 0;
        };
    }

    /** 包内可见：VulkanGraphicsPipeline 的 PSO rasterizationSamples 同源换算 */
    static int toVkSampleCount(SampleCount count) {
        return switch (count) {
            case COUNT_1 -> VK_SAMPLE_COUNT_1_BIT;
            case COUNT_2 -> VK_SAMPLE_COUNT_2_BIT;
            case COUNT_4 -> VK_SAMPLE_COUNT_4_BIT;
            case COUNT_8 -> VK_SAMPLE_COUNT_8_BIT;
            case COUNT_16 -> VK_SAMPLE_COUNT_16_BIT;
            case COUNT_32 -> VK_SAMPLE_COUNT_32_BIT;
            case COUNT_64 -> VK_SAMPLE_COUNT_64_BIT;
        };
    }

    private static int toVkImageUsage(java.util.Set<TextureUsage> usages) {
        int flags = 0;
        for (TextureUsage usage : usages) {
            switch (usage) {
                case TRANSFER_SRC -> flags |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
                case TRANSFER_DST -> flags |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
                case SAMPLED -> flags |= VK_IMAGE_USAGE_SAMPLED_BIT;
                case STORAGE -> flags |= VK_IMAGE_USAGE_STORAGE_BIT;
                case COLOR_ATTACHMENT -> flags |= VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
                case DEPTH_STENCIL_ATTACHMENT -> flags |= VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
                case TRANSIENT_ATTACHMENT -> flags |= VK_IMAGE_USAGE_TRANSIENT_ATTACHMENT_BIT;
                case INPUT_ATTACHMENT -> flags |= VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT;
            }
        }
        return flags;
    }
}
