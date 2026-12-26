package com.sara.assistant.ui.avatar

import android.content.Context
import android.opengl.Matrix
import android.view.Choreographer
import android.view.SurfaceView
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.LightManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SwapChain
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.MaterialProvider
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import com.google.android.filament.utils.Utils
import com.sara.assistant.data.EmotionTag
import com.sara.assistant.live.AssistantState
import java.nio.ByteBuffer

class AvatarRenderer(
    private val context: Context,
    private val surfaceView: SurfaceView,
    private val blendShapeController: BlendShapeController
) : Choreographer.FrameCallback {

    companion object {
        init {
            Utils.init()
        }
    }

    private val engine: Engine = Engine.create()
    private val renderer: Renderer = engine.createRenderer()
    private val scene: Scene = engine.createScene()
    private val view: View = engine.createView()
    private val camera: Camera = engine.createCamera(EntityManager.get().create())
    private val uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
    private var swapChain: SwapChain? = null

    private val materialProvider: MaterialProvider = UbershaderProvider(engine)
    private val assetLoader = AssetLoader(engine, materialProvider, EntityManager.get())
    private val resourceLoader = ResourceLoader(engine)
    private var currentAsset: FilamentAsset? = null
    private var headEntity: Int = 0
    private var currentGlbPath: String = ""

    private val keyLight = EntityManager.get().create()
    private val fillLight = EntityManager.get().create()
    private val rimLight = EntityManager.get().create()

    @Volatile
    var assistantState: AssistantState = AssistantState.STANDBY

    @Volatile
    var emotionTag: EmotionTag = EmotionTag.NEUTRAL

    private var isResumed = false
    private val transformMatrix = FloatArray(16)

    init {
        view.scene = scene
        view.camera = camera
        // Neutral monochrome dark backdrop
        renderer.clearOptions = renderer.clearOptions.apply {
            clear = true
            clearColor = floatArrayOf(0.04f, 0.04f, 0.04f, 1.0f)
        }

        setupStudioLighting()
        setupCamera()

        uiHelper.renderCallback = object : UiHelper.RendererCallback {
            override fun onNativeWindowChanged(surface: android.view.Surface) {
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = engine.createSwapChain(surface)
            }

            override fun onDetachedFromSurface() {
                swapChain?.let {
                    engine.destroySwapChain(it)
                    swapChain = null
                }
            }

            override fun onResized(width: Int, height: Int) {
                view.viewport = Viewport(0, 0, width, height)
                val aspect = width.toDouble() / maxOf(height, 1).toDouble()
                camera.setProjection(38.0, aspect, 0.05, 10.0, Camera.Fov.VERTICAL)
            }
        }
        uiHelper.attachTo(surfaceView)
    }

    private fun setupStudioLighting() {
        // Soft ambient studio light so shadowed side of face is never pitch-black
        val indirectLight = com.google.android.filament.IndirectLight.Builder()
            .irradiance(
                1,
                floatArrayOf(0.55f, 0.50f, 0.48f)
            )
            .intensity(40_000f)
            .build(engine)
        scene.indirectLight = indirectLight

        // Front-left key light
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(1.0f, 0.96f, 0.92f)
            .intensity(90_000f)
            .direction(0.25f, -0.30f, -0.92f)
            .castShadows(false)
            .build(engine, keyLight)
        scene.addEntity(keyLight)

        // Front-right soft fill light
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(0.92f, 0.94f, 1.0f)
            .intensity(65_000f)
            .direction(-0.45f, -0.15f, -0.88f)
            .castShadows(false)
            .build(engine, fillLight)
        scene.addEntity(fillLight)

        // Subtle rim light
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(1.0f, 1.0f, 1.0f)
            .intensity(45_000f)
            .direction(0.0f, 0.4f, 0.9f)
            .castShadows(false)
            .build(engine, rimLight)
        scene.addEntity(rimLight)
    }

    private fun setupCamera() {
        camera.lookAt(
            0.0, 0.05, 0.52,
            0.0, 0.05, 0.0,
            0.0, 1.0, 0.0
        )
    }

    fun loadAvatar(assetPath: String) {
        if (assetPath == currentGlbPath && currentAsset != null) return
        currentGlbPath = assetPath

        currentAsset?.let { old ->
            scene.removeEntities(old.entities)
            assetLoader.destroyAsset(old)
        }
        currentAsset = null
        headEntity = 0

        try {
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            val buffer = ByteBuffer.allocateDirect(bytes.size).put(bytes).apply { flip() }
            val asset = assetLoader.createAsset(buffer) ?: return
            resourceLoader.loadResources(asset)
            asset.releaseSourceData()
            scene.addEntities(asset.entities)
            currentAsset = asset

            val box = asset.boundingBox
            val cx = box.center[0].toDouble()
            val cy = box.center[1].toDouble()
            val cz = box.center[2].toDouble()
            val height = (box.halfExtent[1] * 2f).toDouble().coerceAtLeast(0.2)
            // Frame the head + upper shoulders cleanly
            val headY = cy + box.halfExtent[1].toDouble() - height * 0.115
            val dist = height * 0.28
            camera.lookAt(
                cx, headY, cz + dist,
                cx, headY - height * 0.015, cz,
                0.0, 1.0, 0.0
            )

            val rm = engine.renderableManager
            for (entity in asset.entities) {
                val inst = rm.getInstance(entity)
                if (inst != 0 && rm.getMorphTargetCount(inst) > 0) {
                    headEntity = entity
                    break
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun onResume() {
        if (!isResumed) {
            isResumed = true
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun onPause() {
        isResumed = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isResumed) return
        Choreographer.getInstance().postFrameCallback(this)

        val asset = currentAsset
        if (asset != null) {
            try {
                // Apply morph target weights (3rd arg is offset = 0, NOT count!)
                if (headEntity != 0) {
                    val rm = engine.renderableManager
                    val inst = rm.getInstance(headEntity)
                    if (inst != 0) {
                        val morphCount = rm.getMorphTargetCount(inst)
                        if (morphCount > 0) {
                            val rawWeights = blendShapeController.computeWeights(frameTimeNanos, assistantState, emotionTag)
                            val weights = if (rawWeights.size == morphCount) rawWeights else rawWeights.copyOf(morphCount)
                            rm.setMorphWeights(inst, weights, 0)
                        }
                    }
                }

                // Update skinning bone matrices if present
                try {
                    asset.instance?.animator?.updateBoneMatrices()
                } catch (_: Throwable) {
                }

                // Apply idle breathing & expressive talk-time head reactions
                val (breathY, yawDeg, pitchDeg) = blendShapeController.computeIdleHeadTransform(frameTimeNanos, assistantState, emotionTag)
                val tm = engine.transformManager
                val rootInst = tm.getInstance(asset.root)
                if (rootInst != 0) {
                    Matrix.setIdentityM(transformMatrix, 0)
                    Matrix.translateM(transformMatrix, 0, 0f, breathY, 0f)
                    Matrix.rotateM(transformMatrix, 0, yawDeg, 0f, 1f, 0f)
                    Matrix.rotateM(transformMatrix, 0, pitchDeg, 1f, 0f, 0f)
                    tm.setTransform(rootInst, transformMatrix)
                }
            } catch (_: Throwable) {
            }
        }

        val sc = swapChain ?: return
        if (renderer.beginFrame(sc, frameTimeNanos)) {
            renderer.render(view)
            renderer.endFrame()
        }
    }

    fun destroy() {
        onPause()
        uiHelper.detach()
        currentAsset?.let {
            scene.removeEntities(it.entities)
            assetLoader.destroyAsset(it)
        }
        resourceLoader.destroy()
        assetLoader.destroy()
        materialProvider.destroyMaterials()
        materialProvider.destroy()
        engine.destroyRenderer(renderer)
        engine.destroyView(view)
        engine.destroyScene(scene)
        engine.destroyCameraComponent(camera.entity)
        EntityManager.get().destroy(camera.entity)
        EntityManager.get().destroy(keyLight)
        EntityManager.get().destroy(fillLight)
        EntityManager.get().destroy(rimLight)
        engine.destroy()
    }
}
