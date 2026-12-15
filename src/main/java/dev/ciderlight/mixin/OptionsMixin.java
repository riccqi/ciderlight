package dev.ciderlight.mixin;

import dev.ciderlight.backend.MetalShaders;
import dev.ciderlight.backend.RenderScaleSetting;
import dev.ciderlight.backend.ShaderSetting;
import dev.ciderlight.backend.ShaderToggle;
import net.minecraft.client.Options;
import net.minecraft.client.renderer.state.OptionsRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Options.class)
public class OptionsMixin {
    /**
     * With Ciderlight's shaders on, vanilla's Improved Fog and Improved Transparency are off for rendering. Both draw
     * extra passes (a separate sky target with a blit; OIT's five subpasses) for what Ciderlight's atmosphere, fog and
     * water already do, and their terrain pipelines are not the ones Ciderlight replaces. Doing it here also keeps the
     * pipeline precompiler, which reads the same state, from building their variants at load. The options themselves
     * are untouched, so they come back as set when the shaders are turned off.
     */
    @Inject(method = "extractRenderState", at = @At("RETURN"))
    private void ciderlight$classicFogAndTransparency(final OptionsRenderState state, final CallbackInfo ci) {
        if (MetalShaders.ENABLED) {
            state.improvedFog = false;
            state.improvedTransparency = false;
        }
    }

    /** Video Settings shows its "restart required" notice when a Ciderlight setting differs from what is running. */
    @Inject(method = "isRestartRequiredToApplyVideoSettings", at = @At("RETURN"), cancellable = true)
    private void ciderlight$shadersNeedRestart(final CallbackInfoReturnable<Boolean> cir) {
        if (ShaderSetting.restartRequired() || ShaderToggle.anyRestartRequired() || RenderScaleSetting.restartRequired()) {
            cir.setReturnValue(true);
        }
    }
}
