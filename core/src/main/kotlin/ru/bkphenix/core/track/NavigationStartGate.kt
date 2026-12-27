package ru.bkphenix.core.track

/**
 * Навигация (следование карты, счисление как ведение, запись трека) начинается только после
 * подтверждённого якоря или стартовой точки. Неподтверждённый автоякорь стартом не считается.
 */
public class NavigationStartGate {
    public var startConfirmed: Boolean = false
        private set

    public fun confirmStart() {
        startConfirmed = true
    }

    public fun reset() {
        startConfirmed = false
    }

    /** @param trustedAnchor якорь поставлен или подтверждён человеком ([ru.bkphenix.core.anchor.AnchorManager.isTrusted]). */
    public fun allowed(trustedAnchor: Boolean): Boolean = startConfirmed || trustedAnchor
}
