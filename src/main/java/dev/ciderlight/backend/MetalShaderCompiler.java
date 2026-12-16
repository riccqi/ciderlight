package dev.ciderlight.backend;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import java.nio.IntBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.Spv;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcReflectedResource;
import org.lwjgl.util.spvc.SpvcMslResourceBinding;

/**
 * Translates the SPIR-V that renderpearl produces from Minecraft's GLSL into Metal Shading
 * Language with SPIRV-Cross. Bindings follow the fixed argument-table layout in ciderlight.m:
 * uniform i -> buffer/texture/sampler i, push constants -> buffer 15, vertex buffers -> 16+.
 */
public final class MetalShaderCompiler {
    static final int PUSH_CONSTANT_BUFFER = 15;
    private static final int MSL_VERSION_3_0 = 30000;
    private static final int EXECUTION_MODEL_VERTEX = 0;
    private static final int EXECUTION_MODEL_FRAGMENT = 4;

    public record Result(String source, String entryPoint) {
    }

    private MetalShaderCompiler() {
    }

    /** No remapping: fragment output location i is color attachment i, and there are no input attachments. */
    static final int[] NO_SLOTS = new int[0];

    public static Result translate(final SpvModule shader, final int uniformCount, final boolean points) {
        return translate(shader, uniformCount, points, null, NO_SLOTS);
    }

    /**
     * @param outputSlots for a fragment shader, the Metal color index each output location is written to (null: as is)
     * @param inputSlots for a fragment shader in a merged pass, the Metal color index each input attachment is read
     *     from with framebuffer fetch; empty when inputs are sampled as textures instead
     */
    public static Result translate(
        final SpvModule shader, final int uniformCount, final boolean points, final int @org.jspecify.annotations.Nullable [] outputSlots,
        final int[] inputSlots
    ) {
        SpvModule module = shader;
        int model = module.type() == ShaderType.VERTEX ? EXECUTION_MODEL_VERTEX : EXECUTION_MODEL_FRAGMENT;
        IntBuffer spirv = module.spv().asIntBuffer();
        long context = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer ptr = stack.callocPointer(1);
            check(Spvc.spvc_context_create(ptr), "create context");
            context = ptr.get(0);
            check(Spvc.spvc_context_parse_spirv(context, spirv, spirv.remaining(), ptr), "parse SPIR-V");
            long ir = ptr.get(0);
            check(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_MSL, ir, Spvc.SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, ptr), "create compiler");
            long compiler = ptr.get(0);

            check(Spvc.spvc_compiler_create_compiler_options(compiler, ptr), "create options");
            long options = ptr.get(0);
            Spvc.spvc_compiler_options_set_uint(options, Spvc.SPVC_COMPILER_OPTION_MSL_VERSION, MSL_VERSION_3_0);
            Spvc.spvc_compiler_options_set_uint(options, Spvc.SPVC_COMPILER_OPTION_MSL_PLATFORM, Spvc.SPVC_MSL_PLATFORM_MACOS);
            Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_MSL_TEXTURE_BUFFER_NATIVE, true);
            // Metal rejects a [[point_size]] output on non-point pipelines, so only emit it for points.
            Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_BUILTIN, points);
            Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_DEFAULT, points);
            if (model == EXECUTION_MODEL_VERTEX) {
                // Metal's framebuffer Y runs opposite to Vulkan/GL memory order; flipping here keeps
                // render targets laid out exactly like the other backends, so sampling just works.
                Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_FLIP_VERTEX_Y, true);
            }
            boolean fetchInputs = model == EXECUTION_MODEL_FRAGMENT && inputSlots.length > 0;
            if (fetchInputs) {
                // Input attachments become [[color(n)]] reads of the pixel in tile memory: Apple GPUs only, which is
                // all Ciderlight runs on.
                Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_MSL_FRAMEBUFFER_FETCH_SUBPASS, true);
            }
            check(Spvc.spvc_compiler_install_compiler_options(compiler, options), "install options");
            // Uniform binding -> tile color slot, for input attachments read with framebuffer fetch.
            int[] fetchSlots = new int[uniformCount];
            java.util.Arrays.fill(fetchSlots, -1);
            if (model == EXECUTION_MODEL_FRAGMENT && (outputSlots != null || fetchInputs)) {
                remap(compiler, stack, ptr, outputSlots, fetchInputs ? inputSlots : NO_SLOTS, fetchSlots);
            }

            SpvcMslResourceBinding binding = SpvcMslResourceBinding.calloc(stack);
            for (int i = 0; i < uniformCount; i++) {
                Spvc.spvc_msl_resource_binding_init(binding);
                // SPIRV-Cross emits a fetched input's [[color(n)]] from its resource binding, which takes precedence
                // over its InputAttachmentIndex: give it the tile slot there too.
                int texture = fetchSlots[i] >= 0 ? fetchSlots[i] : i;
                binding.stage(model).desc_set(0).binding(i).msl_buffer(i).msl_texture(texture).msl_sampler(i);
                check(Spvc.spvc_compiler_msl_add_resource_binding(compiler, binding), "add resource binding");
            }
            Spvc.spvc_msl_resource_binding_init(binding);
            binding.stage(model)
                .desc_set(Spvc.SPVC_MSL_PUSH_CONSTANT_DESC_SET)
                .binding(Spvc.SPVC_MSL_PUSH_CONSTANT_BINDING)
                .msl_buffer(PUSH_CONSTANT_BUFFER);
            check(Spvc.spvc_compiler_msl_add_resource_binding(compiler, binding), "add push constant binding");

            check(Spvc.spvc_compiler_set_entry_point(compiler, shader.entryPoint(), model), "set entry point");
            check(Spvc.spvc_compiler_compile(compiler, ptr), "compile to MSL");
            String source = MemoryUtil.memUTF8(ptr.get(0));
            String entry = Spvc.spvc_compiler_get_cleansed_entry_point_name(compiler, shader.entryPoint(), model);
            return new Result(source, entry);
        } finally {
            if (context != 0L) {
                Spvc.spvc_context_destroy(context);
            }
        }
    }

    /** Moves fragment outputs and input attachments to the Metal color slots of the pass the pipeline draws in. */
    private static void remap(final long compiler, final MemoryStack stack, final PointerBuffer ptr, final int @org.jspecify.annotations.Nullable [] outputSlots,
        final int[] inputSlots, final int[] fetchSlots) {
        check(Spvc.spvc_compiler_create_shader_resources(compiler, ptr), "create shader resources");
        long resources = ptr.get(0);
        PointerBuffer list = stack.mallocPointer(1);
        PointerBuffer count = stack.mallocPointer(1);
        if (outputSlots != null) {
            check(Spvc.spvc_resources_get_resource_list_for_type(resources, Spvc.SPVC_RESOURCE_TYPE_STAGE_OUTPUT, list, count), "list outputs");
            SpvcReflectedResource.Buffer outputs = SpvcReflectedResource.create(list.get(0), (int)count.get(0));
            for (SpvcReflectedResource output : outputs) {
                int location = Spvc.spvc_compiler_get_decoration(compiler, output.id(), Spv.SpvDecorationLocation);
                if (location < outputSlots.length && outputSlots[location] >= 0) {
                    Spvc.spvc_compiler_set_decoration(compiler, output.id(), Spv.SpvDecorationLocation, outputSlots[location]);
                }
            }
        }
        if (inputSlots.length > 0) {
            check(Spvc.spvc_resources_get_resource_list_for_type(resources, Spvc.SPVC_RESOURCE_TYPE_SUBPASS_INPUT, list, count), "list subpass inputs");
            SpvcReflectedResource.Buffer inputs = SpvcReflectedResource.create(list.get(0), (int)count.get(0));
            for (SpvcReflectedResource input : inputs) {
                int index = Spvc.spvc_compiler_get_decoration(compiler, input.id(), Spv.SpvDecorationInputAttachmentIndex);
                if (index >= inputSlots.length || inputSlots[index] < 0) {
                    throw new IllegalStateException("Input attachment " + index + " is not bound by the subpass");
                }
                Spvc.spvc_compiler_set_decoration(compiler, input.id(), Spv.SpvDecorationInputAttachmentIndex, inputSlots[index]);
                int bindingIndex = Spvc.spvc_compiler_get_decoration(compiler, input.id(), Spv.SpvDecorationBinding);
                if (bindingIndex >= 0 && bindingIndex < fetchSlots.length) {
                    fetchSlots[bindingIndex] = inputSlots[index];
                }
            }
        }
    }

    private static void check(final int result, final String what) {
        if (result != Spvc.SPVC_SUCCESS) {
            throw new IllegalStateException("SPIRV-Cross failed to " + what + " (" + result + ")");
        }
    }
}
