package io.manoe.agent.core.llm

import io.manoe.agent.core.json.JArr
import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jObj

internal data class LlmProfile(
    val id: String,
    val name: String,
    val config: LlmConfig
) {
    fun toJson(): JObj = jObj(
        "id" to id,
        "name" to name,
        "config" to config.toJson()
    )

    companion object {
        fun fromJson(obj: JObj): LlmProfile = LlmProfile(
            id = obj.strOrNull("id")?.takeIf { it.isNotEmpty() } ?: "default",
            name = obj.strOrNull("name")?.takeIf { it.isNotEmpty() } ?: "默认模型",
            config = obj.objOrNull("config")?.let(LlmConfig::fromJson) ?: LlmConfig()
        )
    }
}

internal data class LlmProfileStore(
    val activeId: String = "default",
    val profiles: List<LlmProfile> = listOf(LlmProfile("default", "默认模型", LlmConfig()))
) {
    val activeProfile: LlmProfile
        get() = profiles.firstOrNull { it.id == activeId }
            ?: profiles.firstOrNull()
            ?: LlmProfile("default", "默认模型", LlmConfig())

    val activeConfig: LlmConfig get() = activeProfile.config

    fun upsert(profile: LlmProfile, activate: Boolean = true): LlmProfileStore {
        val next = ArrayList<LlmProfile>(profiles.size + 1)
        var replaced = false
        for (p in profiles) {
            if (p.id == profile.id) {
                next.add(profile)
                replaced = true
            } else {
                next.add(p)
            }
        }
        if (!replaced) next.add(profile)
        return copy(activeId = if (activate) profile.id else activeId, profiles = next)
    }

    fun select(id: String): LlmProfileStore =
        if (profiles.any { it.id == id }) copy(activeId = id) else this

    fun delete(id: String): LlmProfileStore {
        if (profiles.size <= 1) return this
        val next = profiles.filterNot { it.id == id }
        val nextActive = if (activeId == id) next.first().id else activeId
        return copy(activeId = nextActive, profiles = next)
    }

    fun toJson(): JObj = jObj(
        "active_id" to activeId,
        "profiles" to JArr().also { arr -> profiles.forEach { arr.add(it.toJson()) } }
    )

    companion object {
        fun fromJson(obj: JObj): LlmProfileStore {
            val arr = obj.arrOrNull("profiles")
            val list = ArrayList<LlmProfile>(arr?.size ?: 1)
            if (arr != null) {
                for (i in 0 until arr.size) {
                    val item = arr[i] as? JObj ?: continue
                    list.add(LlmProfile.fromJson(item))
                }
            }
            if (list.isEmpty()) list.add(LlmProfile("default", "默认模型", LlmConfig()))
            val active = obj.strOrNull("active_id")?.takeIf { id -> list.any { it.id == id } } ?: list.first().id
            return LlmProfileStore(active, list)
        }
    }
}
