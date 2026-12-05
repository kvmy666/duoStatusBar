package io.github.kvmy666.duostatusbar.hook

/**
 * Which part of the one element a view draws.
 *
 * [ALL] is the original element, ring and icons together. [RING] is the battery ring plus the
 * percentage, bolt and signal dots that belong to it. [INDICATORS] is the Wi-Fi and middle-slot
 * cluster that normally sits inside the ring. Both parts are the same drawing; this only chooses which
 * group is visible, so a split layout is two views of one file rather than a second element.
 */
internal enum class DuoPart {
    ALL,
    RING,
    INDICATORS;

    /** Forces the group opacities this part draws. Other fields of [visual] are left as they are. */
    fun apply(visual: DuoVisual): DuoVisual = when (this) {
        ALL -> visual.copy(ringOpacity = 1f, indicatorsOpacity = 1f)
        RING -> visual.copy(ringOpacity = 1f, indicatorsOpacity = 0f)
        INDICATORS -> visual.copy(ringOpacity = 0f, indicatorsOpacity = 1f)
    }
}

/**
 * The visual [part] should draw, without the per-frame copy [DuoPart.apply] makes on the normal path.
 *
 * A normal [DuoVisual] already has both groups at 1, which is exactly what [DuoPart.ALL] forces, so
 * the same instance is returned and [DuoCanvasRing.draw] allocates nothing. A split part, or an
 * already-faded group, still goes through [DuoPart.apply].
 */
internal fun visualForDraw(v: DuoVisual, part: DuoPart): DuoVisual =
    if (part == DuoPart.ALL && v.ringOpacity == 1f && v.indicatorsOpacity == 1f) {
        v
    } else {
        part.apply(v)
    }
