// Minecraft 26.4 terrain vertices, decoded the way vanilla's core/terrain.vsh does.
//
// A chunk section no longer has a vertex per corner. TerrainVertexBuffer (RGBA32_UINT texels) holds, per face, a
// record of MC_FACE_TEXELS texels: the face's offset in the section, its tint, vanilla's per-corner shade and light,
// and an index into the section's "baked quads", which hold each corner's position and UV (MC_BAKED_FACE_TEXELS per
// quad, MC_BAKED_CORNER_TEXELS per corner). Corner c of face f is vertex 4f + c. The per-section data (where the
// section is, its fade-in, where its faces and baked quads start) comes per instance in vertex buffer slot 0.
//
// Decoding yields the fields the 26.3 vertex layout had, so the shading in terrain.metal is unchanged.
// Prepended by MetalShaders.java: IDX_TERRAIN_VERTICES, MC_FACE_TEXELS, MC_BAKED_FACE_TEXELS, MC_BAKED_CORNER_TEXELS.

struct SectionIn {
    int3 ChunkPosition [[attribute(0)]];
    float ChunkVisibility [[attribute(1)]];
    int2 BufferStartOffsets [[attribute(2)]]; // first face texel, first baked quad texel
};

struct VertexIn {
    float3 Position;   // in the section
    float4 Color;      // biome tint times vanilla's corner shade (ambient occlusion and face direction)
    float2 UV0;
    float2 UV2;        // block, sky light (0..240)
    int3 ChunkPosition;
    float ChunkVisibility;
    // Where this corner's baked quad is, for opposite_corner (waving foliage reads the diagonally opposite corner).
    int BakedStart;
    uint BakedQuad;
    uint Corner;
    float FaceY;
};

typedef texture_buffer<uint, access::read> TerrainVertices;

static float3 face_offset(uint packed) {
    int p = int(packed);
    return float3((p & 0xFF) - 7, ((p >> 8) & 0xFF) - 7, ((p >> 16) & 0xFF) - 7) / 15.0;
}

// Position (in the face) and UV of one corner of a baked quad.
static float3 baked_corner(TerrainVertices v, int bakedStart, uint bakedQuad, uint corner, thread float2 &uv) {
    uint i = uint(bakedStart) + bakedQuad * MC_BAKED_FACE_TEXELS + corner * MC_BAKED_CORNER_TEXELS;
    float4 a = as_type<float4>(v.read(i));
    uv = float2(a.w, as_type<float>(v.read(i + 1).x));
    return a.xyz;
}

static VertexIn decode_vertex(SectionIn section, TerrainVertices v, uint vertexId) {
    uint face = vertexId >> 2;
    uint corner = vertexId & 3u;
    uint start = uint(section.BufferStartOffsets.x) + face * MC_FACE_TEXELS;
    uint4 d1 = v.read(start);
    uint4 d2 = v.read(start + 1);

    VertexIn out;
    float3 offset = face_offset(d1.x);
    float2 uv;
    out.Position = offset + baked_corner(v, section.BufferStartOffsets.y, d2.y, corner, uv);
    out.UV0 = uv;
    float shade = float((d1.z >> (8u * corner)) & 0xFFu) / 255.0;
    out.Color = float4(unpack_unorm4x8_to_float(d1.y).yzw * shade, 1.0);
    uint light = ((corner >> 1) == 1u ? d2.x : d1.w) >> (16u * (corner & 1u));
    out.UV2 = float2(float(light & 0xFFu), float((light >> 8) & 0xFFu));
    out.ChunkPosition = section.ChunkPosition;
    out.ChunkVisibility = section.ChunkVisibility;
    out.BakedStart = section.BufferStartOffsets.y;
    out.BakedQuad = d2.y;
    out.Corner = corner;
    out.FaceY = offset.y;
    return out;
}

// UV and section Y of the corner diagonally opposite this one on its face. Read only where foliage can wave, as the
// 26.3 code read the opposite vertex only there.
static float opposite_corner(TerrainVertices v, VertexIn in, thread float2 &uv) {
    return in.FaceY + baked_corner(v, in.BakedStart, in.BakedQuad, in.Corner ^ 2u, uv).y;
}
