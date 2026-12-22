package dev.ciderlight.backend;

import java.util.Map;

/**
 * Minecraft 26.4 builds most pipelines from variants and names them after the variant ("terrain_solid_multi_draw",
 * "entity_eyes", "particles_opaque"). Ciderlight picks its replacement shaders and patches by pipeline name, in the
 * names 26.3 used; this maps the new names onto those, so every classification stays in one vocabulary.
 *
 * <p>A pipeline Ciderlight does not recognise is not an error: it is drawn with its vanilla shader. That is also what
 * a rename here would silently cause, which is why the mapping is checked by tests/java PipelineNamesChecks.
 */
public final class PipelineNames {
    private static final String PREFIX = "minecraft:pipeline/";

    private static final Map<String, String> RENAMED = Map.ofEntries(
        Map.entry("entity_eyes", "eyes"),
        Map.entry("entity_armor_cutout_no_cull", "armor_cutout_no_cull"),
        Map.entry("entity_armor_cutout_no_cull_glint", "armor_cutout_no_cull_glint"),
        Map.entry("block_solid", "solid_block"),
        Map.entry("block_cutout", "cutout_block"),
        Map.entry("block_translucent", "translucent_block"),
        Map.entry("particles_opaque", "opaque_particle"),
        Map.entry("particles_weather", "weather"),
        Map.entry("clouds_flat", "flat_clouds"),
        Map.entry("sky_disc", "sky"),
        // Lightning is the quads variant of the additive effect pipeline; the dragon's rays are the triangles one.
        Map.entry("additive_visual_effect__quads", "lightning")
    );

    private PipelineNames() {
    }

    /** The 26.3 name Ciderlight knows this pipeline by, or the name unchanged if it has none. */
    public static String legacy(final String location) {
        if (!location.startsWith(PREFIX)) {
            return location;
        }
        String name = location.substring(PREFIX.length());
        if (name.startsWith("oit_")) {
            return location; // OIT stages: Ciderlight renders translucency the classic way, these never replace anything
        }
        if (name.startsWith("terrain_")) {
            return terrain(location, name);
        }
        String renamed = RENAMED.get(name);
        return renamed != null ? PREFIX + renamed : location;
    }

    /**
     * terrain_{solid|cutout|translucent}[_improved_fog][_with_clouds][_multi_draw][_wireframe]. Only the multidraw,
     * filled variants have a Ciderlight shader, as in 26.3; the fog suffixes do not change what Ciderlight draws.
     */
    private static String terrain(final String location, final String name) {
        if (!name.endsWith("_multi_draw")) {
            return location;
        }
        String rest = name.substring("terrain_".length());
        for (String variant : new String[]{"solid", "cutout", "translucent"}) {
            if (rest.startsWith(variant + "_")) {
                return PREFIX + variant + "_terrain_multidraw";
            }
        }
        return location;
    }
}
