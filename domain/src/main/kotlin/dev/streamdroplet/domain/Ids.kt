package dev.streamdroplet.domain

import kotlinx.serialization.Serializable

@Serializable
@JvmInline
value class SourceKey(val value: String)

@Serializable
@JvmInline
value class SiteKey(val value: String)
