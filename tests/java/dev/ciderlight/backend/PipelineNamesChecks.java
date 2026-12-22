package dev.ciderlight.backend;

/**
 * Pins the 26.4 pipeline names Ciderlight replaces or patches. A name that stops mapping is not an error at runtime:
 * that pipeline just quietly draws with vanilla's shader, so the mapping is checked here.
 */
public final class PipelineNamesChecks {
    public static void main(String[] args) {
        String p = "minecraft:pipeline/";
        expect(p + "terrain_solid_multi_draw", p + "solid_terrain_multidraw");
        expect(p + "terrain_cutout_multi_draw", p + "cutout_terrain_multidraw");
        expect(p + "terrain_translucent_multi_draw", p + "translucent_terrain_multidraw");
        // Improved Fog is on by default in 26.4; Ciderlight turns it off for rendering, but a pipeline built before
        // that (or by a mod) must still get the Ciderlight terrain shader.
        expect(p + "terrain_solid_improved_fog_multi_draw", p + "solid_terrain_multidraw");
        expect(p + "terrain_translucent_improved_fog_with_clouds_multi_draw", p + "translucent_terrain_multidraw");
        // Not replaced, as in 26.3: single-draw terrain, wireframe and the OIT stages.
        expect(p + "terrain_solid", p + "terrain_solid");
        expect(p + "terrain_solid_multi_draw_wireframe", p + "terrain_solid_multi_draw_wireframe");
        expect(p + "oit_accumulate_terrain_translucent_multi_draw", p + "oit_accumulate_terrain_translucent_multi_draw");

        expect(p + "entity_eyes", p + "eyes");
        expect(p + "entity_armor_cutout_no_cull", p + "armor_cutout_no_cull");
        expect(p + "entity_armor_cutout_no_cull_glint", p + "armor_cutout_no_cull_glint");
        expect(p + "block_solid", p + "solid_block");
        expect(p + "block_cutout", p + "cutout_block");
        expect(p + "block_translucent", p + "translucent_block");
        expect(p + "particles_opaque", p + "opaque_particle");
        expect(p + "particles_weather", p + "weather");
        expect(p + "clouds_flat", p + "flat_clouds");
        expect(p + "sky_disc", p + "sky");
        expect(p + "sky_occluder", p + "sky_occluder"); // skipped after Ciderlight's sky (MetalRenderPipeline.isSkyOccluder)
        expect(p + "additive_visual_effect__quads", p + "lightning");
        expect(p + "additive_visual_effect__triangles", p + "additive_visual_effect__triangles");
        // Unchanged names pass through.
        for (String same : new String[]{"clouds", "entity_shadow", "sunrise_sunset", "item_cutout", "item_translucent",
                "item_translucent_glint", "entity_cutout", "entity_solid", "entity_translucent", "entity_translucent_cull"}) {
            expect(p + same, p + same);
        }
        expect("modid:pipeline/terrain_solid_multi_draw", "modid:pipeline/terrain_solid_multi_draw");
        System.out.println("PipelineNames checks passed");
    }

    private static void expect(String location, String legacy) {
        String actual = PipelineNames.legacy(location);
        if (!actual.equals(legacy)) {
            throw new AssertionError(location + " -> " + actual + ", expected " + legacy);
        }
    }
}
