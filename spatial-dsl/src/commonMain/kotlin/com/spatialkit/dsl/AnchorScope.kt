package com.spatialkit.dsl

import com.spatialkit.core.math.Quaternion
import com.spatialkit.core.math.Vec3
import com.spatialkit.core.types.Color
import com.spatialkit.scene.AnimatedModelNode
import com.spatialkit.scene.CubeNode
import com.spatialkit.scene.GltfModel
import com.spatialkit.scene.GroupNode
import com.spatialkit.scene.ModelNode
import com.spatialkit.scene.SpatialAnchor
import com.spatialkit.scene.SpatialNode
import com.spatialkit.scene.SpatialScene
import com.spatialkit.scene.SphereNode

/**
 * DSL scope for building content attached to spatial anchors.
 *
 * Content created in this scope is positioned relative to the anchor: the
 * position/rotation set at creation time are treated as offsets from the
 * anchor's pose. Whenever tracking (re)starts, nodes are repositioned from
 * those stored offsets — losing and regaining tracking does not accumulate.
 *
 * Nodes are added to the scene immediately but stay **hidden** until the
 * anchor reports TRACKING, and are hidden again while it is LOST/PAUSED, so
 * anchored content never renders at its raw offset from the world origin.
 */
@SpatialDsl
public class AnchorScope(
    private val anchor: SpatialAnchor,
    private val scene: SpatialScene,
) {
    /**
     * Local offset of a node relative to the anchor, captured when the node
     * is registered.
     */
    private class AnchorOffset(
        val node: SpatialNode,
        val position: Vec3,
        val rotation: Quaternion,
    )

    private val anchoredNodes = mutableListOf<AnchorOffset>()

    init {
        // Whenever the anchor (re)starts tracking, place nodes at the anchor
        // pose plus their captured local offset. Recomputing from the stored
        // offset keeps repeated LOST -> TRACKING transitions from drifting.
        anchor.onTrack {
            val pose = anchor.pose ?: return@onTrack
            anchoredNodes.forEach { entry ->
                entry.node.position = pose.position + (pose.rotation * entry.position)
                entry.node.rotation = pose.rotation * entry.rotation
                entry.node.visible = true
            }
        }
        anchor.onLost {
            anchoredNodes.forEach { entry -> entry.node.visible = false }
        }
    }

    private fun <T : SpatialNode> register(node: T): T {
        anchoredNodes.add(AnchorOffset(node, node.position, node.rotation))
        if (anchor.isTracking) {
            anchor.pose?.let { pose ->
                node.position = pose.position + (pose.rotation * node.position)
                node.rotation = pose.rotation * node.rotation
            }
        } else {
            node.visible = false
        }
        scene.add(node)
        return node
    }

    /**
     * Creates a cube node anchored to this spatial anchor.
     */
    public fun cube(
        size: Float = 0.1f,
        color: Color = Color.White,
        id: String = SpatialNode.generateId(),
        configure: CubeNode.() -> Unit = {},
    ): CubeNode = register(CubeNode(size, color, id).apply(configure))

    /**
     * Creates a sphere node anchored to this spatial anchor.
     */
    public fun sphere(
        radius: Float = 0.05f,
        color: Color = Color.White,
        id: String = SpatialNode.generateId(),
        configure: SphereNode.() -> Unit = {},
    ): SphereNode = register(SphereNode(radius, color, id).apply(configure))

    /**
     * Places a loaded glTF model anchored to this spatial anchor.
     *
     * See [SpatialSceneScope.model] for loading and reuse semantics.
     */
    public fun model(
        model: GltfModel,
        id: String = SpatialNode.generateId(),
        configure: ModelNode.() -> Unit = {},
    ): ModelNode = register(ModelNode(model, id).apply(configure))

    /**
     * Places a renderer-loaded glTF binary anchored to this spatial anchor.
     *
     * See [SpatialSceneScope.gltfModel] for semantics.
     */
    public fun gltfModel(
        glb: ByteArray,
        id: String = SpatialNode.generateId(),
        configure: AnimatedModelNode.() -> Unit = {},
    ): AnimatedModelNode = register(AnimatedModelNode(glb, id).apply(configure))

    /**
     * Creates a group node anchored to this spatial anchor.
     */
    public fun group(
        id: String = SpatialNode.generateId(),
        configure: GroupScope.() -> Unit,
    ): GroupNode {
        val group = GroupNode(id)
        GroupScope(group).configure()
        return register(group)
    }
}
