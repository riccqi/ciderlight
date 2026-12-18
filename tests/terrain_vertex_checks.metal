// Decodes the faces checkTerrainDecode (check_shaders.m) packs the way Minecraft 26.4's SectionBufferBuilder does.
// Per vertex: position (3), colour (4), UV0 (2), light (2), opposite corner's Y and UV (3), visibility, chunk Y.
kernel void terrain_vertex_checks(texture_buffer<uint, access::read> vertices [[texture(0)]],
                                  device float *out [[buffer(0)]],
                                  uint id [[thread_position_in_grid]]) {
    SectionIn section;
    section.ChunkPosition = int3(16, -32, 48);
    section.ChunkVisibility = 0.5;
    section.BufferStartOffsets = int2(0, 4);
    VertexIn in = decode_vertex(section, vertices, id);
    float2 oppositeUV;
    float oppositeY = opposite_corner(vertices, in, oppositeUV);
    device float *o = out + id * 16;
    o[0] = in.Position.x; o[1] = in.Position.y; o[2] = in.Position.z;
    o[3] = in.Color.r; o[4] = in.Color.g; o[5] = in.Color.b; o[6] = in.Color.a;
    o[7] = in.UV0.x; o[8] = in.UV0.y;
    o[9] = in.UV2.x; o[10] = in.UV2.y;
    o[11] = oppositeY; o[12] = oppositeUV.x; o[13] = oppositeUV.y;
    o[14] = in.ChunkVisibility; o[15] = float(in.ChunkPosition.y);
}
