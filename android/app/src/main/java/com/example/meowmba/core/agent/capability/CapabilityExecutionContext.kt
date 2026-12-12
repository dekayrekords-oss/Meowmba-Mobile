package com.example.meowmba.core.agent.capability

import kotlinx.coroutines.asContextElement

/** Trusted executor binding; tool/model arguments cannot assign transport authority. */
internal object CapabilityExecutionContext {
    private val resource = ThreadLocal<String?>()
    val scope: String? get() = resource.get()
    fun element(scope: String) = resource.asContextElement(scope)
}
