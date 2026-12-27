package dev.comfyfluffy.caustica.build

import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

import javax.inject.Inject

/** Generates the Java view of Vulkan descriptor locations from Slang reflection. */
abstract class GenerateRtBindings extends DefaultTask {
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    abstract DirectoryProperty getShaderRoot()

    @Input abstract Property<String> getSlangc()
    @OutputDirectory abstract DirectoryProperty getOutDir()

    @Inject abstract ExecOperations getExecOps()

    private static final List<Map> PIPELINES = [
            [prefix: "WORLD", source: "pipelines/world/indirect.rgen.slang", resources: [
                    TLAS: "topLevelAS", OUTPUT: "outImage", BLOCK_ALBEDO: "blockAlbedoAtlas",
                    G_NORMAL: "gNormal", G_ALBEDO: "gAlbedo", G_DEPTH: "gDepth", G_MOTION: "gMotion",
                    G_SPEC_ALBEDO: "gSpecAlbedo", G_SPEC_MOTION: "gSpecMotion",
                    G_SPEC_HIT_DIST: "gSpecHitDist",
                    CELESTIALS: "celestialsAtlas", SKY_VIEW: "skyViewLut", TRANSMITTANCE: "transmittanceLut",
                    SKY_IRRADIANCE_LUT: "skyIrradianceLut", END_SKY_TEX: "endSkyTex",
                    RESERVOIR_PREV: "reservoirPrev", RESERVOIR_CUR: "reservoirCur",
                    RESERVOIR_SAMPLE_PREV: "reservoirSamplePrev",
                    RESERVOIR_SAMPLE_CUR: "reservoirSampleCur",
                    RESERVOIR_BACKUP_PREV: "reservoirBackupPrev",
                    RESERVOIR_BACKUP_CUR: "reservoirBackupCur",
                    RESERVOIR_BACKUP_SAMPLE_PREV: "reservoirBackupSamplePrev",
                    RESERVOIR_BACKUP_SAMPLE_CUR: "reservoirBackupSampleCur", VOLUME_DEBUG: "volumeDebug",
                    ITRP_VOLUME_SHAPE_NOISE: "itrpVolumeShapeNoise",
                    ITRP_VOLUME_DETAIL_NOISE: "itrpVolumeDetailNoise",
                    FOCUS_DEPTH_PREV: "focusDepthPrev", FOCUS_DEPTH_CUR: "focusDepthCur",
                    INDIRECT_HALF: "indirectHalf", INDIRECT_HALF_DEPTH: "indirectHalfDepth",
                    CLOUD_HALF: "cloudHalf",
                    ENTITY_ALBEDO: "entityAlbedoTex", MATERIAL_SURFACE0: "materialSurface0Tex",
                    MATERIAL_NORMAL_AO: "materialNormalAoTex", MATERIAL_SURFACE1: "materialSurface1Tex"]],
            [prefix: "DISPLAY", source: "pipelines/display/main.comp.slang", resources: [
                    OUTPUT: "outputImage", RT_IMAGE: "rtImage", EXPOSURE: "exposureImage", HDR_OUTPUT: "hdrImage",
                    SDR_TONE_LUT: "toneLut", HDR_TONE_LUT: "hdrToneLut", LOOK_LUT: "lookLut", BLOOM: "bloomImage",
                    EXPOSURE_STATE: "exposureState", FLARE: "flareImage", GOD_RAYS: "godRayImage"]],
            [prefix: "SHARPEN", source: "pipelines/sharpen/main.comp.slang", resources: [
                    OUTPUT: "outputImage", HDR_OUTPUT: "hdrOutputImage",
                    SOURCE: "sourceImage", HDR_SOURCE: "hdrSourceImage"]],
            [prefix: "STILL", source: "pipelines/still/main.comp.slang", resources: [
                    ACCUMULATOR: "accumulatorImage", SOURCE: "sourceImage", OUTPUT: "outputImage"]],
            [prefix: "STILL_DENOISE", source: "pipelines/still_denoise/main.comp.slang", resources: [
                    SOURCE: "sourceImage", GUIDE_NORMAL: "guideNormal", GUIDE_ALBEDO: "guideAlbedo",
                    GUIDE_DEPTH: "guideDepth", OUTPUT: "outputImage"]],
            [prefix: "DEBUG_PRESENT", source: "pipelines/debug_present/main.comp.slang", resources: [
                    OUTPUT: "outputImage", G_NORMAL: "gNormal", G_ALBEDO: "gAlbedo", G_DEPTH: "gDepth",
                    G_MOTION: "gMotion", G_SPEC_ALBEDO: "gSpecAlbedo", G_SPEC_MOTION: "gSpecMotion",
                    SCENE: "sceneImage", EXPOSURE: "exposureImage", EXPOSURE_STATE: "exposureState",
                    VOLUME_DEBUG: "volumeDebug"]],
            [prefix: "EXPOSURE_HIST", source: "pipelines/exposure_hist/main.comp.slang", resources: [
                    COLOR: "colorImage", BINS: "histBins", DEPTH: "depthImage", ALBEDO: "albedoImage"]],
            [prefix: "EXPOSURE_RESOLVE", source: "pipelines/exposure_resolve/main.comp.slang", resources: [
                    HIST_BINS: "histBins", IMAGE: "exposureImage", STATE: "stateBuf"]],
            [prefix: "DOF_FOCUS", source: "pipelines/dof_focus/main.comp.slang", resources: [
                    DEPTH: "focusDepth", METER: "focusMeter"]],
            [prefix: "DOF_POST_GATHER", source: "pipelines/dof_post_gather/gather.comp.slang", resources: [
                    FAR: "farImage", NEAR: "nearImage", HDR_FAR: "hdrFarImage", HDR_NEAR: "hdrNearImage",
                    SOURCE: "sourceImage", HDR_SOURCE: "hdrSourceImage", FOCUS_DEPTH: "focusDepth"]],
            [prefix: "DOF_POST_RECOMBINE", source: "pipelines/dof_post_recombine/recombine.comp.slang", resources: [
                    OUTPUT: "outputImage", HDR_OUTPUT: "hdrOutputImage",
                    FAR: "farImage", NEAR: "nearImage", HDR_FAR: "hdrFarImage", HDR_NEAR: "hdrNearImage"]],
            [prefix: "BLOOM", source: "pipelines/bloom/main.comp.slang", resources: [
                    OUTPUT: "dstImage", SOURCE: "srcImage", EXPOSURE: "exposureImage"]],
            [prefix: "LENS_SOURCE", source: "pipelines/lens/source.comp.slang", resources: [
                    OUTPUT: "hotImage", SOURCE: "rtImage", EXPOSURE: "exposureImage"]],
            [prefix: "LENS_FLARE", source: "pipelines/lens/main.comp.slang", resources: [
                    OUTPUT: "flareImage", HOT: "hotImage", GLOW: "glowImage"]],
            [prefix: "GOD_RAYS", source: "pipelines/god_rays/main.comp.slang", resources: [
                    OUTPUT: "godRayImage", SOURCE: "sceneImage", DEPTH: "depthImage", EXPOSURE: "exposureImage"]],
            [prefix: "MOTION_BLUR_VELOCITY", source: "pipelines/motion_blur/velocity.comp.slang", resources: [
                    OUTPUT: "velocityOut", MOTION: "motionGuide", DEPTH: "depthGuide"]],
            [prefix: "MOTION_BLUR_TILE", source: "pipelines/motion_blur/tile_max.comp.slang", resources: [
                    OUTPUT: "tileVelocityOut", VELOCITY: "velocityIn"]],
            [prefix: "MOTION_BLUR_GATHER", source: "pipelines/motion_blur/gather.comp.slang", resources: [
                    OUTPUT: "outputImage", SOURCE: "sourceImage", VELOCITY: "velocityImage",
                    TILE_VELOCITY: "tileVelocity", DEPTH: "depthGuide"]],
            [prefix: "GLARE_DOWNSAMPLE", source: "pipelines/glare/downsample.comp.slang", resources: [
                    OUTPUT: "dstImage", SOURCE: "srcImage", EXPOSURE: "exposureImage"]],
            [prefix: "GLARE_SCREEN", source: "pipelines/glare/screen_flare.comp.slang", resources: [
                    OUTPUT: "outImage", BAND0: "band0Image", BAND1: "band1Image", BAND2: "band2Image",
                    BAND3: "band3Image", BAND4: "band4Image", BAND5: "band5Image"]],
            [prefix: "GLARE_COMPOSITE", source: "pipelines/glare/composite.comp.slang", resources: [
                    SCENE: "sceneImage", OUTPUT: "outImage", EXPOSURE: "exposureImage", DEPTH: "depthImage",
                    BAND0: "band0Image", BAND1: "band1Image", BAND2: "band2Image", BAND3: "band3Image",
                    BAND4: "band4Image", BAND5: "band5Image", BAND6: "band6Image", SCREEN: "screenImage"]],
            [prefix: "SKY_LUT", source: "pipelines/sky_lut/view.comp.slang", resources: [
                    TRANSMITTANCE_IMAGE: "transmittanceImage", MULTISCATTER_IMAGE: "multiScatterImage",
                    SKY_VIEW_IMAGE: "skyViewImage", SKY_IRRADIANCE_IMAGE: "skyIrradianceImage",
                    TRANSMITTANCE_SAMPLER: "transmittanceLut",
                    MULTISCATTER_SAMPLER: "multiScatterLut", SKY_VIEW_SAMPLER: "skyViewLut"]],
            [prefix: "PRESENT", source: "pipelines/hdr_composite/main.comp.slang", resources: [
                    OUTPUT: "outputImage", SOURCE: "sourceImage"]],
            // The rain-streak overlay samples the trace's depth guide and the sky-view LUT; both are
            // combined image samplers in one set, since the pass owns no resources of its own.
            [prefix: "RAIN", source: "pipelines/rain/rain.frag.slang", resources: [
                    DEPTH: "depthImage", SKY_VIEW: "skyViewLut"]],
            // The NEE-AT bake reprojects the previous frame's feedback through the two screen guides; every
            // other buffer it touches reaches it as a device address in its push block.
            [prefix: "NEE_AT", source: "pipelines/nee_at/bake.comp.slang", resources: [
                    DEPTH: "depthImage", MOTION: "motionImage"]],
            [prefix: "OVERLAY_IMAGE", source: "pipelines/overlay_composite/glow.frag.slang", resources: [VALUE: "sourceImage"]],
            [prefix: "OVERLAY_SAMPLER", source: "pipelines/name_tag/fragment.frag.slang", resources: [VALUE: "fontAtlas"]],
            [prefix: "OVERLAY_TLAS", source: "pipelines/block_outline/fragment.frag.slang", resources: [VALUE: "tlas"]]
    ]

    // Gradle decorates task classes; this must remain non-private for Groovy dispatch inside PIPELINES.each.
    Map reflect(File source, File scratchDir) {
        def stem = source.name.replaceAll(/\W+/, "-")
        def reflectionFile = new File(scratchDir, "${stem}.json")
        def spvFile = new File(scratchDir, "${stem}.spv")
        def includeDirs = shaderRoot.get().asFileTree.matching { include "**/*.slang" }.files
                .collect { it.parentFile }.unique().sort { it.absolutePath }
        def includes = [source.parentFile] + includeDirs.findAll { it != source.parentFile }
        execOps.exec {
            commandLine([slangc.get(), source.absolutePath] + includes.collectMany { ["-I", it.absolutePath] } + [
                    "-target", "spirv", "-profile", "spirv_1_5", "-matrix-layout-column-major",
                    "-warnings-as-errors", "all", "-warnings-disable", "41012",
                    "-reflection-json", reflectionFile.absolutePath, "-o", spvFile.absolutePath])
        }
        new JsonSlurper().parse(reflectionFile) as Map
    }

    @TaskAction
    void generate() {
        def constants = new LinkedHashMap<String, Integer>()
        def scratchDir = new File(temporaryDir, "reflection")
        scratchDir.mkdirs()

        PIPELINES.each { spec ->
            def reflection = reflect(new File(shaderRoot.get().asFile, spec.source as String), scratchDir)
            def reflected = reflection.parameters.findAll { it.binding?.kind == "descriptorTableSlot" }
                    .collectEntries { [(it.name): it.binding] }
            def missing = spec.resources.values().findAll { !reflected.containsKey(it) }
            def unexpected = reflected.keySet().findAll { !spec.resources.containsValue(it) }
            if (!missing.isEmpty() || !unexpected.isEmpty()) {
                throw new GradleException("${spec.source} descriptor mismatch; missing=${missing}, unexpected=${unexpected}")
            }

            def locations = spec.resources.collectEntries { suffix, resource ->
                [(suffix): [index: reflected[resource].index as int, set: (reflected[resource].space ?: 0) as int]]
            }
            if (spec.prefix != "WORLD" && (locations.values()*.set as Set).size() != 1) {
                throw new GradleException("${spec.source} resources span unexpected descriptor sets: ${locations}")
            }
            locations.values().groupBy { it.set }.each { set, bindings ->
                def indices = bindings*.index.sort()
                if (indices != (0..<indices.size()).toList()) {
                    throw new GradleException("${spec.source} descriptor set ${set} is not contiguous: ${indices}")
                }
            }

            if (spec.prefix.toString().startsWith("OVERLAY_")) {
                constants[spec.prefix as String] = locations.VALUE.index
                def overlaySet = constants.putIfAbsent("OVERLAY_SET", locations.VALUE.set)
                if (overlaySet != null && overlaySet != locations.VALUE.set) {
                    throw new GradleException("overlay shaders disagree on descriptor set: ${overlaySet} and ${locations.VALUE.set}")
                }
            } else if (spec.prefix == "WORLD") {
                def ordinary = locations.findAll { suffix, ignored -> !(suffix as String).startsWith("ENTITY_") && !(suffix as String).startsWith("MATERIAL_") }
                def bindless = locations.findAll { suffix, ignored -> (suffix as String).startsWith("ENTITY_") || (suffix as String).startsWith("MATERIAL_") }
                if ((ordinary.values()*.set as Set).size() != 1 || (bindless.values()*.set as Set).size() != 1
                        || ordinary.values().first().set == bindless.values().first().set) {
                    throw new GradleException("world resources do not have distinct ordinary and bindless sets: ${locations}")
                }
                constants.WORLD_SET = ordinary.values().first().set
                ordinary.each { suffix, location -> constants["WORLD_${suffix}"] = location.index }
                def guides = ordinary.findAll { suffix, ignored -> (suffix as String).startsWith("G_") }
                // The sky irradiance basis and the temporal reservoirs are storage images that the name
                // convention cannot classify — they are not DLSS-RR guides, and the irradiance basis is
                // only ever loaded — so the descriptor pool has to count them with the other images.
                def storageImages = guides + ordinary.findAll { suffix, ignored ->
                    suffix in ["OUTPUT", "SKY_IRRADIANCE_LUT", "RESERVOIR_PREV", "RESERVOIR_CUR",
                               "RESERVOIR_SAMPLE_PREV", "RESERVOIR_SAMPLE_CUR",
                               "RESERVOIR_BACKUP_PREV", "RESERVOIR_BACKUP_CUR",
                               "RESERVOIR_BACKUP_SAMPLE_PREV", "RESERVOIR_BACKUP_SAMPLE_CUR",
                               "VOLUME_DEBUG", "INDIRECT_HALF", "INDIRECT_HALF_DEPTH", "CLOUD_HALF"]
                }
                def samplers = ordinary.findAll { suffix, ignored -> suffix != "TLAS" && !storageImages.containsKey(suffix) }
                constants.WORLD_GUIDE_COUNT = guides.size()
                constants.WORLD_SET_BINDING_COUNT = ordinary.values()*.index.max() + 1
                constants.WORLD_SET_STORAGE_IMAGE_COUNT = storageImages.size()
                constants.WORLD_SET_SAMPLER_COUNT = samplers.size()
                constants.WORLD_BINDLESS_SET = bindless.values().first().set
                bindless.each { suffix, location -> constants["WORLD_${suffix}"] = location.index }
                constants.WORLD_BINDLESS_COUNT = bindless.size()
            } else {
                constants["${spec.prefix}_SET"] = locations.values().first().set
                locations.each { suffix, location -> constants["${spec.prefix}_${suffix}"] = location.index }
                constants["${spec.prefix}_BINDING_COUNT"] = locations.values()*.index.max() + 1
            }
        }

        def output = outDir.get().file("dev/comfyfluffy/caustica/rt/pipeline/RtBindings.java").asFile
        output.parentFile.mkdirs()
        output.setText("""// Generated from Slang descriptor reflection. Do not edit.
package dev.comfyfluffy.caustica.rt.pipeline;

public final class RtBindings {
${constants.collect { name, value -> "    public static final int ${name} = ${value};" }.join('\n')}

    private RtBindings() {
    }
}
""", "UTF-8")
    }
}
