package dev.ciderlight.backend;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

/**
 * Records into one MTLCommandBuffer per submit. Metal tracks hazards between passes itself, so
 * unlike the Vulkan backend no barriers are needed; we only pace the CPU to stay at most one
 * submit ahead of the GPU and defer releases until the GPU is done with them.
 */
public class MetalCommandEncoder implements CommandEncoderBackend {
    private static final long SUBMIT_TIMEOUT_NS = 5_000_000_000L;
    /**
     * Submits the GPU may still be working on while the next one is recorded. One keeps what is on screen close to the
     * mouse when the GPU is the limit; -Dciderlight.framesInFlight=2 trades a frame of input lag for a busier GPU.
     */
    private static final int FRAMES_IN_FLIGHT = Math.clamp(Integer.getInteger("ciderlight.framesInFlight", 1), 1, 3);

    private final MetalDevice device;
    private final MetalTransientMemory transientMemory;
    private final ArrayDeque<PendingDestroy> destroyQueue = new ArrayDeque<>();
    private List<Destroyable> currentDestroys = new ArrayList<>();
    private long currentSubmitIndex = 1L;
    private long completedSubmitIndex = 0L;
    private long frame;
    /** The autorelease pool opened with the current frame (MetalNative.poolPush). */
    private long framePool;
    @Nullable
    private MetalRenderPass currentRenderPass;
    // A whole-texture clear is held back until the next command: when that is a render pass drawing to the texture,
    // the clear becomes the pass's load action instead of a pass of its own that stores what the next one loads back.
    @Nullable
    private MetalTexture pendingColorClear;
    private final float[] pendingColor = new float[4];
    @Nullable
    private MetalTexture pendingDepthClear;
    private double pendingDepth;

    private static final boolean STATS = Boolean.getBoolean("ciderlight.stats") || Integer.getInteger("ciderlight.bench", 0) > 0;
    private long statsStart;
    private long statsWait;
    private int statsFrames;

    private void recordStats(final long waitNs) {
        long now = System.nanoTime();
        if (this.statsStart == 0L) {
            this.statsStart = now;
        }
        this.statsWait += waitNs;
        this.statsFrames++;
        if (now - this.statsStart >= 5_000_000_000L) {
            double ms = (now - this.statsStart) / 1e6 / this.statsFrames;
            org.slf4j.LoggerFactory.getLogger("Ciderlight").info(
                String.format(java.util.Locale.ROOT, "frame %.2f ms (%.0f fps), waiting on GPU %.2f ms", ms, 1000 / ms, this.statsWait / 1e6 / this.statsFrames)
            );
            this.statsStart = now;
            this.statsWait = 0L;
            this.statsFrames = 0;
        }
    }

    // ---- one-frame trace (-Dciderlight.trace=true): dumps passes and draws of the 600th submit ----
    private final StringBuilder traceLog = new StringBuilder();

    boolean tracing() {
        return this.currentSubmitIndex == 600L;
    }

    void trace(final String line) {
        this.traceLog.append(line).append('\n');
    }

    private record PendingDestroy(long submitIndex, List<Destroyable> objects) {
    }

    MetalCommandEncoder(final MetalDevice device) {
        this.device = device;
        this.transientMemory = new MetalTransientMemory(device, this);
    }

    /**
     * The command buffer being recorded for the current submit, created on first use. Clears still held back are
     * recorded first; only buffer-to-buffer copies, which cannot touch a texture, go around this with rawFrame().
     */
    long frame() {
        this.flushPendingClears();
        return this.rawFrame();
    }

    private long rawFrame() {
        if (this.frame == 0L) {
            // Metal autoreleases objects while a frame is recorded, and Java's threads never drain a pool of their own.
            this.framePool = MetalNative.poolPush();
            this.frame = MetalNative.frameBegin(this.device.context());
        }
        return this.frame;
    }

    private void flushPendingClears() {
        this.flushPendingColorClear();
        this.flushPendingDepthClear();
    }

    private void flushPendingColorClear() {
        MetalTexture color = this.pendingColorClear;
        if (color != null) {
            this.pendingColorClear = null;
            float[] c = this.pendingColor;
            MetalNative.clearTexture(this.rawFrame(), color.handle(), -1, c[0], c[1], c[2], c[3], 0.0);
        }
    }

    private void flushPendingDepthClear() {
        MetalTexture depth = this.pendingDepthClear;
        if (depth != null) {
            this.pendingDepthClear = null;
            MetalNative.clearTexture(this.rawFrame(), depth.handle(), -1, 0.0F, 0.0F, 0.0F, 0.0F, this.pendingDepth);
        }
    }

    void queueForDestroy(final Destroyable destroyable) {
        this.currentDestroys.add(destroyable);
    }

    long currentSubmitIndex() {
        return this.currentSubmitIndex;
    }

    /** The latest submit the GPU is known to have finished. */
    long completedSubmitIndex() {
        return Math.max(this.completedSubmitIndex, MetalNative.contextCompleted(this.device.context()));
    }

    private void checkNotInPass(final String what) {
        if (this.currentRenderPass != null) {
            throw new IllegalStateException("Cannot " + what + " while inside a render pass");
        }
    }

    @Override
    public void submit() {
        this.checkNotInPass("submit");
        if (MetalRenderPass.TRACE_ENABLED && this.tracing()) {
            org.slf4j.LoggerFactory.getLogger("Ciderlight").info("Frame trace:\n{}", this.traceLog);
        }
        this.transientMemory.endSubmit();
        long index = this.currentSubmitIndex;
        MetalNative.frameCommit(this.frame(), index);
        this.frame = 0L;
        MetalNative.poolPop(this.framePool);
        this.framePool = 0L;
        this.destroyQueue.add(new PendingDestroy(index, this.currentDestroys));
        this.currentDestroys = new ArrayList<>();
        this.currentSubmitIndex++;
        long waitStart = System.nanoTime();
        long awaited = index - FRAMES_IN_FLIGHT;
        if (HitchTrace.ENABLED) {
            HitchTrace.mark("submit");
        }
        if (!this.awaitSubmitCompletion(awaited, SUBMIT_TIMEOUT_NS, HitchTrace.GPU_WAIT)) {
            throw new IllegalStateException("Ciderlight: GPU did not finish submit " + awaited + " within 5s");
        }
        if (STATS) {
            this.recordStats(System.nanoTime() - waitStart);
        }
    }

    boolean awaitSubmitCompletion(final long submitIndex, final long timeoutNs) {
        return this.awaitSubmitCompletion(submitIndex, timeoutNs, HitchTrace.FENCE_WAIT);
    }

    /** `waitKind`: the HitchTrace category the wait is counted under. */
    private boolean awaitSubmitCompletion(final long submitIndex, final long timeoutNs, final int waitKind) {
        if (this.completedSubmitIndex < submitIndex) {
            if (submitIndex >= this.currentSubmitIndex) {
                if (timeoutNs == 0L) {
                    return false;
                }
                throw new IllegalStateException("Cannot wait on a fence for the current submit");
            }
            long waitStart = System.nanoTime();
            boolean done = MetalNative.contextWait(this.device.context(), submitIndex, timeoutNs);
            if (HitchTrace.ENABLED) {
                HitchTrace.add(waitKind, System.nanoTime() - waitStart);
            }
            if (!done) {
                return false;
            }
            this.completedSubmitIndex = submitIndex;
        }
        this.runCompletedDestroys();
        return true;
    }

    private void runCompletedDestroys() {
        long start = System.nanoTime();
        this.runCompletedDestroysNow();
        if (HitchTrace.ENABLED) {
            long took = System.nanoTime() - start;
            if (took >= 100_000L) {
                HitchTrace.add(HitchTrace.DESTROY, took);
            }
        }
    }

    private void runCompletedDestroysNow() {
        while (!this.destroyQueue.isEmpty() && this.destroyQueue.peekFirst().submitIndex() <= this.completedSubmitIndex) {
            for (Destroyable destroyable : this.destroyQueue.pollFirst().objects()) {
                destroyable.destroy();
            }
        }
    }

    void destroy() {
        if (this.frame != 0L) {
            this.submit();
        }
        MetalNative.contextWait(this.device.context(), this.currentSubmitIndex - 1L, -1L);
        this.completedSubmitIndex = this.currentSubmitIndex - 1L;
        this.runCompletedDestroys();
        this.currentDestroys.forEach(Destroyable::destroy);
        this.currentDestroys.clear();
        this.transientMemory.destroy();
    }

    @Override
    public TransientMemory transientMemory() {
        return this.transientMemory;
    }

    // ---- render passes ----

    @Override
    public RenderPassBackend createRenderPass(final RenderPassDescriptor descriptor) {
        this.checkNotInPass("begin a render pass");
        MetalPassLayout plan = MetalPassLayout.of(descriptor.layout());
        GpuTextureView first = descriptor.attachments().getFirst().textureView();
        int width = first.getWidth(0);
        int height = first.getHeight(0);
        int[] colorAttachments = plan.encoderColors(descriptor.layout(), 0);
        int depthAttachment = plan.encoderDepth(descriptor.layout(), 0);
        long color0 = colorAttachments.length > 0 && colorAttachments[0] >= 0
            ? ((MetalTextureView)descriptor.attachments().get(colorAttachments[0]).textureView()).texture().handle() : 0L;
        long depth = depthAttachment >= 0 ? ((MetalTextureView)descriptor.attachments().get(depthAttachment).textureView()).texture().handle() : 0L;
        if (MetalRenderPass.TRACE_ENABLED && this.tracing()) {
            StringBuilder b = new StringBuilder("  PASS ").append(descriptor.label().get()).append(plan.merged ? "" : " (split)").append(" attachments=");
            for (RenderPassDescriptor.Attachment a : descriptor.attachments()) {
                b.append(a.textureView().texture().getLabel()).append('(').append(a.textureView().texture().getFormat()).append(' ')
                    .append(width).append('x').append(height).append(a.load() ? "" : " dontLoad").append(a.store() ? "" : " dontStore").append("),");
            }
            this.trace(b.toString());
        }
        boolean main = MetalShaders.ENABLED && depth != 0L && colorAttachments.length == 1 && "Main".equals(descriptor.label().get());
        long frame = this.frame();
        if (main) {
            long start = System.nanoTime();
            this.device.shaders().prepareMain(frame, color0, depth, width, height);
            if (HitchTrace.ENABLED) {
                HitchTrace.mark("main");
                HitchTrace.add(HitchTrace.SHADERS, System.nanoTime() - start);
            }
        }
        if (MetalNative.GPU_PROFILE || HitchTrace.profiling()) {
            MetalNative.profileLabel(descriptor.label().get());
        }
        if (isPartial(descriptor)) {
            this.clearRenderArea(descriptor);
        }
        long enc = this.beginSubpassEncoder(descriptor, plan, 0, width, height);
        boolean hand = MetalShaders.ENABLED && "Item in hand".equals(descriptor.label().get());
        this.currentRenderPass = new MetalRenderPass(
            this.device, this, enc, descriptor.renderArea(), width, height, depthAttachment >= 0, main, hand, descriptor, plan
        );
        if (hand) {
            this.device.shaders().bindHand(enc, width, height);
        }
        if (main) {
            this.currentRenderPass.setMainTargets(color0, depth);
            this.device.shaders().bindFrame(enc);
        }
        return this.currentRenderPass;
    }

    /** Whether the pass is limited to a part of its attachments, such as one slot of the GUI's item atlas. */
    private static boolean isPartial(final RenderPassDescriptor descriptor) {
        return descriptor.renderArea() != null && !descriptor.renderArea().fillsTexture(descriptor.attachments().getFirst().textureView());
    }

    /**
     * Clears the render area of a partial pass's attachments, ahead of the pass. Metal's load actions always cover the
     * whole texture, while the pass's clear values must leave everything outside the render area alone. The stencil is
     * not cleared: vanilla has no partial pass with one.
     */
    private void clearRenderArea(final RenderPassDescriptor descriptor) {
        RenderPass.RenderArea area = descriptor.renderArea();
        RenderPassDescriptor.Attachment depth = null;
        for (RenderPassDescriptor.Attachment attachment : descriptor.attachments()) {
            if (attachment.clearValue() != null && !attachment.textureView().texture().getFormat().hasColorAspect()) {
                depth = attachment;
            }
        }
        for (RenderPassDescriptor.Attachment color : descriptor.attachments()) {
            if (color.clearValue() == null || !color.textureView().texture().getFormat().hasColorAspect()) {
                continue;
            }
            // The depth goes along with the first color attachment of its mip level, to save a pass.
            boolean both = depth != null && depth.textureView().baseMipLevel() == color.textureView().baseMipLevel();
            this.clearRegion(color, both ? depth : null, area);
            if (both) {
                depth = null;
            }
        }
        if (depth != null) {
            this.clearRegion(null, depth, area);
        }
    }

    private void clearRegion(
        final RenderPassDescriptor.@Nullable Attachment color, final RenderPassDescriptor.@Nullable Attachment depth, final RenderPass.RenderArea area
    ) {
        Vector4fc c = color != null ? color.clearValue().color() : new org.joml.Vector4f();
        MetalNative.clearRegion(
            this.frame(), color != null ? handle(color.textureView().texture()) : 0L, depth != null ? handle(depth.textureView().texture()) : 0L,
            (color != null ? color : depth).textureView().baseMipLevel(), area.x(), area.y(), area.width(), area.height(),
            c.x(), c.y(), c.z(), c.w(), depth != null ? depth.clearValue().depth() : 0.0F
        );
    }

    /**
     * Opens the Metal encoder for one subpass of a pass: subpass 0 of a merged pass covers the whole pass. Load and
     * store actions follow the descriptor at the first and last subpass that uses each attachment; in between, a split
     * pass keeps them in memory. A queued full-texture clear of a loaded attachment becomes its load action. A partial
     * pass loads and stores everything, for what lies outside its render area (clearRenderArea has done its clears).
     */
    long beginSubpassEncoder(final RenderPassDescriptor descriptor, final MetalPassLayout plan, final int subpass, final int width, final int height) {
        int[] colorAttachments = plan.encoderColors(descriptor.layout(), subpass);
        int depthAttachment = plan.encoderDepth(descriptor.layout(), subpass);
        int[][] use = plan.merged ? null : plan.attachmentUse(descriptor.layout());
        boolean partial = isPartial(descriptor);
        int count = colorAttachments.length;
        long[] colors = new long[count];
        int[] mips = new int[count];
        float[] clears = new float[Math.max(count, 1) * 4];
        int clearMask = 0;
        int discardMask = 0;
        int storeDiscardMask = 0;
        for (int i = 0; i < count; i++) {
            int a = colorAttachments[i];
            if (a < 0) {
                continue;
            }
            RenderPassDescriptor.Attachment attachment = descriptor.attachments().get(a);
            MetalTextureView view = (MetalTextureView)attachment.textureView();
            colors[i] = view.texture().handle();
            mips[i] = view.baseMipLevel();
            boolean firstUse = use == null || use[0][a] == subpass;
            boolean lastUse = use == null || use[1][a] == subpass;
            if (firstUse) {
                RenderPassDescriptor.Attachment.ClearValue clear = attachment.clearValue();
                if (view.texture() == this.pendingColorClear && view.texture().getMipLevels() == 1) {
                    this.pendingColorClear = null;
                    clearMask |= 1 << i;
                    System.arraycopy(this.pendingColor, 0, clears, i * 4, 4);
                }
                if (clear != null && !partial) {
                    clearMask |= 1 << i;
                    clears[i * 4] = clear.color().x();
                    clears[i * 4 + 1] = clear.color().y();
                    clears[i * 4 + 2] = clear.color().z();
                    clears[i * 4 + 3] = clear.color().w();
                } else if ((clearMask & (1 << i)) == 0 && !attachment.load() && !partial) {
                    discardMask |= 1 << i;
                }
            }
            if (lastUse && !attachment.store() && !partial) {
                storeDiscardMask |= 1 << i;
            }
        }
        long depth = 0L;
        int depthMip = 0;
        int depthFlags = 0;
        double clearDepthValue = 0.0;
        if (depthAttachment >= 0) {
            RenderPassDescriptor.Attachment attachment = descriptor.attachments().get(depthAttachment);
            MetalTextureView view = (MetalTextureView)attachment.textureView();
            depth = view.texture().handle();
            depthMip = view.baseMipLevel();
            boolean firstUse = use == null || use[0][depthAttachment] == subpass;
            boolean lastUse = use == null || use[1][depthAttachment] == subpass;
            if (firstUse) {
                if (view.texture() == this.pendingDepthClear && view.texture().getMipLevels() == 1) {
                    this.pendingDepthClear = null;
                    depthFlags |= MetalNative.DEPTH_CLEAR;
                    clearDepthValue = this.pendingDepth;
                }
                if (attachment.clearValue() != null && !partial) {
                    depthFlags |= MetalNative.DEPTH_CLEAR;
                    clearDepthValue = attachment.clearValue().depth();
                } else if ((depthFlags & MetalNative.DEPTH_CLEAR) == 0 && !attachment.load() && !partial) {
                    depthFlags |= MetalNative.DEPTH_DONT_LOAD;
                }
            }
            if (lastUse && !attachment.store() && !partial) {
                depthFlags |= MetalNative.DEPTH_DONT_STORE;
            }
        }
        return MetalNative.passBegin(
            this.frame(), colors, mips, clearMask, discardMask, storeDiscardMask, clears, depth, depthMip, depthFlags, clearDepthValue, width, height
        );
    }

    /**
     * Ends the current main-pass encoder, snapshots the opaque scene for reflections, and opens a new
     * encoder on the same targets (loading their contents). The caller re-applies its state.
     */
    long splitMainPass(final MetalRenderPass pass, final long color, final long depth, final int width, final int height) {
        pass.endForSplit();
        this.device.shaders().snapshotOpaque(this.frame());
        MetalNative.profileLabel("Main (translucent)");
        long enc = MetalNative.passBegin(this.frame(), new long[]{color}, new int[]{0}, 0, new float[4], depth, 0, false, 0.0, width, height);
        this.device.shaders().bindFrame(enc);
        return enc;
    }

    @Override
    public void submitRenderPass() {
        if (this.currentRenderPass == null) {
            throw new IllegalStateException("Cannot submit a renderpass if one hasn't been started!");
        }
        this.currentRenderPass.end();
        boolean main = this.currentRenderPass.isMain();
        this.currentRenderPass = null;
        if (main) {
            this.finishWorld();
        }
    }

    void finishWorld() {
        long start = System.nanoTime();
        this.device.shaders().endMain(this.frame());
        if (HitchTrace.ENABLED) {
            HitchTrace.mark("mainEnd");
            HitchTrace.add(HitchTrace.SHADERS, System.nanoTime() - start);
        }
    }

    // ---- clears ----

    private static long handle(final GpuTexture texture) {
        return ((MetalTexture)texture).handle();
    }

    @Override
    public void clearColorTexture(final GpuTexture colorTexture, final Vector4fc clearColor) {
        this.checkNotInPass("clear");
        if (this.pendingColorClear != colorTexture) {
            this.flushPendingColorClear();
        }
        this.pendingColorClear = (MetalTexture)colorTexture;
        this.pendingColor[0] = clearColor.x();
        this.pendingColor[1] = clearColor.y();
        this.pendingColor[2] = clearColor.z();
        this.pendingColor[3] = clearColor.w();
    }

    @Override
    public void clearColorAndDepthTextures(final GpuTexture colorTexture, final Vector4fc clearColor, final GpuTexture depthTexture, final double clearDepth) {
        this.clearColorTexture(colorTexture, clearColor);
        this.clearDepthTexture(depthTexture, clearDepth);
    }

    @Override
    public void clearStencilTexture(final GpuTexture texture, final byte value) {
        this.checkNotInPass("clear");
        this.flushPendingDepthClear(); // a depth clear queued before this one also clears the stencil
        MetalNative.clearStencil(this.rawFrame(), ((MetalTexture)texture).handle(), value & 0xFF);
    }

    @Override
    public void clearDepthTexture(final GpuTexture depthTexture, final double clearDepth) {
        this.checkNotInPass("clear");
        if (this.pendingDepthClear != depthTexture) {
            this.flushPendingDepthClear();
        }
        this.pendingDepthClear = (MetalTexture)depthTexture;
        this.pendingDepth = clearDepth;
    }

    // ---- copies ----

    @Override
    public void writeToBuffer(final GpuBufferSlice destination, final ByteBuffer data) {
        this.checkNotInPass("write to a buffer");
        int size = data.remaining();
        if (MetalRenderPass.TRACE_ENABLED && this.tracing()) {
            this.trace("  WRITE " + destination.buffer().getClass().getSimpleName() + " size=" + size + " bufsize=" + destination.buffer().size() + " usage=" + destination.buffer().usage());
        }
        if (HitchTrace.ENABLED) {
            HitchTrace.upload(size);
        }
        ((MetalBuffer)destination.buffer()).recordWrite(destination.offset(), data);
        GpuBufferSlice staging = this.transientMemory.uploadStaging(data, 4L, GpuBuffer.USAGE_COPY_SRC);
        ((MetalBuffer)destination.buffer()).recordGpuWrite(
            this.currentSubmitIndex, destination.offset(), size, ((MetalBuffer)staging.buffer()).contents() + staging.offset()
        );
        MetalNative.blitCopyBuffer(
            this.rawFrame(), ((MetalBuffer)staging.buffer()).handle(), staging.offset(), ((MetalBuffer)destination.buffer()).handle(), destination.offset(), size
        );
    }

    @Override
    public void copyToBuffer(final GpuBufferSlice source, final GpuBufferSlice target) {
        this.checkNotInPass("copy buffers");
        if (MetalRenderPass.TRACE_ENABLED && this.tracing()) {
            this.trace("  COPY size=" + source.length());
        }
        MetalBuffer from = (MetalBuffer)source.buffer();
        long bytes = from.readable(this.currentSubmitIndex, this.completedSubmitIndex(), source.offset());
        ((MetalBuffer)target.buffer()).recordGpuWrite(
            this.currentSubmitIndex, target.offset(), source.length(), bytes != 0L && from.readableLength() >= source.length() ? bytes : 0L
        );
        MetalNative.blitCopyBuffer(
            this.rawFrame(), ((MetalBuffer)source.buffer()).handle(), source.offset(), ((MetalBuffer)target.buffer()).handle(), target.offset(), source.length()
        );
    }

    @Override
    public void writeToTexture(
        final GpuTexture destination, final ByteBuffer source, final int mipLevel, final int depthOrLayer, final int destX, final int destY,
        final int width, final int height
    ) {
        this.checkNotInPass("write to a texture");
        int bpp = destination.getFormat().blockSize();
        if (HitchTrace.ENABLED) {
            HitchTrace.upload(source.remaining());
        }
        GpuBufferSlice staging = this.transientMemory.uploadStaging(source, Math.max(16L, bpp), GpuBuffer.USAGE_COPY_SRC);
        MetalNative.blitBufferToTexture(
            this.frame(), ((MetalBuffer)staging.buffer()).handle(), staging.offset(), (long)width * bpp, (long)width * height * bpp,
            handle(destination), depthOrLayer, mipLevel, destX, destY, width, height
        );
    }

    @Override
    public void copyBufferToTexture(
        final GpuBufferSlice source, final int sourceX, final int sourceY, final int sourceWidth, final int sourceHeight, final GpuTexture destination,
        final int destinationX, final int destinationY, final int copyWidth, final int copyHeight, final int mipLevel, final int arrayLayer
    ) {
        this.checkNotInPass("copy to a texture");
        int bpp = destination.getFormat().blockSize();
        long skip = ((long)sourceX + (long)sourceY * sourceWidth) * bpp;
        MetalNative.blitBufferToTexture(
            this.frame(), ((MetalBuffer)source.buffer()).handle(), source.offset() + skip, (long)sourceWidth * bpp, (long)sourceWidth * sourceHeight * bpp,
            handle(destination), arrayLayer, mipLevel, destinationX, destinationY, copyWidth, copyHeight
        );
    }

    @Override
    public void copyTextureToBuffer(
        final GpuTexture source, final GpuBuffer destination, final long offset, final int mipLevel, final int x, final int y, final int width,
        final int height
    ) {
        // 26.4 has no completion callback here: callers fence the submit and map the buffer when it has landed.
        this.checkNotInPass("copy from a texture");
        int bpp = source.getFormat() == com.mojang.renderpearl.api.GpuFormat.D32_FLOAT_S8_UINT ? 4 : source.getFormat().blockSize();
        MetalNative.blitTextureToBuffer(
            this.frame(), handle(source), mipLevel, x, y, width, height, ((MetalBuffer)destination).handle(), offset, (long)width * bpp
        );
    }

    @Override
    public void copyTextureToTexture(
        final GpuTexture source, final GpuTexture destination, final int mipLevel, final int destX, final int destY,
        final int sourceX, final int sourceY, final int width, final int height
    ) {
        this.checkNotInPass("copy textures");
        MetalNative.blitTextureToTexture(this.frame(), handle(source), handle(destination), mipLevel, sourceX, sourceY, destX, destY, width, height);
    }

    // ---- sync and queries ----

    @Override
    public GpuFence createFence() {
        // Deliberately one submit late. Minecraft fences its ring buffers (MappableRingBuffer) right after submit(),
        // when the current submit is still empty, so this waits for the frame after the one that used the buffer.
        // That caps the CPU at about one frame ahead of the GPU despite FRAMES_IN_FLIGHT. Using
        // currentSubmitIndex - 1 for an empty submit is the exact fence, but it measured worse: 1% lows of
        // 112-118 vs 143-147 fps in the benchmark, with no gain when GPU-bound. Keep it unless that changes.
        long submitIndex = this.currentSubmitIndex;
        return new GpuFence() {
            private boolean completed;

            @Override
            public boolean awaitCompletion(final long timeoutNs) {
                if (!this.completed) {
                    this.completed = MetalCommandEncoder.this.awaitSubmitCompletion(submitIndex, timeoutNs);
                }
                return this.completed;
            }

            @Override
            public void close() {
                this.completed = true;
            }
        };
    }

    @Override
    public void writeTimestamp(final GpuQueryPool pool, final int index) {
        // GPU timestamps are not wired up yet; queries report no value.
    }

    void presentBlit(final long drawable, final GpuTextureView source, final int width, final int height, final double minDuration) {
        this.checkNotInPass("present");
        MetalNative.present(this.frame(), drawable, ((MetalTextureView)source).handle(), width, height, minDuration);
    }
}
