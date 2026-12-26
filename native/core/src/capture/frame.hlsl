cbuffer Params : register(b0) {
    float2 sourceSize;
    float2 origin;
    float2 shapeSize;
    float shapeType;
    float frame;
};
Texture2D screen : register(t0);
Texture2D cursor : register(t1);
SamplerState linearClamp : register(s0);

float4 vertex(uint id : SV_VertexID, out float2 uv : TEXCOORD) : SV_Position {
    uv = float2((id << 1) & 2, id & 2);
    return float4(uv * float2(2,-2) + float2(-1,1), 0, 1);
}

float4 desktop(float4 pos : SV_Position, float2 uv : TEXCOORD) : SV_Target {
    float3 rgb = screen.Sample(linearClamp, uv).rgb;
    float2 xy = floor(uv * sourceSize) - origin;
    if (shapeType && all(xy >= 0) && all(xy < shapeSize)) {
        float4 p = cursor.Load(int3(xy,0));
        if (shapeType == 2) rgb = lerp(rgb,p.rgb,p.a);
        else if (shapeType == 1) rgb = abs(rgb * p.r - p.g);
        else if (p.a == 0) rgb = p.rgb;
        else rgb = (uint3(round(rgb * 255)) ^ uint3(round(p.rgb * 255))) / 255.0;
    }
    return float4(rgb,1);
}

// GPU-only moving test pattern. Exercise changing detail at several scales.
float4 synthetic(float4 pos : SV_Position, float2 uv : TEXCOORD) : SV_Target {
    float2 xy = pos.xy + frame * float2(3,2);
    float3 tiles = frac(floor(xy.x / 36) * float3(.29,.53,.13)
                      + floor(xy.y / 28) * float3(.13,.17,.7));
    float waves = sin(length(uv - .5) * 240 + frame * .15);
    return float4(saturate(tiles * .85 + waves * .15),1);
}
