package dev.ciderlight.backend;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import it.unimi.dsi.fastutil.bytes.ByteList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How a renderpearl {@link RenderPassLayout} maps onto Metal render passes.
 *
 * <p>Metal has no subpasses. When the layout's color attachments fit in tile memory together (every vanilla layout,
 * the OIT one included), the whole pass is one render encoder: each color attachment gets a fixed Metal color slot,
 * pipelines write their subpass's outputs to those slots, and input attachments are read straight from tile memory
 * with framebuffer fetch ({@code [[color(slot)]]}). nextSubpass() then costs nothing on the GPU, and attachments the
 * pass does not store never leave the tile.
 *
 * <p>A layout that does not fit is split: one encoder per subpass, outputs at the subpass's own color indices, and
 * input attachments sampled as textures, the way the OpenGL backend does it.
 */
public final class MetalPassLayout {
    /** Apple GPUs (Apple7 and newer): bytes of color render target storage per pixel across all attachments. */
    static final int TILE_BYTES_PER_PIXEL = 64;
    static final int MAX_COLOR_ATTACHMENTS = 8;

    private static final ConcurrentHashMap<RenderPassLayout, MetalPassLayout> CACHE = new ConcurrentHashMap<>();

    /** Layout attachment index -> Metal color slot in merged mode, -1 for the depth/stencil attachment. */
    private final int[] colorSlot;
    private final GpuFormat[] slotFormats;
    /** Layout attachment index of the depth/stencil attachment, -1 if none. */
    final int depthAttachment;
    /** True: one encoder for the whole pass, inputs read from tile memory. */
    final boolean merged;
    final int subpassCount;

    private MetalPassLayout(final RenderPassLayout layout) {
        List<GpuFormat> formats = layout.attachmentFormats();
        this.colorSlot = new int[formats.size()];
        int colors = 0;
        int depth = -1;
        int bytes = 0;
        for (int i = 0; i < formats.size(); i++) {
            GpuFormat format = formats.get(i);
            if (format.hasColorAspect()) {
                this.colorSlot[i] = colors++;
                bytes += format.blockSize();
            } else {
                this.colorSlot[i] = -1;
                depth = i;
            }
        }
        this.slotFormats = new GpuFormat[colors];
        for (int i = 0; i < formats.size(); i++) {
            if (this.colorSlot[i] >= 0) {
                this.slotFormats[this.colorSlot[i]] = formats.get(i);
            }
        }
        this.depthAttachment = depth;
        this.subpassCount = layout.subpasses().size();
        // A single subpass is always one encoder; with more, merge only when every attachment fits in the tile at once.
        this.merged = this.subpassCount == 1 || (colors <= MAX_COLOR_ATTACHMENTS && bytes <= TILE_BYTES_PER_PIXEL);
    }

    public static MetalPassLayout of(final RenderPassLayout layout) {
        return CACHE.computeIfAbsent(layout, MetalPassLayout::new);
    }

    /** Metal color slot of a layout attachment in merged mode (-1: depth/stencil). */
    int colorSlot(final int attachment) {
        return this.colorSlot[attachment];
    }

    int colorSlotCount() {
        return this.slotFormats.length;
    }

    GpuFormat slotFormat(final int slot) {
        return this.slotFormats[slot];
    }

    /**
     * Where a subpass's fragment output location {@code i} lands: the Metal color slot in merged mode, or {@code i}
     * itself when the subpass has its own encoder (-1: the location is unused).
     */
    int[] outputSlots(final RenderPassLayout.Subpass subpass) {
        ByteList colors = subpass.colorAttachments();
        int[] slots = new int[colors.size()];
        for (int i = 0; i < slots.length; i++) {
            int attachment = colors.getByte(i);
            slots[i] = attachment < 0 ? -1 : this.merged ? this.colorSlot[attachment] : i;
        }
        return slots;
    }

    /** Metal color slot that input attachment {@code k} is fetched from in merged mode (-1: unused). */
    int[] inputSlots(final RenderPassLayout.Subpass subpass) {
        ByteList inputs = subpass.inputAttachments();
        int[] slots = new int[inputs.size()];
        for (int k = 0; k < slots.length; k++) {
            int attachment = inputs.getByte(k);
            slots[k] = attachment < 0 ? -1 : this.colorSlot[attachment];
        }
        return slots;
    }

    /** The layout attachment indices one encoder binds as colors, by color index: all of them, or one subpass's. */
    int[] encoderColors(final RenderPassLayout layout, final int subpass) {
        if (this.merged) {
            int[] attachments = new int[this.slotFormats.length];
            for (int i = 0; i < this.colorSlot.length; i++) {
                if (this.colorSlot[i] >= 0) {
                    attachments[this.colorSlot[i]] = i;
                }
            }
            return attachments;
        }
        ByteList colors = layout.subpass(subpass).colorAttachments();
        int[] attachments = new int[colors.size()];
        for (int i = 0; i < attachments.length; i++) {
            attachments[i] = colors.getByte(i);
        }
        return attachments;
    }

    /** The depth/stencil attachment one encoder binds, or -1. */
    int encoderDepth(final RenderPassLayout layout, final int subpass) {
        return this.merged ? this.depthAttachment : layout.subpass(subpass).depthStencilAttachment();
    }

    /** First and last subpass that touch each attachment, for load/store actions when the pass is split. */
    int[][] attachmentUse(final RenderPassLayout layout) {
        int n = this.colorSlot.length;
        int[] first = new int[n];
        int[] last = new int[n];
        Arrays.fill(first, Integer.MAX_VALUE);
        Arrays.fill(last, -1);
        for (RenderPassLayout.Subpass subpass : layout.subpasses()) {
            int s = subpass.index();
            for (ByteList list : List.of(subpass.colorAttachments(), subpass.inputAttachments())) {
                for (int i = 0; i < list.size(); i++) {
                    int a = list.getByte(i);
                    if (a >= 0) {
                        first[a] = Math.min(first[a], s);
                        last[a] = Math.max(last[a], s);
                    }
                }
            }
            int d = subpass.depthStencilAttachment();
            if (d >= 0) {
                first[d] = Math.min(first[d], s);
                last[d] = Math.max(last[d], s);
            }
        }
        return new int[][]{first, last};
    }
}
