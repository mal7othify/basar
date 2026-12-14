package com.spatialkit.scene

import com.spatialkit.engine.Quaternion
import com.spatialkit.engine.Vec3
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * Animation system for spatial nodes.
 *
 * Provides a simple but functional animation API for animating node transforms.
 * Animations are updated each frame by calling update(deltaTime).
 *
 * ## Threading
 *
 * Node transforms are written **only inside [update]**, so drive it from the
 * frame callback and node state stays frame-thread-only (the library's
 * update model). The `animate*` and `cancel*` methods only enqueue and may be
 * called from any thread (e.g. a tap handler); the first write to the node
 * happens on the next [update].
 *
 * Usage:
 * ```kotlin
 * val animator = SpatialAnimator()
 * val cube = CubeNode()
 *
 * // Animate position
 * animator.animatePosition(
 *     node = cube,
 *     from = Vec3(0f, 0f, -1f),
 *     to = Vec3(0f, 1f, -1f),
 *     duration = 1.0f,
 *     easing = Easing.EaseInOut
 * )
 *
 * // Update in your frame callback
 * onFrame { frameData ->
 *     animator.update(frameData.deltaTime)
 * }
 * ```
 */
public class SpatialAnimator {
    private val activeAnimations = mutableListOf<Animation>()
    private val lock = SpatialLock()

    // Per-tick copy of the active list, reused so update() allocates nothing
    // on the frame thread in the steady state. Touched only by update().
    private val updateScratch = ArrayList<Animation>()

    /**
     * Animate a node's position.
     *
     * @param node The node to animate
     * @param from Starting position
     * @param to Ending position
     * @param duration Animation duration in seconds
     * @param easing Easing function to use
     * @param onComplete Optional callback when animation finishes
     * @return The created animation
     */
    public fun animatePosition(
        node: SpatialNode,
        from: Vec3,
        to: Vec3,
        duration: Float,
        easing: Easing = Easing.Linear,
        onComplete: (() -> Unit)? = null,
    ): Animation {
        val animation =
            PositionAnimation(
                node = node,
                from = from,
                to = to,
                duration = duration,
                easing = easing,
                onComplete = onComplete,
            )
        lock.withLock { activeAnimations.add(animation) }
        return animation
    }

    /**
     * Animate a node's rotation.
     *
     * @param node The node to animate
     * @param from Starting rotation
     * @param to Ending rotation
     * @param duration Animation duration in seconds
     * @param easing Easing function to use
     * @param onComplete Optional callback when animation finishes
     * @return The created animation
     */
    public fun animateRotation(
        node: SpatialNode,
        from: Quaternion,
        to: Quaternion,
        duration: Float,
        easing: Easing = Easing.Linear,
        onComplete: (() -> Unit)? = null,
    ): Animation {
        val animation =
            RotationAnimation(
                node = node,
                from = from,
                to = to,
                duration = duration,
                easing = easing,
                onComplete = onComplete,
            )
        lock.withLock { activeAnimations.add(animation) }
        return animation
    }

    /**
     * Animate a node's scale.
     *
     * @param node The node to animate
     * @param from Starting scale
     * @param to Ending scale
     * @param duration Animation duration in seconds
     * @param easing Easing function to use
     * @param onComplete Optional callback when animation finishes
     * @return The created animation
     */
    public fun animateScale(
        node: SpatialNode,
        from: Vec3,
        to: Vec3,
        duration: Float,
        easing: Easing = Easing.Linear,
        onComplete: (() -> Unit)? = null,
    ): Animation {
        val animation =
            ScaleAnimation(
                node = node,
                from = from,
                to = to,
                duration = duration,
                easing = easing,
                onComplete = onComplete,
            )
        lock.withLock { activeAnimations.add(animation) }
        return animation
    }

    /**
     * Update all active animations.
     * Call this each frame with the frame's deltaTime.
     *
     * Safe to call while animations are being added from other threads (e.g.
     * a UI tap handler racing the render thread), and safe for [Animation.onComplete]
     * callbacks to start new animations: completions are collected first and
     * invoked only after the list is done being iterated.
     *
     * @param deltaTime Time elapsed since last frame in seconds
     */
    public fun update(deltaTime: Float) {
        lock.withLock {
            if (activeAnimations.isEmpty()) return
            updateScratch.clear()
            updateScratch.addAll(activeAnimations)
        }

        var completed: MutableList<Animation>? = null
        for (animation in updateScratch) {
            animation.update(deltaTime)
            if (animation.isComplete) {
                (completed ?: mutableListOf<Animation>().also { completed = it }).add(animation)
            }
        }
        updateScratch.clear()

        completed?.let { done ->
            lock.withLock { activeAnimations.removeAll(done) }
            done.forEach { it.onComplete?.invoke() }
        }
    }

    /**
     * Stop and remove an animation.
     *
     * @param animation The animation to cancel
     */
    public fun cancel(animation: Animation) {
        lock.withLock { activeAnimations.remove(animation) }
    }

    /**
     * Stop all animations.
     */
    public fun cancelAll() {
        lock.withLock { activeAnimations.clear() }
    }

    /**
     * Get the number of active animations.
     */
    public val animationCount: Int
        get() = lock.withLock { activeAnimations.size }
}

/**
 * Base class for animations.
 */
public sealed class Animation {
    public abstract val duration: Float
    public abstract val easing: Easing
    public abstract val onComplete: (() -> Unit)?

    internal var elapsedTime: Float = 0f

    public val isComplete: Boolean
        get() = elapsedTime >= duration

    /** Progress in 0..1; a zero (or negative) duration completes immediately. */
    public val progress: Float
        get() = if (duration > 0f) (elapsedTime / duration).coerceIn(0f, 1f) else 1f

    internal abstract fun update(deltaTime: Float)
}

/**
 * Position animation.
 */
internal class PositionAnimation(
    val node: SpatialNode,
    val from: Vec3,
    val to: Vec3,
    override val duration: Float,
    override val easing: Easing,
    override val onComplete: (() -> Unit)?,
) : Animation() {
    override fun update(deltaTime: Float) {
        elapsedTime += deltaTime
        val t = easing.apply(progress)
        node.position = from.lerp(to, t)
    }
}

/**
 * Rotation animation using spherical linear interpolation (slerp).
 */
internal class RotationAnimation(
    val node: SpatialNode,
    val from: Quaternion,
    val to: Quaternion,
    override val duration: Float,
    override val easing: Easing,
    override val onComplete: (() -> Unit)?,
) : Animation() {
    override fun update(deltaTime: Float) {
        elapsedTime += deltaTime
        val t = easing.apply(progress)
        node.rotation = from.slerp(to, t)
    }
}

/**
 * Scale animation.
 */
internal class ScaleAnimation(
    val node: SpatialNode,
    val from: Vec3,
    val to: Vec3,
    override val duration: Float,
    override val easing: Easing,
    override val onComplete: (() -> Unit)?,
) : Animation() {
    override fun update(deltaTime: Float) {
        elapsedTime += deltaTime
        val t = easing.apply(progress)
        node.scale = from.lerp(to, t)
    }
}

/**
 * Easing functions for animations.
 *
 * Transform the linear progress (0-1) into eased progress.
 */
public enum class Easing {
    /** No easing - constant speed */
    Linear {
        override fun apply(t: Float): Float = t
    },

    /** Slow start, accelerates */
    EaseIn {
        override fun apply(t: Float): Float = t * t
    },

    /** Fast start, decelerates */
    EaseOut {
        override fun apply(t: Float): Float = t * (2f - t)
    },

    /** Slow start and end, fast middle */
    EaseInOut {
        override fun apply(t: Float): Float =
            if (t < 0.5f) {
                2f * t * t
            } else {
                -1f + (4f - 2f * t) * t
            }
    },

    /** Cubic easing in */
    EaseInCubic {
        override fun apply(t: Float): Float = t * t * t
    },

    /** Cubic easing out */
    EaseOutCubic {
        override fun apply(t: Float): Float = 1f + (t - 1f).pow(3)
    },

    /** Bounce at the end */
    EaseOutBounce {
        override fun apply(t: Float): Float =
            when {
                t < 1f / 2.75f -> {
                    7.5625f * t * t
                }

                t < 2f / 2.75f -> {
                    val t2 = t - 1.5f / 2.75f
                    7.5625f * t2 * t2 + 0.75f
                }

                t < 2.5f / 2.75f -> {
                    val t2 = t - 2.25f / 2.75f
                    7.5625f * t2 * t2 + 0.9375f
                }

                else -> {
                    val t2 = t - 2.625f / 2.75f
                    7.5625f * t2 * t2 + 0.984375f
                }
            }
    },

    /** Elastic spring effect */
    EaseOutElastic {
        override fun apply(t: Float): Float {
            if (t == 0f) return 0f
            if (t == 1f) return 1f
            val p = 0.3f
            return (2f.pow(-10f * t) * sin((t - p / 4f) * (2f * PI.toFloat()) / p) + 1f).toFloat()
        }
    },
    ;

    public abstract fun apply(t: Float): Float
}
