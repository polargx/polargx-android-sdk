package com.library.polargx.data.push.model

import androidx.annotation.StringDef
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@OptIn(InternalSerializationApi::class)
@Serializable
data class PushEventModel(
    @SerialName("userID")
    val userID: String?,
    @SerialName("eventTime")
    val eventTime: String?,
    @SerialName("organizationUnid")
    val organizationUnid: String?,
    @SerialName("pushUnid")
    val pushUnid: String?,
    @SerialName("action")
    val action: String?,
) {
    @Retention(value = AnnotationRetention.SOURCE)
    @StringDef(
        Action.delivered,
        Action.opened,
    )
    annotation class Action {
        companion object {
            const val delivered = "delivered"
            const val opened = "opened"
        }
    }
}