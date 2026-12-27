// Build-time reflection probe only. This file is not packaged as a runtime shader.
// Exposing WorldPush as a structured-buffer element makes Slang's JSON reflection include the
// complete Std430DataLayout: field types, byte offsets, total size, matrix mode, and array counts.
import world_common;
import display_common;
import rain;
import nee_at;

struct WorldPushLayoutProbe {
    WorldPush values[2]; // array stride is the complete, tail-padded WorldPush byte size
};

struct MaterialHeaderLayoutProbe {
    MaterialHeader values[2]; // array stride is the complete, tail-padded MaterialHeader byte size
};

struct ExposureStateLayoutProbe {
    ExposureState values[2]; // array stride is the complete, tail-padded ExposureState byte size
};

struct NeeAtStateLayoutProbe {
    NeeAtState values[2]; // array stride is the complete, tail-padded NeeAtState byte size
};

[[vk::binding(0, 0)]] StructuredBuffer<WorldPushLayoutProbe, Std430DataLayout> worldPushLayoutProbe;
[[vk::binding(1, 0)]] StructuredBuffer<MaterialHeaderLayoutProbe, Std430DataLayout> materialHeaderLayoutProbe;
[[vk::binding(2, 0)]] StructuredBuffer<ExposureStateLayoutProbe, Std430DataLayout> exposureStateLayoutProbe;
[[vk::binding(3, 0)]] StructuredBuffer<NeeAtStateLayoutProbe, Std430DataLayout> neeAtStateLayoutProbe;
[[vk::push_constant]] WorldPushConstants pushConstantsLayoutProbe;

[shader("compute")]
[numthreads(1, 1, 1)]
void main(uint3 id : SV_DispatchThreadID) {
    // Keep the parameter reachable without requiring a writable output resource.
    if (id.x == 0xFFFFFFFFu) {
        float sink = worldPushLayoutProbe[0].values[0].invViewProj[0][0]
                + materialHeaderLayoutProbe[0].values[0].params.x
                + exposureStateLayoutProbe[0].values[0].previous
                + float(neeAtStateLayoutProbe[0].values[0].lightCount)
                + float(pushConstantsLayoutProbe.frameIndex);
    }
}

// Each display-chain push-constant struct (shaders/common/display_common.slang) gets its own tiny
// entry point below: SPIR-V permits only one push-constant block reachable per entry point, so probing
// several distinct push-constant structs in one module needs one entry point per struct, each touching
// exactly one. All of them are still reported in the same reflection-json pass because reflection
// parameters are enumerated module-wide, not per-entry-point -- see the main() probe above for the
// equivalent structured-buffer case.

[[vk::push_constant]] ExposureHistPush exposureHistPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeExposureHistPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(exposureHistPushProbe.stride);
    }
}

[[vk::push_constant]] ExposureResolvePush exposureResolvePushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeExposureResolvePush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = exposureResolvePushProbe.key + exposureResolvePushProbe.preExposure;
    }
}

[[vk::push_constant]] DisplayPush displayPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeDisplayPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(displayPushProbe.hdrEnabled) + displayPushProbe.hdrPeakNits;
    }
}

[[vk::push_constant]] DebugPresentPush debugPresentPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeDebugPresentPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(debugPresentPushProbe.debugView) + debugPresentPushProbe.centerWeightFloor;
    }
}

// The sky LUT compute passes push only the frame's WorldPush device address (see world_common.PushAddr).
[[vk::push_constant]] PushAddr pushAddrLayoutProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probePushAddr(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(pushAddrLayoutProbe.worldPushAddr);
    }
}

[[vk::push_constant]] BloomPush bloomPushProbe;[shader("compute")]
[numthreads(1, 1, 1)]
void probeBloomPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(bloomPushProbe.mode) + bloomPushProbe.radius;
    }
}

[[vk::push_constant]] SharpenPush sharpenPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeSharpenPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(sharpenPushProbe.hdrEnabled) + sharpenPushProbe.amount;
    }
}

[[vk::push_constant]] StillPush stillPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeStillPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(stillPushProbe.mode) + stillPushProbe.weight;
    }
}

[[vk::push_constant]] DofFocusPush dofFocusPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeDofFocusPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(dofFocusPushProbe.originX + dofFocusPushProbe.extentY)
                + dofFocusPushProbe.nearBlock + dofFocusPushProbe.farBlock;
    }
}

[[vk::push_constant]] LensSourcePush lensSourcePushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeLensSourcePush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = lensSourcePushProbe.displayTexel.x;
    }
}

[[vk::push_constant]] LensFlarePush lensFlarePushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeLensFlarePush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = lensFlarePushProbe.starburst + float(lensFlarePushProbe.spikes);
    }
}

[[vk::push_constant]] GodRaysPush godRaysPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeGodRaysPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = godRaysPushProbe.sunUv.x + godRaysPushProbe.sunStrength
                + godRaysPushProbe.density + float(godRaysPushProbe.samples);
    }
}

[[vk::push_constant]] DofPostGatherPush dofPostGatherPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeDofPostGatherPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = dofPostGatherPushProbe.aperture + dofPostGatherPushProbe.maxCoc
                + float(dofPostGatherPushProbe.blades) + dofPostGatherPushProbe.renderTexels.x;
    }
}

[[vk::push_constant]] DofPostRecombinePush dofPostRecombinePushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeDofPostRecombinePush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(dofPostRecombinePushProbe.hdrEnabled) + dofPostRecombinePushProbe.halfTexels.y;
    }
}

[[vk::push_constant]] RainPush rainPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeRainPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = rainPushProbe.intensity + rainPushProbe.length + rainPushProbe.brightness
                + float(rainPushProbe.dropCount) + float(rainPushProbe.snow);
    }
}

[[vk::push_constant]] StillDenoisePush stillDenoisePushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeStillDenoisePush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(stillDenoisePushProbe.mode) + float(stillDenoisePushProbe.step)
                + stillDenoisePushProbe.sigma + stillDenoisePushProbe.amount;
    }
}

// The NEE-AT bake's push block (shaders/pipelines/world/nee_at.slang). It is declared there rather than in
// the bake's own bindings.slang so this probe can reach it: every pipeline has a module named `bindings`,
// so only its own stage resolves that name.
[[vk::push_constant]] NeeAtBakePush neeAtBakePushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeNeeAtBakePush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(neeAtBakePushProbe.phase) + neeAtBakePushProbe.invGlobalPowerSum
                + float(neeAtBakePushProbe.translationCount);
    }
}

[[vk::push_constant]] MotionBlurPush motionBlurPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeMotionBlurPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = motionBlurPushProbe.invCurViewProj[0][0] + motionBlurPushProbe.prevViewProj[3][3]
                + motionBlurPushProbe.camDelta.x + motionBlurPushProbe.displayTexels.x
                + motionBlurPushProbe.renderTexels.y + motionBlurPushProbe.cameraStrength
                + motionBlurPushProbe.objectStrength + motionBlurPushProbe.maxBlurPixels
                + float(motionBlurPushProbe.samples);
    }
}

[[vk::push_constant]] GlareDownsamplePush glareDownsamplePushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeGlareDownsamplePush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = float(glareDownsamplePushProbe.prefilter) + glareDownsamplePushProbe.maxValue;
    }
}

[[vk::push_constant]] GlareScreenPush glareScreenPushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeGlareScreenPush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = glareScreenPushProbe.sunUv.x + glareScreenPushProbe.starGain
                + float(glareScreenPushProbe.blades) + glareScreenPushProbe.tanHalfFovY;
    }
}

[[vk::push_constant]] GlareCompositePush glareCompositePushProbe;
[shader("compute")]
[numthreads(1, 1, 1)]
void probeGlareCompositePush(uint3 id : SV_DispatchThreadID) {
    if (id.x == 0xFFFFFFFFu) {
        float sink = glareCompositePushProbe.sunUv.x + glareCompositePushProbe.strength
                + float(glareCompositePushProbe.coating) + glareCompositePushProbe.fNumber;
    }
}
