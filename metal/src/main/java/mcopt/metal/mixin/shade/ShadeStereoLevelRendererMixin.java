/*
 * Copyright 2026 mcopt-shade contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package mcopt.metal.mixin.shade;

import java.util.List;
import mcopt.metal.shade.ShadeStereo;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.ChunkLoadingRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Preserves per-frame extracted render state across both stereo eye passes of {@link LevelRenderer}:
 * <ul>
 * <li>Keeps {@code entityRenderStates}, {@code blockEntityRenderStates}, and {@code blockBreakingRenderStates} intact on eye
 * 0 and clears them on eye 1, so mobs, entities, chests/signs, and block-breaking cracks render in both eyes.</li>
 * <li>Drains {@code renderThreadGizmos} into {@code finalizedGizmos} on eye 0 and reuses {@code finalizedGizmos} on eye 1 so
 * debug hitboxes and overlays appear in both eyes.</li>
 * <li>Defers post-render section compilation, buffer upload, and occlusion-graph update until eye 1 so both eyes draw the
 * exact same set of terrain sections without doing that work twice per frame.</li>
 * </ul>
 */
@Mixin(LevelRenderer.class)
abstract class ShadeStereoLevelRendererMixin {
	@Shadow
	private void finalizeGizmoCollection() {
	}

	@Shadow
	private void compileSections(CameraRenderState camera) {
	}

	@Redirect(method = "submitFeatures", at = @At(value = "INVOKE", target = "Ljava/util/List;clear()V"))
	private void mcopt$stereoPreserveFeatureLists(List<?> list) {
		if (!ShadeStereo.isFirstEye()) {
			list.clear();
		}
	}

	@Redirect(method = "submitFeatures", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/LevelRenderer;finalizeGizmoCollection()V"))
	private void mcopt$stereoReuseGizmos(LevelRenderer instance) {
		if (!ShadeStereo.isSecondEye()) {
			this.finalizeGizmoCollection();
		}
	}

	@Redirect(method = "render", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/LevelRenderer;compileSections(Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
	private void mcopt$stereoCompileSectionsOnce(LevelRenderer instance, CameraRenderState camera) {
		if (!ShadeStereo.isFirstEye()) {
			this.compileSections(camera);
		}
	}

	@Redirect(method = "render", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher;uploadTerrainBuffersToGpu()V"))
	private void mcopt$stereoUploadTerrainOnce(SectionRenderDispatcher dispatcher) {
		if (!ShadeStereo.isFirstEye()) {
			dispatcher.uploadTerrainBuffersToGpu();
		}
	}

	@Redirect(method = "render", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/SectionOcclusionGraph;update(Lnet/minecraft/client/renderer/state/level/CameraRenderState;ILnet/minecraft/client/renderer/state/level/ChunkLoadingRenderState;)V"))
	private void mcopt$stereoUpdateOcclusionOnce(SectionOcclusionGraph graph, CameraRenderState camera, int fov, ChunkLoadingRenderState loading) {
		if (!ShadeStereo.isFirstEye()) {
			graph.update(camera, fov, loading);
		}
	}
}
